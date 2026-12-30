package leyline.game.state

import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.InstanceId
import leyline.game.annotations.AnnotationBuilder
import leyline.game.annotations.CombatAnnotationResult
import leyline.game.annotations.MechanicAnnotationResult
import leyline.game.annotations.detailInt
import leyline.game.codes.DetailKeys
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

/**
 * Pure persistent-annotation lifecycle calculation.
 *
 * ## Lifecycle
 *
 * Persistent annotations represent ongoing game state visible to the client:
 * attachments, counters, layered effects, controller changes, exile-under-card,
 * and entered-zone-this-turn markers. [ProjectionState] carries them
 * across GSMs until explicitly removed; the wire shape is differential —
 * [leyline.game.mapping.StateProjectionCompiler] emits only newly-added IDs on
 * each Diff GSM, and full state projection
 * carries the full list on Full GSMs. Removals flow through
 * `diffDeletedPersistentAnnotationIds` from [BatchResult.deletedIds].
 *
 * **Create:** New persistent annotations originate from four sources, processed
 * in [computeBatch] in this order:
 *   1. **Effect lifecycle** — [EffectTracker] creates/destroys LayeredEffect pAnns
 *   2. **Transfer-originated** — zone transfers produce EnteredZoneThisTurn pAnns
 *   3. **Mechanic-originated** — counters (updated in place, deleted at zero),
 *      attachments, DisplayCardUnderCard, ControllerChanged+LayeredEffect
 *   4. **Cleanup** — detached auras, exile sources leaving play, controller reverts
 *
 * **Carry forward:** [computeBatch] starts from [currentActive]. All existing
 * pAnns survive unless a step explicitly removes them. The caller supplies the
 * prior [ProjectionState] value before calculation begins.
 *
 * **Counters:** a Counter row of one type on one instanceId keeps its ID and
 * counter identity (allocated from [BatchResult.nextCounterIdentity]) while its
 * count changes, carries its keyword counter grant, and is deleted when the
 * count reaches zero or its object identity retires.
 *
 * **Delete:** Removal happens within [computeBatch] for four reasons:
 *   - Effect destroyed (LayeredEffect pAnn matched by effect_id)
 *   - Counter count reached zero or its object identity retired
 *   - Aura detached (Attachment pAnn matched by affectorId)
 *   - Exile source left play (DisplayCardUnderCard matched by reverse forgeCardId lookup)
 *   - Controller reverted (ControllerChanged+LayeredEffect matched by affectedIds)
 *
 * **Drain:** [BatchResult.deletedIds] is the canonical source for the GSM's
 * `diffDeletedPersistentAnnotationIds` field — read directly at build time in
 * [leyline.game.mapping.StateProjectionCompiler]. Each deletion ID appears in exactly one
 * Diff GSM. Full GSMs carry the post-batch active set directly; deletions are
 * implicit (the absent IDs).
 *
 * ## ID allocation
 *
 * Two independent monotonic counters: transient IDs start at [INITIAL_ANNOTATION_ID]
 * (50), persistent IDs start at [INITIAL_PERSISTENT_ANNOTATION_ID] (1). The gap
 * avoids collisions — transient annotations are numbered after persistent ones
 * are assigned IDs in [computeBatch].
 *
 * ## Threading
 *
 * Stateless; callers may calculate independent projection attempts concurrently.
 *
 * The resulting value is stored in [ProjectionState]. Controller-steal
 * membership advances with the same top-level transition.
 */
object PersistentAnnotationStore {
    /** Result of a pure [computeBatch] invocation. */
    data class BatchResult(
        /** All persistent annotations after applying the batch (for GSM embedding). */
        val allAnnotations: List<AnnotationInfo>,
        /** IDs of annotations deleted during this batch (for diffDeletedPersistentAnnotationIds). */
        val deletedIds: List<Int>,
        /** Counter value after numbering all new persistent annotations. */
        val nextPersistentId: Int,
        /** Next counter identity after this batch's new Counter rows. */
        val nextCounterIdentity: Int = INITIAL_COUNTER_IDENTITY,
        /** Effect IDs from controller-change reverts — caller emits LayeredEffectDestroyed for each. */
        val revertedEffectIds: List<Int> = emptyList(),
        /** Controller-steal membership after this same persistent lifecycle batch. */
        val activeStealForgeCardIds: Set<ForgeCardId> = emptySet(),
        /** Active display rows sourced from settled imprint membership. */
        val imprintDisplayIds: Set<Int> = emptySet(),
    )

