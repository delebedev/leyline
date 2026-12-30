package leyline.game.annotations

import leyline.game.codes.DetailKeys
import leyline.game.mapping.ZoneIds
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.Step

/**
 * One ordering rule for the annotation pipeline. Each rule contributes a list
 * of partial-order edges `(fromIndex, toIndex)` over the GSM's annotation list.
 * The enforcer collects edges from every rule in [OrderRules.all] and applies
 * a stable topological sort that preserves original index order when no
 * constraint exists.
 *
 * Adding a rule is one new `data object` plus one entry in [OrderRules.all].
 */
sealed interface OrderRule {
    /** Stable identifier for diagnostics and toggling. */
    val name: String

    /**
     * Partial-order edges. Each pair `(i, j)` means "annotations[i] must
     * precede annotations[j] in the final order".
     */
    fun edges(annotations: List<AnnotationInfo>): List<Pair<Int, Int>>
}

object OrderRules {
    /**
     * Active rule set. Order in this list does not matter — edges from every
     * rule are merged before topological sort.
     */
    val all: List<OrderRule> =
        listOf(
            ObjectIdChangedFirstRule,
            DamageLifetimeRule,
            SameCardIncrementalRule,
            TokenCreatedFirstRule,
            PhaseOrStepFirstRule,
            ResolutionLifecycleRule,
            AbilityCreationFirstRule,
            SourceSacrificeCostRule,
            ResolveTransferOrderingRule,
            SubmittedTargetsLeadsFrameRule,
            ShuffleFollowsArrivalRule,
        )
}

/**
 * Rule 1: ObjectIdChanged must precede any annotation referencing its new_id.
 *
 * The OIC handler populates the client identity map; downstream handlers expect
 * the mapping to exist when they encounter the new ID.
 */
data object ObjectIdChangedFirstRule : OrderRule {
    override val name: String = "object_id_changed_first"

    override fun edges(annotations: List<AnnotationInfo>): List<Pair<Int, Int>> {
        val newIdToOicIndex = mutableMapOf<Int, Int>()
        val transferById = mutableMapOf<Int, Int>()
        for ((i, ann) in annotations.withIndex()) {
            if (AnnotationType.ObjectIdChanged in ann.typeList) {
                val newId = ann.detailInt(DetailKeys.NEW_ID)
                if (newId != 0) newIdToOicIndex[newId] = i
            }
            if (AnnotationType.ZoneTransfer_af5a in ann.typeList) {
                ann.affectedIdsList.singleOrNull()?.let { transferById[it] = i }
            }
        }
        if (newIdToOicIndex.isEmpty()) return emptyList()

        val edges = mutableListOf<Pair<Int, Int>>()
        for ((i, ann) in annotations.withIndex()) {
            if (AnnotationType.ObjectIdChanged in ann.typeList) continue
            for (refId in referencedIds(ann)) {
                val oicIndex = newIdToOicIndex[refId] ?: continue
                edges.add(oicIndex to i) // OIC must come before this annotation
            }
        }
        // The arrival must play before the rename that retires its intermediate identity.
        for ((newId, renameIndex) in newIdToOicIndex) {
            val original = annotations[renameIndex].detailInt(DetailKeys.ORIG_ID)
            if (original !in newIdToOicIndex) continue
            val arrivalIndex = transferById[original] ?: continue
            val departureIndex = transferById[newId] ?: continue
            val middle = annotations[arrivalIndex].detailInt(DetailKeys.ZONE_DEST)
            val publicMiddle = middle == ZoneIds.BATTLEFIELD || middle in ZoneIds.graveyards
            if (publicMiddle && annotations[departureIndex].detailInt(DetailKeys.ZONE_SRC) == middle) {
                edges.add(arrivalIndex to renameIndex)
            }
        }
        return edges
    }
}

/**
 * A hit to or from an identity introduced onto the battlefield follows its arrival.
 * A temporary battlefield object's hit also precedes the rename that retires it.
 */
data object DamageLifetimeRule : OrderRule {
    override val name = "damage_lifetime"

    override fun edges(annotations: List<AnnotationInfo>): List<Pair<Int, Int>> {
        val hits = annotations.withIndex().filter { AnnotationType.DamageDealt_af5a in it.value.typeList }
        if (hits.isEmpty()) return emptyList()
        val renames =
            annotations
                .withIndex()
                .filter { AnnotationType.ObjectIdChanged in it.value.typeList }
                .associateBy { it.value.detailInt(DetailKeys.NEW_ID) }
        val arrivals = mutableMapOf<Int, Int>()
        val departures = mutableMapOf<Int, Int>()
        for ((index, annotation) in annotations.withIndex()) {
            if (AnnotationType.ZoneTransfer_af5a !in annotation.typeList) continue
            val id = annotation.affectedIdsList.singleOrNull() ?: continue
            val rename = renames[id] ?: continue
            if (annotation.detailInt(DetailKeys.ZONE_DEST) == ZoneIds.BATTLEFIELD) arrivals[id] = index
            if (annotation.detailInt(DetailKeys.ZONE_SRC) == ZoneIds.BATTLEFIELD) {
                departures[rename.value.detailInt(DetailKeys.ORIG_ID)] = rename.index
            }
        }
        if (arrivals.isEmpty()) return emptyList()
        return buildList {
            for ((index, hit) in hits) {
                for (id in hit.affectedIdsList + hit.affectorId) {
                    val arrival = arrivals[id] ?: continue
                    add(arrival to index)
                    departures[id]?.let { add(index to it) }
                }
            }
            if (isEmpty()) return@buildList
            hits.zipWithNext().forEach { (before, after) -> add(before.index to after.index) }
            // Keep a published player-damage bundle together if its source's arrival delays the hit.
            val playerHits =
                hits
                    .filter { it.value.affectorId in arrivals }
                    .groupBy { it.value.affectorId to it.value.affectedIdsList }
            for ((index, ann) in annotations.withIndex()) {
                val followsDamage =
                    AnnotationType.SyntheticEvent in ann.typeList ||
                        (AnnotationType.ModifiedLife in ann.typeList && ann.detailInt(DetailKeys.LIFE) < 0)
                if (!followsDamage) continue
                playerHits[ann.affectorId to ann.affectedIdsList]
                    .orEmpty()
                    .filter { it.index < index }
                    .forEach { add(it.index to index) }
            }
        }
    }
}

/**
 * A card that entered a library in this frame arrives before the shuffle that retires its arrival id,
 * and a shuffle plays before the next shuffle or draw that renames its new ids.
 * protocol: Shuffle.library-lists-remaining, Shuffle.arrival-retired, Shuffle.redraw
 */
data object ShuffleFollowsArrivalRule : OrderRule {
    override val name: String = "shuffle_follows_arrival"

    override fun edges(annotations: List<AnnotationInfo>): List<Pair<Int, Int>> {
        val arrivals =
            annotations
                .withIndex()
                .filter { AnnotationType.ZoneTransfer_af5a in it.value.typeList }
                .flatMap { (index, transfer) -> transfer.affectedIdsList.map { it to index } }
                .toMap()
        val shuffles = annotations.withIndex().filter { AnnotationType.Shuffle in it.value.typeList }
        val renamedBy =
            shuffles
                .flatMap { (index, shuffle) -> shuffle.ids(DetailKeys.NEW_IDS).map { it to index } }
                .toMap()
        val renames = annotations.withIndex().filter { AnnotationType.ObjectIdChanged in it.value.typeList }
        val departures =
            renames.mapNotNull { (index, rename) -> renamedBy[rename.detailInt(DetailKeys.ORIG_ID)]?.to(index) }
        return departures +
            shuffles
                .flatMap { (index, shuffle) ->
                    shuffle.ids(DetailKeys.OLD_IDS).mapNotNull { id -> (arrivals[id] ?: renamedBy[id])?.to(index) }
                }.distinct()
    }

    private fun AnnotationInfo.ids(key: String): List<Int> = detailsList.filter { it.key == key }.flatMap { it.valueInt32List }
}

/**
 * Rule 2: Same-card incremental annotations must follow precedence order.
 *
 * When two annotation handlers both modify the same card via incremental entity
 * updates, the second builds on the first's output via a reverse scan. Wrong
 * order = stale entity state.
 */
data object SameCardIncrementalRule : OrderRule {
    override val name: String = "same_card_incremental"

    override fun edges(annotations: List<AnnotationInfo>): List<Pair<Int, Int>> = edges(annotations, emptyMap())