    /** Transient annotation IDs start at 50 to avoid collision with persistent IDs. */
    const val INITIAL_ANNOTATION_ID = 50

    /** Persistent annotation IDs start at 1. */
    const val INITIAL_PERSISTENT_ANNOTATION_ID = 1

    /** First identity a game gives a Counter row; see the Counter protocol page. */
    const val INITIAL_COUNTER_IDENTITY = 4002

    private fun isExistingCastingOption(
        ann: AnnotationInfo,
        active: Collection<AnnotationInfo>,
    ): Boolean =
        AnnotationType.CastingTimeOption in ann.typeList &&
            active.any { it.toBuilder().clearId().build() == ann.toBuilder().clearId().build() }

    /**
     * Pure batch computation — operates on an immutable snapshot and
     * returns the result. Caller applies via [applyBatchResult].
     *
     * **Ordering invariant:** Steps 0-6 execute in fixed order. Lifecycle
     * expiry (0) runs before transfers (2) so newly arrived rows in the
     * same frame survive. Effects (1) before transfers (2) before
     * Qualification upserts (3a) before mechanic upserts (3b) because
     * combat restriction Qualifications are born before the Attachment
     * row that links an aura to its target. Counter upserts must not collide
     * with a LayeredEffect ID allocated in step 1. Cleanup (4-6) runs last so it
     * sees the full set of newly added pAnns — e.g. step 4 (detach) can
     * remove an Attachment just created in step 3 if the aura was
     * simultaneously destroyed.
     *
     * Per-kind upsert behavior (identity, stale-prune, collision strategy,
     * lifecycle expiry) lives on [PersistentAnnotationKind] rows in
     * [PersistentAnnotationKinds.upsertable] / `lifecycleOnly`. Adding a
     * new kind is now one row, not a parallel branch through the body
     * here.
     *
     * **Snapshot timing:** [currentActive] must be a value-snapshot taken
     * *before* the annotation pipeline runs.
     * [leyline.game.mapping.StateMapper] reads it in the
     * GATHER phase so the COMPUTE phase (which calls this) is pure.
     *
     * @param frame phase / active-player / battlefield-iids; drives
     *   [PersistentAnnotationKind.shouldExpire] (EZTT clears at Upkeep,
     *   ColorProduction clears when source iid leaves the battlefield).
     * @param resolveForgeCardId reverse-resolves instanceId → forgeCardId.
     *   Used by step 5 to match DisplayCardUnderCard annotations whose
     *   affectorId may have been reallocated by a zone transfer. The
     *   registry retains mappings for retired iids, so this works even
     *   after reallocation.
     */
    @Suppress("LongParameterList", "LongMethod")
    fun computeBatch(
        currentActive: Map<Int, AnnotationInfo>,
        startPersistentId: Int,
        frame: FrameContext = FrameContext.INERT,
        effectPersistent: List<AnnotationInfo>,
        effectDiff: EffectTracker.DiffResult,
        transferPersistent: List<AnnotationInfo>,
        mechanicResult: MechanicAnnotationResult,
        combatResult: CombatAnnotationResult = CombatAnnotationResult(emptyList()),
        activeStealForgeCardIds: Set<ForgeCardId> = emptySet(),
        resolveInstanceId: (ForgeCardId) -> InstanceId,
        resolveForgeCardId: (InstanceId) -> ForgeCardId? = { null },
        destroyedEffectIds: List<Int> = emptyList(),
        sourcedEffectIds: Set<Int> = emptySet(),
        targetSpecOwners: Map<Pair<Int, Int>, Int> = emptyMap(),
        previousImprintDisplayIds: Set<Int> = emptySet(),
        startCounterIdentity: Int = INITIAL_COUNTER_IDENTITY,
    ): BatchResult {
        val active = currentActive.toMutableMap()
        val deletions = mutableListOf<Int>()
        var nextId = startPersistentId

        // Delayed effects keep their persistent annotation IDs while ownership
        // moves from the pending holder to the live stack ability.
        remapDelayedTriggerAffectors(active, frame.delayedTriggerAffectorReplacements)
        val delayedTriggerAffectorsAtFrameStart =
            active.values.filter(DelayedTriggerAffecteesKind::matches).mapTo(mutableSetOf()) { it.affectorId }

        expireRows(active, deletions, frame, targetSpecOwners)

        // 1. Effect lifecycle. Keyword counter grants wait for their Counter row (3b).
        val counterRows = CounterRows(active, deletions, startCounterIdentity)
        for (ann in effectPersistent) {
            if (counterRows.holdGrant(ann)) continue
            val numbered = ann.toBuilder().setId(nextId++).build()
            active[numbered.id] = numbered
        }
        for (effectId in effectDiff.destroyed.map { it.syntheticId } + destroyedEffectIds) {
            val annId = findByEffectId(active, effectId)
            if (annId != null) {
                active.remove(annId)
                deletions.add(annId)
            }
        }

        // 2. Transfer-originated (EZTT, ColorProduction, CastingTimeOption)
        for (ann in transferPersistent) {
            if (isExistingCastingOption(ann, active.values)) {
                continue
            }
            val numbered = ann.toBuilder().setId(nextId++).build()
            active[numbered.id] = numbered
        }

        // 3a. Qualification rows precede Attachment rows when both are born
        //     on a resolving Aura frame. The client binds combat restriction
        //     badges from the Qualification row before processing the
        //     ongoing Attachment link.
        nextId =
            upsertByKind(
                active,
                deletions,
                nextId,
                QualificationKind,
                mechanicResult.perKindPersistent[QualificationKind] ?: emptyList(),
            )

        // 3b. Mechanic-originated mixed list (Counter + Attachment +
        //     DisplayCardUnderCard + ControllerChangedEffect). Counter
        //     rows go through [CounterRows]; non-Counter rows pure-append
        //     since their lifecycle is cleanup-driven (steps 4-6).
        for (ann in normalizeImprintDisplays(active, deletions, mechanicResult, previousImprintDisplayIds)) {
            if (isExistingCastingOption(ann, active.values)) {
                continue
            }
            if (CounterKind.matches(ann)) {
                nextId = counterRows.upsert(ann, nextId, frame)
                continue
            }
            val numbered = ann.toBuilder().setId(nextId++).build()
            active[numbered.id] = numbered
        }
        counterRows.completeGrants()

        // 3c-3j. Other registry-driven kinds — full upsert dispatch via
        //        identity + collision strategy declared on each row.
        val imprintDisplayIds = previousImprintDisplayIds.toMutableSet()
        for (kind in PersistentAnnotationKinds.upsertable) {
            if (kind === CounterKind) continue // Counter handled above with mechanicResult.persistent.
            if (kind === QualificationKind) continue // Qualification handled before Attachment above.
            val firstNewId = nextId
            nextId =
                upsertByKind(
                    active,
                    deletions,
                    nextId,
                    kind,
                    mechanicResult.perKindPersistent[kind].orEmpty(),
                    existingIds = existingUpsertIds(kind, active.values, imprintDisplayIds, sourcedEffectIds),
                )
            if (kind === ImprintDisplayKind) {
                imprintDisplayIds.addAll(firstNewId until nextId)
            }
        }
        cleanupFinishedDelayedTriggerDisplays(active, deletions, delayedTriggerAffectorsAtFrameStart)

        // 3h. DamagedThisTurn — grow-in-place / clear (single annotation,
        //     not a per-iid upsert; can't fold into the registry).
        nextId =
            updateDamagedThisTurn(
                active,
                deletions,
                nextId,
                combatResult.damagedThisTurnPersistent,
                combatResult.clearDamagedThisTurn,
            )

        // 4-6. Cleanup: detached auras, exile sources, controller reverts
        val cleanupReverts =
            cleanupDetachedAndReverted(
                active,
                deletions,
                mechanicResult,
                resolveInstanceId,
                resolveForgeCardId,
                sourcedEffectIds,
            )

        val nextActiveSteals =
            (activeStealForgeCardIds + mechanicResult.controllerChangedEffects.map { it.forgeCardId }) -
                mechanicResult.controllerRevertedForgeCardIds.toSet()
        return BatchResult(
            allAnnotations = active.values.toList(),
            deletedIds = deletions,
            nextPersistentId = nextId,
            nextCounterIdentity = counterRows.nextIdentity,
            revertedEffectIds = cleanupReverts,
            activeStealForgeCardIds = nextActiveSteals,
            imprintDisplayIds = imprintDisplayIds.intersect(active.keys),
        )
    }