    fun edges(
        annotations: List<AnnotationInfo>,
        executionOwners: Map<Int, Int>,
    ): List<Pair<Int, Int>> {
        val sourceOwners = sourceResolutionOwners(annotations, executionOwners)
        val cardToAnnotations = mutableMapOf<Int, MutableList<Int>>()
        for ((i, ann) in annotations.withIndex()) {
            val spec = annotationSpec(ann) ?: continue
            for (cardId in cardIdsFor(ann, spec)) {
                if (cardId != 0) {
                    cardToAnnotations.getOrPut(cardId) { mutableListOf() }.add(i)
                }
            }
        }

        val edges = mutableListOf<Pair<Int, Int>>()
        for ((_, indices) in cardToAnnotations) {
            if (indices.size < 2) continue
            for (a in indices.indices) {
                for (b in a + 1 until indices.size) {
                    val idxA = indices[a]
                    val idxB = indices[b]
                    val precA = annotationSpec(annotations[idxA])?.precedence ?: continue
                    val precB = annotationSpec(annotations[idxB])?.precedence ?: continue
                    val types = annotations[idxA].typeList + annotations[idxB].typeList
                    if (AnnotationType.AttachmentCreated in types &&
                        AnnotationType.LayeredEffectCreated in types &&
                        annotations[idxA].affectorId in sourceOwners
                    ) {
                        continue
                    }
                    if (precA == precB) continue
                    if (precA < precB) {
                        edges.add(idxA to idxB)
                    } else {
                        edges.add(idxB to idxA)
                    }
                }
            }
        }
        return edges
    }
}

/**
 * Rule 3: TokenCreated must precede any annotation referencing the new token's
 * instanceId as affector or affected.
 *
 * Defense-in-depth — when [leyline.game.GamePlayback.shouldSplitOnLocalTurn]
 * doesn't kick in (opponent's turn, or a non-Mobilize keyword that bundles into
 * one GSM), this rule keeps token references after their TokenCreated within a
 * single GSM. When GSM-split fires, the trigger lifecycle and combat damage
 * land in separate GSMs and this rule is a no-op. The primary mechanism for
 * ordering tokens-before-damage is the GSM-split; this enforcer is a safety
 * net.
 *
 * The token's iid only enters the client identity map when TokenCreated is
 * processed; downstream annotations (DamageDealt from a Mobilize warrior,
 * TappedUntappedPermanent, etc.) need that mapping in place or the client
 * renders the damage before the token appears on the battlefield.
 */
data object TokenCreatedFirstRule : OrderRule {
    override val name: String = "token_created_first"

    override fun edges(annotations: List<AnnotationInfo>): List<Pair<Int, Int>> {
        val tokenIidToTcIndex = mutableMapOf<Int, Int>()
        for ((i, ann) in annotations.withIndex()) {
            if (AnnotationType.TokenCreated in ann.typeList) {
                for (iid in ann.affectedIdsList) {
                    if (iid != 0) tokenIidToTcIndex.putIfAbsent(iid, i)
                }
            }
        }
        if (tokenIidToTcIndex.isEmpty()) return emptyList()

        val edges = mutableListOf<Pair<Int, Int>>()
        for ((i, ann) in annotations.withIndex()) {
            if (AnnotationType.TokenCreated in ann.typeList) continue
            for (refId in referencedIds(ann)) {
                val tcIndex = tokenIidToTcIndex[refId] ?: continue
                if (tcIndex == i) continue
                edges.add(tcIndex to i)
            }
        }
        return edges
    }
}

/**
 * The initial contiguous phase group leads the frame's effects.
 * Later phase boundaries follow the effects preceding them, preserving
 * intermediate untap changes when several steps share a frame. A committed
 * Untap step also makes the first following marker a later boundary.
 */
data object PhaseOrStepFirstRule : OrderRule {
    override val name: String = "phase_or_step_first"

    override fun edges(annotations: List<AnnotationInfo>): List<Pair<Int, Int>> = edges(annotations, null)

    fun edges(
        annotations: List<AnnotationInfo>,
        frameEntryStep: Step?,
    ): List<Pair<Int, Int>> {
        val posmIndices =
            annotations.indices.filter {
                annotations[it].isPhaseMarker()
            }
        if (posmIndices.isEmpty()) return emptyList()
        val nonPosmIndices =
            annotations.indices.filter {
                !annotations[it].isPhaseMarker()
            }
        if (nonPosmIndices.isEmpty()) return emptyList()

        val edges = mutableListOf<Pair<Int, Int>>()
        // Only the initial contiguous phase group may lead earlier effects.
        // Later boundaries retain the chronology of intervening effects.
        val resumesUntap =
            frameEntryStep == Step.Untap &&
                annotations[posmIndices.first()].detailInt(DetailKeys.STEP) != Step.Untap.number
        val firstGroupEnd =
            if (resumesUntap) {
                -1
            } else {
                posmIndices.first().let { first ->
                    var end = first
                    while (end + 1 in posmIndices) end++
                    end
                }
            }
        for (posm in posmIndices) {
            for (other in nonPosmIndices) {
                if (posm <= firstGroupEnd) {
                    edges.add(posm to other)
                } else if (other < posm) {
                    edges.add(other to posm)
                }
            }
        }
        return edges
    }
}

/** The number a die rolled or the outcome of a coin flip. */
internal fun isRandomResult(annotation: AnnotationInfo): Boolean =
    AnnotationType.DieRoll in annotation.typeList || AnnotationType.CoinFlip in annotation.typeList

/**
 * Resolution effects precede completion. A spell becoming a permanent keeps its
 * stack ID, so that ID can also name a layer or attachment created on entry.
 */
data object ResolutionLifecycleRule : OrderRule {
    override val name: String = "resolution_lifecycle"

    override fun edges(annotations: List<AnnotationInfo>): List<Pair<Int, Int>> = edges(annotations, emptyMap())

    fun edges(
        annotations: List<AnnotationInfo>,
        executionOwners: Map<Int, Int>,
        sagaInstanceIds: Set<Int> = emptySet(),
    ): List<Pair<Int, Int>> {
        val lifecycle = indexLifecycle(annotations)
        val sourceAbilities = sourceResolutionOwners(annotations, executionOwners)
        return buildList {
            for ((abilityId, completion) in lifecycle.completions) {
                lifecycle.deletions[abilityId]?.forEach { add(completion to it) }
            }
            addAll(sagaRetirementEdges(annotations, lifecycle.completions, sagaInstanceIds))
            addAll(randomResultEdges(annotations, lifecycle.starts))
            for ((index, annotation) in annotations.withIndex()) {
                if (AnnotationType.MultistepEffectStarted in annotation.typeList) {
                    lifecycle.starts[annotation.affectorId]?.let { add(it to index) }
                    continue
                }
                if (AnnotationType.MultistepEffectComplete in annotation.typeList) {
                    lifecycle.completions[annotation.affectorId]?.let { add(index to it) }
                    continue
                }
                val reallocation = reallocationOf(annotations, annotation)
                val originalId = annotations.getOrNull(reallocation)?.detailInt(DetailKeys.ORIG_ID)
                if (!isResolutionEffect(annotation, lifecycle.starts.keys, originalId)) continue
                val id = annotation.affectorId
                if (addEntryEffect(annotation, index, lifecycle.completions[id], lifecycle.entries[id])) continue
                if (AnnotationType.LayeredEffectCreated in annotation.typeList && annotation.affectorId in sourceAbilities) {
                    annotations.indices
                        .filter {
                            AnnotationType.AttachmentCreated in annotations[it].typeList &&
                                annotations[it].affectorId == annotation.affectorId
                        }.forEach { add(it to index) }
                }
                val owner = if (annotation.affectorId in lifecycle.starts) annotation.affectorId else sourceAbilities[annotation.affectorId]
                if (reallocation >= 0) lifecycle.starts[owner]?.let { add(it to reallocation) }
                if (reallocation >= 0) addRevealEdges(annotations, reallocation, index)
                lifecycle.starts[owner]?.let { add(it to index) }
                lifecycle.completions[owner]?.let { add(index to it) }
            }
        }
    }

    /** protocol: DieRoll.within-resolution, CoinFlip.within-resolution */
    private fun randomResultEdges(
        annotations: List<AnnotationInfo>,
        starts: Map<Int, Int>,
    ): List<Pair<Int, Int>> =
        buildList {
            for ((index, annotation) in annotations.withIndex()) {
                if (!isRandomResult(annotation)) continue
                val start = starts[annotation.affectorId] ?: continue
                add(start to index)
                for (later in index + 1 until annotations.size) {
                    if (later != start && annotations[later].affectorId == annotation.affectorId) add(index to later)
                }
            }
        }