    private fun expireRows(
        active: MutableMap<Int, AnnotationInfo>,
        deletions: MutableList<Int>,
        frame: FrameContext,
        targetSpecOwners: Map<Pair<Int, Int>, Int>,
    ) {
        for (kind in PersistentAnnotationKinds.all) {
            val rows = active.entries.iterator()
            for (row in rows) {
                val ann = row.value
                if (!kind.matches(ann)) continue
                val animation = if (kind === TargetSpecKind) TargetSpecKind.animationTargetSpec(ann, targetSpecOwners) else null
                if (animation != null) {
                    row.setValue(animation)
                } else if (kind.shouldExpire(ann, frame)) {
                    deletions.add(row.key)
                    rows.remove()
                }
            }
        }
    }

    /** The crew feed owns its own type rows. Resolved animations retire through their effect identity. */
    private fun existingUpsertIds(
        kind: PersistentAnnotationKind,
        active: Collection<AnnotationInfo>,
        imprintDisplayIds: Set<Int>,
        sourcedEffectIds: Set<Int>,
    ): Set<Int>? =
        when {
            kind === ImprintDisplayKind -> imprintDisplayIds
            kind === ModifiedTypeForCrewKind && sourcedEffectIds.isNotEmpty() ->
                active
                    .filterNot { it.detailInt(DetailKeys.EFFECT_ID) in sourcedEffectIds }
                    .mapTo(mutableSetOf()) { it.id }
            else -> null
        }