    /** The index of the ObjectIdChanged that gave a transfer's moved object its ID, or -1. */
    private fun reallocationOf(
        annotations: List<AnnotationInfo>,
        annotation: AnnotationInfo,
    ): Int {
        if (AnnotationType.ZoneTransfer_af5a !in annotation.typeList) return -1
        val movedId = annotation.affectedIdsList.firstOrNull()
        return annotations.indexOfFirst {
            AnnotationType.ObjectIdChanged in it.typeList && it.detailInt(DetailKeys.NEW_ID) == movedId
        }
    }

    /** A returned card's reveal is written between its ObjectIdChanged and its transfer; keep it there. */
    private fun MutableList<Pair<Int, Int>>.addRevealEdges(
        annotations: List<AnnotationInfo>,
        reallocation: Int,
        transfer: Int,
    ) {
        for (reveal in reallocation + 1 until transfer) {
            if (AnnotationType.RevealedCardCreated !in annotations[reveal].typeList) continue
            add(reallocation to reveal)
            add(reveal to transfer)
        }
    }

    private data class Lifecycle(
        val starts: Map<Int, Int>,
        val completions: Map<Int, Int>,
        val deletions: Map<Int, List<Int>>,
        val entries: Map<Int, Int>,
    )

    private fun indexLifecycle(annotations: List<AnnotationInfo>): Lifecycle {
        val starts = mutableMapOf<Int, Int>()
        val completions = mutableMapOf<Int, Int>()
        val deletions = mutableMapOf<Int, MutableList<Int>>()
        val entries = mutableMapOf<Int, Int>()
        val ambiguous = mutableSetOf<Int>()
        for ((index, annotation) in annotations.withIndex()) {
            when {
                AnnotationType.ResolutionStart in annotation.typeList -> starts.putIfAbsent(annotation.affectorId, index)
                AnnotationType.ResolutionComplete in annotation.typeList ->
                    if (completions.put(annotation.affectorId, index) != null) ambiguous.add(annotation.affectorId)
                annotation.isPermanentEntry() ->
                    annotation.affectedIdsList.singleOrNull()?.let { id ->
                        if (entries.put(id, index) != null) ambiguous.add(id)
                    }
                AnnotationType.AbilityInstanceDeleted in annotation.typeList ->
                    annotation.affectedIdsList.forEach {
                        deletions.getOrPut(it) { mutableListOf() }.add(index)
                    }
            }
        }
        entries.keys.removeAll(ambiguous)
        return Lifecycle(starts, completions, deletions, entries)
    }

    private fun MutableList<Pair<Int, Int>>.addEntryEffect(
        annotation: AnnotationInfo,
        index: Int,
        complete: Int?,
        entry: Int?,
    ): Boolean {
        if (entry == null || complete == null) return false
        when {
            AnnotationType.LayeredEffectCreated in annotation.typeList -> {
                add(complete to index)
                add(index to entry)
            }
            AnnotationType.AttachmentCreated in annotation.typeList -> {
                add(complete to entry)
                add(entry to index)
            }
            else -> return false
        }
        return true
    }

    private fun AnnotationInfo.isPermanentEntry(): Boolean =
        AnnotationType.ZoneTransfer_af5a in typeList &&
            detailString(DetailKeys.CATEGORY) == TransferCategory.Resolve.label &&
            detailInt(DetailKeys.ZONE_SRC) == ZoneIds.STACK &&
            detailInt(DetailKeys.ZONE_DEST) == ZoneIds.BATTLEFIELD

    private fun isResolutionEffect(
        annotation: AnnotationInfo,
        resolutionOwners: Set<Int>,
        originalId: Int?,
    ): Boolean =
        AnnotationType.LayeredEffectCreated in annotation.typeList ||
            AnnotationType.ControllerChanged in annotation.typeList ||
            AnnotationType.AttachmentCreated in annotation.typeList ||
            (
                AnnotationType.ZoneTransfer_af5a in annotation.typeList &&
                    (
                        annotation.detailInt(DetailKeys.ZONE_SRC) != ZoneIds.STACK ||
                            (
                                annotation.detailString(DetailKeys.CATEGORY) == TransferCategory.Countered.label &&
                                    annotation.affectorId in resolutionOwners &&
                                    originalId != null &&
                                    originalId != annotation.affectorId
                            )
                    )
            )

    private fun sagaRetirementEdges(
        annotations: List<AnnotationInfo>,
        completions: Map<Int, Int>,
        sagaInstanceIds: Set<Int>,
    ): List<Pair<Int, Int>> =
        buildList {
            for (transfer in annotations) {
                if (AnnotationType.ZoneTransfer_af5a !in transfer.typeList ||
                    transfer.detailString(DetailKeys.CATEGORY) != "Sacrifice" ||
                    transfer.affectorId != 0
                ) {
                    continue
                }
                val movedId = transfer.affectedIdsList.firstOrNull() ?: continue
                if (movedId !in sagaInstanceIds) continue
                val reallocation =
                    annotations.indexOfFirst {
                        AnnotationType.ObjectIdChanged in it.typeList && it.detailInt(DetailKeys.NEW_ID) == movedId
                    }
                if (reallocation < 0) continue
                val sourceId = annotations[reallocation].detailInt(DetailKeys.ORIG_ID)
                annotations.indices
                    .filter {
                        val annotation = annotations[it]
                        AnnotationType.AbilityInstanceDeleted in annotation.typeList &&
                            annotation.affectorId == sourceId &&
                            annotation.affectedIdsList.any { abilityId -> abilityId in completions }
                    }.forEach { add(it to reallocation) }
            }
        }
}

/**
 * Ability creation precedes costs and accepted actions owned by that ability, and life paid to an
 * ability precedes that ability's deletion.
 * protocol: ModifiedLife.affector
 */
data object AbilityCreationFirstRule : OrderRule {
    override val name = "ability_creation_first"

    override fun edges(annotations: List<AnnotationInfo>): List<Pair<Int, Int>> =
        buildList {
            for ((index, created) in annotations.withIndex()) {
                if (AnnotationType.AbilityInstanceCreated !in created.typeList) continue
                val abilityId = created.affectedIdsList.firstOrNull() ?: continue
                val deleted =
                    annotations.indexOfFirst { AnnotationType.AbilityInstanceDeleted in it.typeList && abilityId in it.affectedIdsList }
                for ((otherIndex, other) in annotations.withIndex()) {
                    if (otherIndex != index && (other.affectorId == abilityId || abilityId in other.affectedIdsList)) {
                        add(index to otherIndex)
                    }
                    val lifePayment = AnnotationType.ModifiedLife in other.typeList || AnnotationType.SyntheticEvent in other.typeList
                    if (deleted >= 0 && lifePayment && other.affectorId == abilityId) {
                        add(otherIndex to deleted)
                    }
                }
            }
        }
}

/**
 * A stack activation can tap its own source or spend mana before sacrificing it.
 * The frame's sacrifice links name each such ability and source. The move itself does not
 * say so: a replacement effect can send the sacrificed card to exile.
 */
data object SourceSacrificeCostRule : OrderRule {
    override val name = "source_sacrifice_cost"

    override fun edges(annotations: List<AnnotationInfo>): List<Pair<Int, Int>> = edges(annotations, emptyList())

    fun edges(
        annotations: List<AnnotationInfo>,
        persistentAnnotations: List<AnnotationInfo>,
    ): List<Pair<Int, Int>> =
        buildList {
            for (link in persistentAnnotations) {
                if (AnnotationType.LinkInfo !in link.typeList || link.detailInt(DetailKeys.LINK_TYPE) != 2) continue
                val ability = link.affectorId
                val source = link.affectedIdsList.singleOrNull() ?: continue
                val change =
                    annotations.indexOfFirst {
                        it.affectorId == ability &&
                            AnnotationType.ObjectIdChanged in it.typeList &&
                            it.detailInt(DetailKeys.ORIG_ID) == source
                    }
                if (change < 0) continue
                val renamed = annotations[change].detailInt(DetailKeys.NEW_ID)
                val move =
                    annotations.indexOfFirst { AnnotationType.ZoneTransfer_af5a in it.typeList && renamed in it.affectedIdsList }
                if (move < 0) continue
                for ((i, row) in annotations.withIndex()) {
                    val tapsSource = row.affectorId == ability && source in row.affectedIdsList
                    when {
                        AnnotationType.TappedUntappedPermanent in row.typeList && tapsSource ->
                            add(i to change)
                        AnnotationType.ManaPaid in row.typeList && ability in row.affectedIdsList ->
                            add(paymentEnd(annotations, i) to change)
                        AnnotationType.UserActionTaken in row.typeList && ability in row.affectedIdsList ->
                            add(move to i)
                    }
                }
            }
        }