    /** Settled imprint membership supersedes an exile-event display for the same pair. */
    private fun normalizeImprintDisplays(
        active: MutableMap<Int, AnnotationInfo>,
        deletions: MutableList<Int>,
        mechanicResult: MechanicAnnotationResult,
        previousImprintDisplayIds: Set<Int>,
    ): List<AnnotationInfo> {
        val imprintKeys =
            mechanicResult.perKindPersistent[ImprintDisplayKind]
                .orEmpty()
                .mapTo(mutableSetOf(), ImprintDisplayKind::identityKey)

        fun supersededDisplay(ann: AnnotationInfo): Boolean =
            DisplayCardUnderCardKind.matches(ann) &&
                ann.id !in previousImprintDisplayIds &&
                ImprintDisplayKind.identityKey(ann) in imprintKeys
        active.filterValues(::supersededDisplay).keys.forEach { id ->
            active.remove(id)
            deletions.add(id)
        }
        return mechanicResult.persistent.filterNot(::supersededDisplay)
    }

    private fun remapDelayedTriggerAffectors(
        active: MutableMap<Int, AnnotationInfo>,
        replacements: Map<Int, Int>,
    ) {
        if (replacements.isEmpty()) return
        for ((id, annotation) in active.toMap()) {
            val replacement = replacements[annotation.affectorId] ?: continue
            if (DelayedTriggerAffecteesKind.matches(annotation) || DisplayCardUnderCardKind.matches(annotation)) {
                active[id] = annotation.toBuilder().setAffectorId(replacement).build()
            }
        }
    }

    private fun cleanupFinishedDelayedTriggerDisplays(
        active: MutableMap<Int, AnnotationInfo>,
        deletions: MutableList<Int>,
        delayedTriggerAffectorsAtFrameStart: Set<Int>,
    ) {
        val liveDelayedTriggerAffectors =
            active.values.filter(DelayedTriggerAffecteesKind::matches).mapTo(mutableSetOf()) { it.affectorId }
        val finishedAffectors = delayedTriggerAffectorsAtFrameStart - liveDelayedTriggerAffectors
        val staleDisplayIds =
            active.entries
                .filter { (_, annotation) ->
                    DisplayCardUnderCardKind.matches(annotation) && annotation.affectorId in finishedAffectors
                }.map { it.key }
        for (id in staleDisplayIds) {
            active.remove(id)
            deletions.add(id)
        }
    }