    // A freshly activated mana source closes its payment bracket immediately after the last
    // unit. Mana from the pool has no such bracket.
    private fun paymentEnd(
        annotations: List<AnnotationInfo>,
        index: Int,
    ): Int {
        val next = annotations.getOrNull(index + 1) ?: return index
        val closes = AnnotationType.AbilityInstanceDeleted in next.typeList && next.affectorId == annotations[index].affectorId
        return if (closes) index + 1 else index
    }
}

/**
 * Rule 5: Resolve-category transfers are ordered by source zone.
 *
 * Stack exits are the resolving spell object leaving the stack: RS -> RC -> ZT.
 * Non-stack transfers are effects caused during ability resolution:
 * RS -> OIC -> ZT -> RC.
 */
data object ResolveTransferOrderingRule : OrderRule {
    override val name: String = "resolve_transfer_ordering"

    override fun edges(annotations: List<AnnotationInfo>): List<Pair<Int, Int>> {
        val rs = annotations.indexOfFirst { AnnotationType.ResolutionStart in it.typeList }
        val rc = annotations.indexOfLast { AnnotationType.ResolutionComplete in it.typeList }
        if (rs < 0 || rc < 0) return emptyList()

        val edges = mutableListOf<Pair<Int, Int>>()
        for ((i, ann) in annotations.withIndex()) {
            if (AnnotationType.ZoneTransfer_af5a !in ann.typeList) continue
            if (ann.detailString(DetailKeys.CATEGORY) != TransferCategory.Resolve.label) continue
            if (ann.detailInt(DetailKeys.ZONE_SRC) == ZoneIds.STACK) {
                edges.add(rs to rc)
                edges.add(rc to i)
                objectIdChangedIndexFor(annotations, ann)
                    ?.takeIf {
                        annotations[it].affectedIdsList.any { old ->
                            old ==
                                annotations[rc].affectorId
                        }
                    }?.let { edges.add(rc to it) }
            } else {
                objectIdChangedIndexFor(annotations, ann)?.let { edges.add(rs to it) }
                edges.add(rs to i)
                edges.add(i to rc)
            }
        }
        return edges
    }

    private fun objectIdChangedIndexFor(
        annotations: List<AnnotationInfo>,
        zoneTransfer: AnnotationInfo,
    ): Int? {
        val movedId = zoneTransfer.affectedIdsList.firstOrNull() ?: return null
        return annotations
            .indexOfFirst {
                AnnotationType.ObjectIdChanged in it.typeList && it.detailInt(DetailKeys.NEW_ID) == movedId
            }.takeIf { it >= 0 }
    }
}

/**
 * Rule 6: PlayerSubmittedTargets leads its GSM.
 *
 * The client narrates a confirmed targeted cast as target submission first,
 * then the mana-ability bracket, payment, and the cast confirm in their
 * original order. Nothing orders ahead of the submission within its GSM
 * except a phase marker, so every PSuT gets an edge to every other
 * annotation apart from phase markers (which [PhaseOrStepFirstRule]
 * already places ahead — excluding it here avoids a cycle). Constraining
 * only PSuT keeps the rest of the frame stable instead of hoisting
 * unconstrained annotations past the payment block.
 *
 * A targeted activation already has an instance when its target request
 * appears. Creation belongs to that earlier frame. Submission names the
 * same instance and precedes the mana abilities used to pay for it.
 * Repeating the activation starts a fresh instance before targeting again.
 *
 * PSuT references the spell's stack iid from allocation, never a same-frame
 * ObjectIdChanged new_id — otherwise [ObjectIdChangedFirstRule] would demand
 * OIC-before-PSuT while this rule demands the reverse, and the resulting
 * cycle would fall back to input order.
 */
data object SubmittedTargetsLeadsFrameRule : OrderRule {
    override val name: String = "submitted_targets_leads_frame"

    override fun edges(annotations: List<AnnotationInfo>): List<Pair<Int, Int>> {
        val psutIndices =
            annotations.indices.filter {
                AnnotationType.PlayerSubmittedTargets in annotations[it].typeList
            }
        if (psutIndices.isEmpty()) return emptyList()
        val followerIndices =
            annotations.indices.filter {
                val types = annotations[it].typeList
                AnnotationType.PlayerSubmittedTargets !in types && !annotations[it].isPhaseMarker()
            }
        if (followerIndices.isEmpty()) return emptyList()

        val edges = mutableListOf<Pair<Int, Int>>()
        for (psut in psutIndices) {
            for (follower in followerIndices) {
                edges.add(psut to follower)
            }
        }
        return edges
    }
}