    /**
     * Generic identity-keyed upsert dispatch driven by a [PersistentAnnotationKind].
     *
     * Stale-prune: when [PersistentAnnotationKind.pruneStale] is true,
     * active rows of this kind whose identity isn't in the incoming set
     * get removed (full-replacement semantics — AbilityWord, Designation
     * rails, etc.).
     *
     * Collision: per [PersistentAnnotationKind.collisionStrategy], decide
     * whether to keep the existing row or replace it if details differ.
     * Counter rows are not dispatched here; [computeBatch] applies them
     * through [CounterRows] so non-Counter mechanicResult.persistent rows
     * interleave in order.
     */
    private fun upsertByKind(
        active: MutableMap<Int, AnnotationInfo>,
        deletions: MutableList<Int>,
        startId: Int,
        kind: PersistentAnnotationKind,
        incoming: List<AnnotationInfo>,
        existingIds: Set<Int>? = null,
    ): Int {
        var nextId = startId
        val incomingByKey = mutableMapOf<Any, AnnotationInfo>()
        for (ann in incoming) {
            val key = kind.identityKey(ann) ?: continue
            incomingByKey[key] = ann
        }

        if (kind.pruneStale) {
            val staleIds =
                active.entries
                    .filter { (id, ann) ->
                        existingIds?.contains(id) != false &&
                            kind.matches(ann) &&
                            (kind.identityKey(ann)?.let { it !in incomingByKey.keys } ?: false)
                    }.map { it.key }
            for (id in staleIds) {
                active.remove(id)
                deletions.add(id)
            }
        }

        for ((key, ann) in incomingByKey) {
            val existingEntry =
                active.entries.firstOrNull { (id, existing) ->
                    existingIds?.contains(id) != false && kind.matches(existing) && kind.identityKey(existing) == key
                }
            if (existingEntry == null) {
                val numbered = ann.toBuilder().setId(nextId++).build()
                active[numbered.id] = numbered
                continue
            }
            when (kind.collisionStrategy) {
                CollisionStrategy.KEEP_EXISTING -> Unit
                CollisionStrategy.REPLACE_IF_CHANGED -> {
                    if (
                        existingEntry.value.detailsList != ann.detailsList ||
                        existingEntry.value.affectorId != ann.affectorId ||
                        existingEntry.value.affectedIdsList != ann.affectedIdsList
                    ) {
                        if (kind.preserveIdOnChange(ann)) {
                            active[existingEntry.key] = ann.toBuilder().setId(existingEntry.key).build()
                        } else {
                            active.remove(existingEntry.key)
                            deletions.add(existingEntry.key)
                            val numbered = ann.toBuilder().setId(nextId++).build()
                            active[numbered.id] = numbered
                        }
                    }
                }
            }
        }

        return nextId
    }

    /** Steps 4-6: remove pAnns for detached auras, exile sources leaving play, controller reverts. */
    private fun cleanupDetachedAndReverted(
        active: MutableMap<Int, AnnotationInfo>,
        deletions: MutableList<Int>,
        mechanicResult: MechanicAnnotationResult,
        resolveInstanceId: (ForgeCardId) -> InstanceId,
        resolveForgeCardId: (InstanceId) -> ForgeCardId?,
        sourcedEffectIds: Set<Int>,
    ): List<Int> {
        val revertedEffectIds = mutableListOf<Int>()

        // 4. Detached auras
        for (forgeCardId in mechanicResult.detachedForgeCardIds) {
            val auraIid = resolveInstanceId(forgeCardId).value
            // A zone transfer may reallocate the Aura's instance id before the
            // detach event is projected. Match the persistent row through the
            // retired id's Forge identity when the current id misses.
            val annId =
                findByAura(active, auraIid)
                    ?: findByAuraForgeId(active, forgeCardId, resolveForgeCardId)
            if (annId != null) {
                active.remove(annId)
                deletions.add(annId)
            }
        }

        // 5. Exile source left play — remove DisplayCardUnderCard
        val leftPlayForgeIds = mechanicResult.exileSourceLeftPlayForgeCardIds.toSet()
        if (leftPlayForgeIds.isNotEmpty()) {
            for (annId in findExileSourcesLeavingPlay(active, leftPlayForgeIds, resolveForgeCardId)) {
                active.remove(annId)
                deletions.add(annId)
            }
        }

        // 6. The legacy revert only retires its own row. Observed control layers
        //    have independent ids and retire when Forge drops their layer.
        for (forgeCardId in mechanicResult.controllerRevertedForgeCardIds) {
            val cardIid = resolveInstanceId(forgeCardId).value
            val annId = findControllerChanged(active, cardIid, sourcedEffectIds)
            if (annId != null) {
                val ann = active[annId]
                active.remove(annId)
                deletions.add(annId)
                val effectId =
                    ann
                        ?.detailsList
                        ?.firstOrNull { it.key == DetailKeys.EFFECT_ID && it.valueInt32Count > 0 }
                        ?.getValueInt32(0)
                if (effectId != null) revertedEffectIds.add(effectId)
            }
        }

        return revertedEffectIds
    }