// ---- Helpers shared across rules ----------------------------------------

/** A turn start sits between its phase rows, so it moves with them. */
private fun AnnotationInfo.isPhaseMarker(): Boolean =
    AnnotationType.PhaseOrStepModified in typeList || AnnotationType.NewTurnStarted in typeList

/**
 * Incremental entity annotation metadata for same-card chaining
 * ([SameCardIncrementalRule]).
 *
 * Lower precedence = must come first when two types affect the same card.
 * [cardIdFromAffected] = true if the card ID is in affectedIds (most types),
 * false if it's in affectorId (LayeredEffectCreated, AttachmentCreated).
 */
internal data class IncrementalSpec(
    val precedence: Int,
    val cardIdFromAffected: Boolean = true,
)

/**
 * Precedence table:
 * - LayeredEffectCreated BEFORE AttachmentCreated
 * - ControllerChanged BEFORE TappedUntapped
 *
 * Validated by puzzle fixtures under `data/puzzles/` exercising these orderings.
 */
internal val INCREMENTAL_SPECS: Map<AnnotationType, IncrementalSpec> =
    mapOf(
        AnnotationType.ControllerChanged to IncrementalSpec(0),
        AnnotationType.TappedUntappedPermanent to IncrementalSpec(1),
        AnnotationType.DamageDealt_af5a to IncrementalSpec(2),
        AnnotationType.CounterAdded to IncrementalSpec(3),
        AnnotationType.CounterRemoved to IncrementalSpec(3),
        AnnotationType.PowerToughnessModCreated to IncrementalSpec(4),
        AnnotationType.LayeredEffectCreated to IncrementalSpec(5, cardIdFromAffected = false),
        AnnotationType.AttachmentCreated to IncrementalSpec(6, cardIdFromAffected = false),
    )

/** Get the incremental spec for an annotation, or null if not applicable. */
internal fun annotationSpec(ann: AnnotationInfo): IncrementalSpec? = ann.typeList.firstNotNullOfOrNull { INCREMENTAL_SPECS[it] }

/** Extract card IDs from an annotation based on its spec. */
internal fun cardIdsFor(
    ann: AnnotationInfo,
    spec: IncrementalSpec,
): List<Int> =
    if (spec.cardIdFromAffected) {
        ann.affectedIdsList.toList()
    } else {
        if (ann.affectorId != 0) listOf(ann.affectorId) else emptyList()
    }

/** All IDs referenced by an annotation (affectedIds + affectorId). */
internal fun referencedIds(ann: AnnotationInfo): Set<Int> =
    buildSet {
        addAll(ann.affectedIdsList)
        if (ann.affectorId != 0) add(ann.affectorId)
    }

/** Extract int32 detail value by key, returns 0 if not found. */
internal fun AnnotationInfo.detailInt(key: String): Int =
    detailsList.firstOrNull { it.key == key }?.let {
        if (it.valueInt32Count > 0) it.getValueInt32(0) else 0
    } ?: 0

/** Extract string detail value by key, returns empty string if not found. */
internal fun AnnotationInfo.detailString(key: String): String =
    detailsList
        .firstOrNull { it.key == key }
        ?.let {
            if (it.valueStringCount > 0) it.getValueString(0) else null
        }.orEmpty()

/**
 * Source-owned effects can use a card affector while their ability owns the bracket. The ability's
 * `ResolutionStart` may lie in an earlier frame, when a choice paused the resolution, so its
 * completion and deletion in this frame are enough to name it.
 */
private fun sourceResolutionOwners(
    annotations: List<AnnotationInfo>,
    executionOwners: Map<Int, Int>,
): Map<Int, Int> {
    val starts = annotations.filter { AnnotationType.ResolutionStart in it.typeList }.map { it.affectorId }.toSet()
    val completed = annotations.filter { AnnotationType.ResolutionComplete in it.typeList }.map { it.affectorId }.toSet()
    return annotations
        .filter { AnnotationType.AbilityInstanceDeleted in it.typeList }
        .groupBy { it.affectorId }
        .mapNotNull { (source, deletions) ->
            deletions
                .flatMap { it.affectedIdsList }
                .distinct()
                .singleOrNull { it in completed }
                ?.let { source to it }
        }.toMap() + executionOwners.filterValues { it in starts }
}