    private fun findDamagedThisTurn(active: Map<Int, AnnotationInfo>): Int? =
        active.entries
            .firstOrNull { (_, ann) ->
                ann.typeList.any { it == AnnotationType.DamagedThisTurn }
            }?.key

    /**
     * Grow-in-place, or clear, the per-turn `DamagedThisTurn` annotation.
     *
     * Semantics:
     *  - [clear] = true: delete the active annotation (no merge, no re-create).
     *  - New victims + none active: allocate a fresh ID, create.
     *  - New victims + active: merge into existing `affectedIds` (dedup,
     *    stable order), keep the same ID.
     */
    private fun updateDamagedThisTurn(
        active: MutableMap<Int, AnnotationInfo>,
        deletions: MutableList<Int>,
        startId: Int,
        newAnnotations: List<AnnotationInfo>,
        clear: Boolean,
    ): Int {
        var nextId = startId
        if (clear) {
            val existingId = findDamagedThisTurn(active)
            if (existingId != null) {
                active.remove(existingId)
                deletions.add(existingId)
            }
            return nextId
        }
        if (newAnnotations.isEmpty()) return nextId
        val incomingIds = newAnnotations.flatMap { it.affectedIdsList }
        val existingId = findDamagedThisTurn(active)
        if (existingId != null) {
            val existing = active.getValue(existingId)
            val merged = (existing.affectedIdsList + incomingIds).distinct()
            active[existingId] =
                existing
                    .toBuilder()
                    .clearAffectedIds()
                    .addAllAffectedIds(merged)
                    .build()
        } else {
            val template = newAnnotations.first()
            val merged = incomingIds.distinct()
            val numbered =
                template
                    .toBuilder()
                    .setId(nextId++)
                    .clearAffectedIds()
                    .addAllAffectedIds(merged)
                    .build()
            active[numbered.id] = numbered
        }
        return nextId
    }

    private fun findByEffectId(
        active: Map<Int, AnnotationInfo>,
        effectId: Int,
    ): Int? =
        active.entries
            .firstOrNull { (_, ann) ->
                ann.typeList.any { it == AnnotationType.LayeredEffect } &&
                    ann.detailsList.any {
                        it.key == DetailKeys.EFFECT_ID && it.valueInt32Count > 0 && it.getValueInt32(0) == effectId
                    }
            }?.key

    private fun findControllerChanged(
        active: Map<Int, AnnotationInfo>,
        cardIid: Int,
        sourcedEffectIds: Set<Int>,
    ): Int? =
        active.entries
            .firstOrNull { (_, ann) ->
                ann.typeList.any { it == AnnotationType.ControllerChanged } &&
                    ann.typeList.any { it == AnnotationType.LayeredEffect } &&
                    ann.affectedIdsList.contains(cardIid) &&
                    ann.detailInt(DetailKeys.EFFECT_ID) !in sourcedEffectIds
            }?.key

    private fun findByAura(
        active: Map<Int, AnnotationInfo>,
        auraIid: Int,
    ): Int? =
        active.entries
            .firstOrNull { (_, ann) ->
                ann.typeList.any { it == AnnotationType.Attachment } &&
                    ann.affectorId == auraIid
            }?.key

    private fun findByAuraForgeId(
        active: Map<Int, AnnotationInfo>,
        auraForgeId: ForgeCardId,
        resolveForgeCardId: (InstanceId) -> ForgeCardId?,
    ): Int? =
        active.entries
            .firstOrNull { (_, ann) ->
                ann.typeList.any { it == AnnotationType.Attachment } &&
                    resolveForgeCardId(InstanceId(ann.affectorId)) == auraForgeId
            }?.key

    /**
     * Find DisplayCardUnderCard annotations whose exile source (affectorId)
     * maps back to a forgeCardId that left the battlefield.
     */
    private fun findExileSourcesLeavingPlay(
        active: Map<Int, AnnotationInfo>,
        leftPlayForgeIds: Set<ForgeCardId>,
        resolveForgeCardId: (InstanceId) -> ForgeCardId?,
    ): List<Int> =
        active.entries
            .filter { (_, ann) ->
                ann.typeList.any { it == AnnotationType.DisplayCardUnderCard } &&
                    resolveForgeCardId(InstanceId(ann.affectorId)) in leftPlayForgeIds
            }.map { it.key }
}

private fun hasCounters(counterRow: AnnotationInfo): Boolean =
    counterRow.detailsList
        .firstOrNull { it.key == DetailKeys.COUNT }
        ?.valueInt32List
        ?.firstOrNull()
        ?.let { it > 0 } == true

/**
 * Counter rows of one batch: each keeps its annotation ID and counter identity while its count
 * changes, goes when its count reaches zero, and carries its keyword counter grant.
 */
private class CounterRows(
    private val active: MutableMap<Int, AnnotationInfo>,
    private val deletions: MutableList<Int>,
    var nextIdentity: Int,
) {
    private val grants = mutableMapOf<Any, AnnotationInfo>()

    /**
     * Holds [ann] when it is a keyword counter grant or revocation from the effect lifecycle. A grant
     * wins over a revocation of the same counter in one frame: Forge re-stamps the counter's static.
     */
    fun holdGrant(ann: AnnotationInfo): Boolean {
        if (!CounterKind.matches(ann)) return false
        val key = CounterKind.identityKey(ann) ?: return true
        if (isGrant(ann) || key !in grants) grants[key] = ann
        return true
    }

    /** Applies the Counter row [ann]; returns the next persistent ID. */
    fun upsert(
        ann: AnnotationInfo,
        nextId: Int,
        frame: FrameContext,
    ): Int {
        // A counter update in the departure frame must not recreate an expired row.
        if (CounterKind.shouldExpire(ann, frame)) return nextId
        val key = CounterKind.identityKey(ann)
        if (key == null) {
            active[nextId] = ann.toBuilder().setId(nextId).build()
            return nextId + 1
        }
        val existing = find(key)
        if (!hasCounters(ann)) {
            // protocol: Counter.lifecycle
            grants.remove(key)
            existing?.let {
                active.remove(it.key)
                deletions.add(it.key)
            }
            return nextId
        }
        val grant = grantFor(key, existing?.value)
        // protocol: Counter.lifecycle
        val id = existing?.key ?: nextId
        active[id] =
            AnnotationBuilder
                .counterWithIdentity(ann, identityOf(existing?.value), grant)
                .toBuilder()
                .setId(id)
                .build()
        return if (existing == null) nextId + 1 else nextId
    }

    /** A grant whose counter did not change this frame completes the counter's standing row. */
    fun completeGrants() {
        for (key in grants.keys.toList()) {
            val existing = find(key)
            if (existing == null) {
                grants.remove(key)
                continue
            }
            active[existing.key] =
                AnnotationBuilder.counterWithIdentity(existing.value, identityOf(existing.value), grantFor(key, existing.value))
        }
    }

    /**
     * The grant [standing] carries on: this frame's grant when the effect lifecycle produced one (a
     * restarted counter effect keeps its slot in the tracker), none once revoked, else the published one.
     */
    private fun grantFor(
        key: Any,
        standing: AnnotationInfo?,
    ): AnnotationInfo? {
        val held = grants.remove(key) ?: return standing?.takeIf(::isGrant)
        return held.takeIf(::isGrant)
    }

    private fun isGrant(ann: AnnotationInfo) = AnnotationType.AddAbility_af5a in ann.typeList

    private fun find(key: Any) = active.entries.firstOrNull { (_, e) -> CounterKind.matches(e) && CounterKind.identityKey(e) == key }

    private fun identityOf(existing: AnnotationInfo?): Int = existing?.affectorId?.takeIf { it != 0 } ?: nextIdentity++
}
