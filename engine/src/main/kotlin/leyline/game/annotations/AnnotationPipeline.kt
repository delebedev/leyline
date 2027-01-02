package leyline.game.annotations

import leyline.bridge.types.EffectId
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.GrpId
import leyline.bridge.types.InstanceId
import leyline.bridge.types.SeatId
import leyline.game.codes.CounterTypes
import leyline.game.codes.DetailKeys
import leyline.game.data.KeywordAbilityIds
import leyline.game.event.GameEvent
import leyline.game.event.abilityShuffling
import leyline.game.event.combatDamageFact
import leyline.game.mapping.FrameIdResolver
import leyline.game.mapping.PersistentFeedSet
import leyline.game.mapping.StateZoneProjection
import leyline.game.mapping.ZoneIds
import leyline.game.state.AbilityExhaustedKind
import leyline.game.state.AbilityWireIdentity
import leyline.game.state.AnnotationProjectionState
import leyline.game.state.CardRevealedKind
import leyline.game.state.CrewedThisTurnKind
import leyline.game.state.EffectTracker
import leyline.game.state.FrameContext
import leyline.game.state.InstanceRevealedToOpponentKind
import leyline.game.state.ManaCreatureDesignationKind
import leyline.game.state.ManaDetailsKind
import leyline.game.state.MechanicSourceFacts
import leyline.game.state.ModifiedTypeForCrewKind
import leyline.game.state.MutateLayeredEffectKind
import leyline.game.state.PersistentAnnotationKind
import leyline.game.state.PersistentAnnotationStore
import leyline.game.state.PersistentFeedFacts
import leyline.game.state.PredictedDirectDamageKind
import leyline.game.state.PromptProjectionFacts
import leyline.game.state.QualificationKind
import leyline.game.state.SaddledThisTurnKind
import leyline.game.state.TargetSpecFact
import leyline.game.state.TargetSpecKind
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.CounterType
import wotc.mtgo.gre.external.messaging.Messages.Phase
import wotc.mtgo.gre.external.messaging.Messages.Step

/**
 * Hosts the diff → annotations spine lifted out of StateMapper.
 *
 * Two frame shapes feed [StateMapper]:
 * - [computeAnnotations] — stages 1-3: transfer + combat + trigger-lifecycle
 *   assembly into a transient/persistent [AnnotationPipelineResult].
 * - [computeRemainingAnnotations] — stages 4-5: mechanic + effect annotations
 *   and persistent-store batch computation.
 *
 * The shared annotation-time resolvers live on [AnnotationContext]; the
 * per-mechanic emitters live behind the [contributors] registry.
 * [EarthbendEmitter] and `buildAbilityExhaustedAnnotations` stay as spine-called
 * emitters. Earthbend is effect-diff-channel coupled and does not fit the
 * contributor contract; ability-exhaustion projection maps final cut rows.
 *
 * Transfer-model patchers (decayed-cleanup, delayed-trigger holders, reveal
 * proxies, redaction) deliberately stay in StateMapper: they reassign the
 * transfer result / mutate GSM zones and flow into GSM assembly, so they belong
 * to the mapper's mutation boundary rather than this annotation host.
 */
@Suppress("LargeClass")
object AnnotationPipeline {
    /**
     * Mechanic contributors, listed in [AnnotationContributor.rank] order.
     *
     * This is a documentation + fitness anchor, NOT a runtime dispatch list:
     * membership here does not wire a contributor in. The spine invokes each
     * contributor explicitly at its phase-correct call site, because both the
     * transient ordering and the shared effect-id allocator (`effects.nextEffectId()`,
     * drawn by crew / reconfigure / mutate-merge alike) are load-bearing — a flat
     * rank-sorted pass would reorder emitted ids and positions. [rank] is
     * descriptive: it records the canonical contribution order the call sites
     * already follow. The boundary fitness function asserts over this list; a new
     * contributor must be both registered here and invoked at a call site.
     *
     * **Placement for a new mechanic's annotation emission:**
     * - Persistent lifecycle annotation (dedup/expire tracked across GSMs) →
     *   a [leyline.game.state.PersistentAnnotationKind] row in
     *   [leyline.game.state.PersistentAnnotationKinds.all].
     * - Transient annotation tied to a zone-transfer, combat, or phase spine
     *   event → emit inline at that event's existing call site (see
     *   [assembleTransferAndCombatAnnotations]).
     * - Mechanic-scoped transient annotation independent of spine ordering →
     *   an [AnnotationContributor] entry here.
     * - Effect-id-lifecycle annotation (boost/keyword-style continuous effect)
     *   → the [EffectTracker] diff channel in the tentative projection planner,
     *   not this registry.
     */
    val contributors: List<AnnotationContributor> =
        listOf(
            ConvokeContributor,
            RevealStateContributor,
            TargetSpecContributor,
            PredictedDirectDamageContributor,
            ManaDetailsContributor,
            MutateMergeContributor,
            VehicleAttachContributor,
        )

    private val stateBasedTransfers =
        setOf(
            TransferCategory.SbaDamage,
            TransferCategory.SbaDeathtouch,
            TransferCategory.SbaZeroToughness,
            TransferCategory.SbaLegendRule,
            TransferCategory.SbaUnattachedAura,
        )

    /** Unfinalized transients plus persistent annotation computation. */
    internal data class RemainingAnnotationsResult(
        val transient: List<AnnotationInfo>,
        val persistent: List<AnnotationInfo>,
        val batch: PersistentAnnotationStore.BatchResult,
        val consumedTargetSpecs: List<TargetSpecFact>,
    )

    /** Stages 2-3 of the annotation pipeline: transfers → annotations + combat. */
    internal data class AnnotationPipelineResult(
        val annotations: MutableList<AnnotationInfo>,
        val transferPersistent: MutableList<AnnotationInfo>,
        val combatResult: CombatAnnotationResult,
        val sacrificePaymentUnitsByCastEvent: Map<Int, Set<Int>>,
    )

    internal fun computeAnnotations(
        ctx: AnnotationContext,
        transferResult: TransferResult,
        actingSeat: Int,
        annotationJournal: AnnotationProjectionState.Planner = ctx.editor.annotations,
    ): AnnotationPipelineResult {
        val events = ctx.events
        val movesByCard = transferResult.transfers.groupBy { it.forgeCardId }
        val combatResult =
            CombatAnnotations.combatAnnotations(
                events = events,
                idResolver = { cardId, precedingMoves ->
                    val moves = movesByCard[cardId].orEmpty()
                    val arrival =
                        moves.lastOrNull { transfer ->
                            precedingMoves != null &&
                                transfer.moveOrder?.let { it < precedingMoves } == true &&
                                (transfer.destZoneId == ZoneIds.BATTLEFIELD || transfer.destZoneId == ZoneIds.STACK)
                        }
                    // Staged paths start with the published pre-frame identity. Specialized spell paths
                    // can synthesize moves without an order and use the last transfer's original stack ID.
                    val previous =
                        moves.firstOrNull()?.takeIf { it.newId in transferResult.transientTransferObjectIds }
                            ?: moves.lastOrNull()
                    (arrival?.newId ?: previous?.origId)?.let(::InstanceId) ?: ctx.frameIds.cardIid(cardId)
                },
            )
        val stateZoneFacts = StateZoneProjection.zoneTransferFacts(ctx.snap)
        val paradigmSourceStackIidLookup: (ForgeCardId, ForgeCardId?) -> Int? = { forgeCardId, eventSourceCardId ->
            StateZoneProjection.paradigmSourceStackIid(
                facts = stateZoneFacts,
                forgeCardId = forgeCardId,
                eventSourceForgeCardId = eventSourceCardId,
                stackIidLookup = annotationJournal::paradigmSourceStackIidFor,
            )
        }
        val (annotations, transferPersistent) =
            assembleTransferAndCombatAnnotations(
                events = events,
                transferResult = transferResult,
                actingSeat = actingSeat,
                combatResult = combatResult,
                ctx = ctx,
                annotationJournal = annotationJournal,
                paradigmSourceStackIidLookup = paradigmSourceStackIidLookup,
            )
        return AnnotationPipelineResult(annotations, transferPersistent, combatResult, ctx.sacrificeManaPlan.claimedUnitsByCastEvent)
    }

    /**
     * Assemble stages 2-3 around the key invariant for lethal damage:
     * DamageDealt must land before the victim's destroy transfer.
     */
    @Suppress("LongMethod", "CyclomaticComplexMethod")
    internal fun assembleTransferAndCombatAnnotations(
        events: List<GameEvent>,
        transferResult: TransferResult,
        actingSeat: Int,
        combatResult: CombatAnnotationResult,
        ctx: AnnotationContext? = null,
        annotationJournal: AnnotationProjectionState.Planner = AnnotationProjectionState.Planner(AnnotationProjectionState()),
        paradigmSourceStackIidLookup: (ForgeCardId, ForgeCardId?) -> Int? = { forgeCardId, _ ->
            annotationJournal.paradigmSourceStackIidFor(forgeCardId)
        },
    ): Pair<MutableList<AnnotationInfo>, MutableList<AnnotationInfo>> {
        val frameIds = ctx?.frameIds
        val annotations = mutableListOf<AnnotationInfo>()
        val transferPersistent = mutableListOf<AnnotationInfo>()
        val lethalDamageVictims =
            events
                .filterIsInstance<GameEvent.DamageDealtToCard>()
                .map { it.targetCardId }
                .toSet()
        // Activated-ability affector map: forgeCardId → queue of AB iids. Stamps
        // affectorId on cost-paid transfers (cycling discard, channel discard,
        // unearth GY→BF return) so the resulting annotation ties the transfer
        // back to the ability instance that caused it.
        //
        // Restricted to categories that are plausibly the "ability put X here"
        // outcome — Discard (cycling/channel cost), Resolve (unearth GY→BF) —
        // so an unrelated transfer for the same card later in the same frame
        // (e.g., a bounce trigger BF→Hand) doesn't get the AB iid stamped.
        //
        // Backed by a mutable per-card queue so chained activations on the
        // same card in one frame burn distinct AB iids in order; the same
        // forgeCardId stamping the same iid twice would conflate transfers.
        val activatedAbilityAffectors: MutableMap<ForgeCardId, ArrayDeque<Int>> =
            if (frameIds != null) {
                events
                    .filterIsInstance<GameEvent.SpellCast>()
                    .filter { it.isAbility && !it.isTrigger }
                    .map { it.cardId to AnnotationContext.stackAbilityIid(it.abilityForgeId, it.cardId, frameIds) }
                    .groupBy({ it.first }, { it.second })
                    .mapValues { (_, iids) -> ArrayDeque(iids) }
                    .toMutableMap()
            } else {
                mutableMapOf()
            }
        val patchedTransfers =
            if (activatedAbilityAffectors.isEmpty()) {
                transferResult.transfers
            } else {
                transferResult.transfers.map { transfer ->
                    val canCarryAffector =
                        transfer.affectorId == 0 &&
                            (
                                transfer.category == TransferCategory.Discard ||
                                    transfer.category == TransferCategory.Resolve
                            )
                    if (!canCarryAffector) return@map transfer
                    val abIid = transfer.forgeCardId?.let { activatedAbilityAffectors[it]?.removeFirstOrNull() }
                    if (abIid != null) transfer.copy(affectorId = abIid) else transfer
                }
            }
        val (deferredTransfers, immediateTransfers) =
            patchedTransfers.partition { transfer ->
                transfer.category in stateBasedTransfers ||
                    (transfer.category == TransferCategory.Destroy && transfer.forgeCardId in lethalDamageVictims)
            }

        val manaCostSacrifices = ctx?.manaCostSacrifices?.values.orEmpty()

        fun emitTransfer(transfer: AppliedTransfer) {
            if (ctx != null) {
                events
                    .filterIsInstance<GameEvent.CompanionToHand>()
                    .firstOrNull { it.cardId == transfer.forgeCardId && it.originalInstanceId == transfer.origId }
                    ?.let { companion ->
                        annotations.addAll(
                            TransferAnnotations.companionPaymentAnnotations(
                                companion,
                                ctx.frameIds::cardIid,
                                { fid -> MechanicSourceProjection.manaAbilityGrpId(ctx.snap, fid) },
                            ),
                        )
                    }
            }
            val (transient, persistent) =
                TransferAnnotations.annotationsForTransfer(
                    transfer,
                    SeatId(actingSeat),
                    transfer.forgeCardId?.let {
                        ctx?.editor?.revealProxies?.lookup(it)
                    },
                    sacrificeMana = ctx?.sacrificeManaBracket(transfer),
                )
            // A mana ability's cost sacrifice is reported inside that activation's bracket.
            if (manaCostSacrifices.none { transfer in it }) annotations.addAll(transient)
            if (transfer.newId !in transferResult.transientTransferObjectIds) transferPersistent.addAll(persistent)
        }

        for (transfer in immediateTransfers) emitTransfer(transfer)
        // Snapshot-derived appearances (cast spells visible on the stack at snapshot time).
        val snapshotSourceIids = transferResult.stackAbilityAppearances.map { it.sourceCardInstanceId }.toSet()
        val snapshotAppearanceIids = transferResult.stackAbilityAppearances.map { it.abilityInstanceId }.toSet()
        val abilityLineage = annotationJournal
        val eventAbilityGrpIdsByIid =
            if (ctx != null) {
                events
                    .filterIsInstance<GameEvent.SpellCast>()
                    .associate { cast ->
                        val abilityIid = ctx.stackAbilityIid(cast.abilityForgeId, cast.cardId)
                        val grpId =
                            cast.abilityGrpId.takeIf { it != 0 }
                                ?: ctx.abilityGrpIdForSource(cast.cardId)
                        abilityIid to grpId
                    }
            } else {
                emptyMap()
            }
        for (a in transferResult.stackAbilityAppearances) {
            // Source-zone resolution prefers an explicit activation zone, then
            // the closed-frame mechanic fact, then the prior projection zone.
            val sourceZone = if (a.activationZoneId != 0) a.activationZoneId else a.sourceZoneId
            val abilityGrpId = eventAbilityGrpIdsByIid[a.abilityInstanceId] ?: a.grpId
            abilityLineage.recordAbility(
                AbilityWireIdentity(
                    abilityIid = a.abilityInstanceId,
                    sourceIidAtCreate = a.sourceCardInstanceId,
                    sourceZoneAtCreate = sourceZone,
                    abilityGrpId = abilityGrpId,
                ),
            )
            annotations.add(
                AnnotationBuilder.abilityInstanceCreated(
                    InstanceId(a.abilityInstanceId),
                    InstanceId(a.sourceCardInstanceId),
                    sourceZone,
                ),
            )
            if (!a.inPending &&
                TriggeringObjectProjection.shouldEmit(a.grpId, a.isActivatedAbility, a.voidTrigger, ctx?.environment?.cardReferences)
            ) {
                transferPersistent.add(
                    AnnotationBuilder.triggeringObject(
                        abilityInstanceId = InstanceId(a.abilityInstanceId),
                        sourceCardInstanceId = InstanceId(a.triggeringObjectInstanceId ?: a.sourceCardInstanceId),
                        sourceZone = a.triggeringObjectZoneId.takeIf { it != 0 } ?: sourceZone,
                        wardTargetingIid = ctx?.stackEntryIidByAbilityId(a.wardTargetingAbilityId),
                        successor = a.triggeringObjectSuccessor?.let(::InstanceId),
                    ),
                )
            }
            if (a.isActivatedDiscover) {
                transferPersistent.add(
                    AnnotationBuilder.linkInfoActivatedAbility(
                        abilityInstanceId = InstanceId(a.abilityInstanceId),
                        sourceCardInstanceId = InstanceId(a.sourceCardInstanceId),
                    ),
                )
            }
        }
        val discovers = transferResult.stackAbilityAppearances.filter { it.isActivatedDiscover }.map { it.abilityInstanceId }
        for (abilityId in transferResult.transfers.map { it.affectorId }.distinct() - discovers) {
            val sacrificed = transferResult.sacrificedSource(abilityId, events, annotationJournal) ?: continue
            transferPersistent.add(AnnotationBuilder.linkInfoActivatedAbility(InstanceId(abilityId), InstanceId(sacrificed.origId)))
        }
        val snapshotDisappearanceIids = transferResult.stackAbilityDisappearances.map { it.abilityInstanceId }.toSet()
        // Event-driven trigger lifecycle. With auto-pass on the local turn the
        // trigger can fire and resolve between two snapshots so the snap-diff
        // misses both halves; with the per-trigger GSM split (GamePlayback)
        // each half lands in its own GSM, so cast and resolve events arrive in
        // separate drains. We emit the cast-side annotations from cast events
        // and the resolve-side from resolve events independently — guarding
        // against double-emission when the snap-diff also caught the
        // appearance/disappearance.
        var damageResidualLifeAnnotations = emptyList<AnnotationInfo>()
        var resolutionOwnedDamageInserted = false
        if (ctx != null) {
            emitTriggerLifecycleAnnotations(
                ctx = ctx,
                transferResult = transferResult,
                snapshotSourceIids = snapshotSourceIids,
                snapshotAppearanceIids = snapshotAppearanceIids,
                snapshotDisappearanceIids = snapshotDisappearanceIids,
                annotations = annotations,
                transferPersistent = transferPersistent,
                annotationJournal = annotationJournal,
                paradigmSourceStackIidLookup = paradigmSourceStackIidLookup,
            )
            val owner = resolutionDamageOwner(ctx, annotations, combatResult, patchedTransfers)
            damageResidualLifeAnnotations = insertResolutionEventAnnotations(ctx, annotations, combatResult, owner)
            resolutionOwnedDamageInserted = owner != null
        }
        for (d in transferResult.stackAbilityDisappearances) {
            val lineage = abilityLineage.consumeAbility(d.abilityInstanceId)
            val sourceCardInstanceId = lineage?.sourceIidAtCreate ?: d.sourceCardInstanceId
            annotations.add(
                AnnotationBuilder.abilityInstanceDeleted(
                    InstanceId(d.abilityInstanceId),
                    InstanceId(sourceCardInstanceId),
                ),
            )
        }
        // Natural untap changes belong between their phase boundaries.
        val naturalUntaps = naturalUntapEventIndices(events, ctx?.frameEntryStep)
        for ((index, event) in events.withIndex()) {
            if (event is GameEvent.TurnStarted) {
                // The beginning-phase row that announces a turn names no seat.
                annotations.add(AnnotationBuilder.phaseOrStepModified(SeatId(0), Phase.Beginning_a549.number, Step.None_a2cb.number))
                annotations.add(AnnotationBuilder.newTurnStarted(event.seatId))
            } else if (event is GameEvent.PhaseChanged) {
                annotations.add(AnnotationBuilder.phaseOrStepModified(event.seatId, event.phase, event.step))
            } else if (event is GameEvent.CardPhased && !event.phasedOut && ctx != null) {
                annotations.add(AnnotationBuilder.phasedPermanent(ctx.frameIds.cardIid(event.cardId), false))
            } else if (event is GameEvent.CardTapped && index in naturalUntaps && ctx != null) {
                val iid = ctx.frameIds.cardIid(event.cardId)
                annotations.add(AnnotationBuilder.tappedUntappedPermanent(iid, iid, false))
            }
        }
        if (!resolutionOwnedDamageInserted) annotations.addAll(combatResult.annotations)
        annotations.addAll(damageResidualLifeAnnotations)
        // The next SBA pass can depend on a move from the previous pass. Snapshot order follows zones.
        for (transfer in deferredTransfers.sortedBy { it.moveOrder ?: Int.MAX_VALUE }) emitTransfer(transfer)
        return annotations to transferPersistent
    }

    /**
     * Find the single resolution that can own the noncombat damage bundle.
     *
     * A resolving card spell is identified by its Stack-origin Resolve transfer;
     * triggered and activated abilities use their stack-ability lifecycle identity.
     * Frames without exactly one owner retain the existing append behavior rather
     * than guessing across mixed or unrelated damage.
     */
    private fun resolutionDamageOwner(
        ctx: AnnotationContext,
        annotations: List<AnnotationInfo>,
        combat: CombatAnnotationResult,
        transfers: List<AppliedTransfer>,
    ): Int? {
        if (combat.resolutionOwnedAnnotations.isEmpty()) return null

        val ownerIids =
            buildSet {
                transfers
                    .asSequence()
                    .filter { it.category == TransferCategory.Resolve && it.srcZoneId == ZoneIds.STACK }
                    .mapTo(this) { it.origId }
                ctx.events
                    .asSequence()
                    .filterIsInstance<GameEvent.SpellResolved>()
                    .filter { it.isTrigger || it.isAbility }
                    .mapTo(this) { ctx.stackAbilityIid(it.abilityForgeId, it.cardId) }
            }
        val owner = ownerIids.singleOrNull() ?: return null
        return owner.takeIf {
            annotations.any { row -> AnnotationType.ResolutionStart in row.typeList && row.affectorId == owner } &&
                annotations.any { row -> AnnotationType.ResolutionComplete in row.typeList && row.affectorId == owner }
        }
    }

    @Suppress("ElseCaseInsteadOfExhaustiveWhen")
    private fun insertResolutionEventAnnotations(
        ctx: AnnotationContext,
        annotations: MutableList<AnnotationInfo>,
        combat: CombatAnnotationResult,
        damageOwner: Int?,
    ): List<AnnotationInfo> {
        val events = ctx.events
        val payloadsByAffector = linkedMapOf<Int, MutableList<AnnotationInfo>>()
        val unmatched = mutableListOf<AnnotationInfo>()
        val damageResiduals = mutableListOf<AnnotationInfo>()
        val lastHit = if (damageOwner == null) -1 else events.indexOfLast { it.combatDamageFact() == false }
        val gainsAfterDamage = mutableListOf<AnnotationInfo>()

        fun addPayload(
            affectorId: Int,
            annotation: AnnotationInfo,
        ) {
            if (affectorId == 0) {
                unmatched.add(annotation)
            } else {
                payloadsByAffector.getOrPut(affectorId) { mutableListOf() }.add(annotation)
            }
        }

        events.forEachIndexed { index, event ->
            when (event) {
                is GameEvent.SchemeSetInMotion -> {
                    addPayload(0, AnnotationBuilder.schemeSetInMotion(event.seatId, event.schemeGrpId))
                }
                is GameEvent.CardPhased -> {
                    if (!event.phasedOut) return@forEachIndexed
                    val affector = resolvingAffector(ctx, event.affectorAbilityForgeId, event.affectorSpellCardId)
                    addPayload(
                        affector,
                        AnnotationBuilder.phasedPermanent(
                            ctx.frameIds.cardIid(event.cardId),
                            event.phasedOut,
                            InstanceId(affector).takeIf { affector != 0 },
                        ),
                    )
                }
                is GameEvent.CoinFlipped -> {
                    val affector = resolvingAffector(ctx, event.abilityForgeId, event.sourceCardId)
                    addPayload(
                        affector,
                        AnnotationBuilder.coinFlip(InstanceId(affector), event.flipperSeatId, event.result),
                    )
                }
                is GameEvent.DieRolled -> {
                    val affector = resolvingAffector(ctx, event.abilityForgeId, event.sourceCardId)
                    addPayload(affector, AnnotationBuilder.dieRoll(InstanceId(affector).takeIf { affector != 0 }, event))
                }
                is GameEvent.LifeChanged -> {
                    if (index in combat.damageLifeEvents) return@forEachIndexed
                    val delta = event.newLife - event.oldLife
                    if (delta == 0) return@forEachIndexed
                    // protocol: ModifiedLife.affector. One loss can cover several hits, but each
                    // gain keeps the source Forge supplied, even when the creature dies.
                    val hitSource = event.source?.takeIf { event.lifelink }?.let(combat.hitSources::get)
                    if (hitSource != null) {
                        val gain = AnnotationBuilder.modifiedLife(event.seatId, delta, hitSource)
                        if (damageOwner != null) gainsAfterDamage.add(gain) else damageResiduals.add(gain)
                        return@forEachIndexed
                    }
                    val payment = etbLifePayment(ctx, event, delta)
                    if (payment != null) {
                        val playIndex = payment.playIndex(annotations)
                        if (playIndex >= 0) annotations.addAll(playIndex, payment.rows) else unmatched.addAll(payment.rows)
                        return@forEachIndexed
                    }
                    val affector = lifeAffector(ctx, events, index, event)
                    val annotation =
                        AnnotationBuilder.modifiedLife(event.seatId, delta, InstanceId(affector).takeIf { affector != 0 })
                    if (delta > 0 && damageOwner == affector && index > lastHit) {
                        gainsAfterDamage.add(annotation)
                    } else if (combat.followsDamage(event, index, annotations, affector)) {
                        damageResiduals.add(annotation)
                    } else {
                        lifeCostCue(event, affector, delta)?.let { addPayload(affector, it) }
                        addPayload(affector, annotation)
                    }
                }
                else -> Unit
            }
        }

        orderResolutionPayloads(
            annotations,
            payloadsByAffector,
            unmatched,
            damageOwner,
            combat.resolutionOwnedAnnotations,
            gainsAfterDamage,
        )
        return damageResiduals
    }

    /** A separate loss follows the same seat's combat loss unless a cost or resolution owns it. */
    private fun CombatAnnotationResult.followsDamage(
        event: GameEvent.LifeChanged,
        index: Int,
        annotations: List<AnnotationInfo>,
        affector: Int,
    ): Boolean {
        if (!hasCombatDamage || event.newLife >= event.oldLife || event.paidFor != null) return false
        if (damageLifeEvents.none { (hit, seat) -> hit < index && seat == event.seatId }) return false
        return annotations.none { it.affectorId == affector && AnnotationType.ResolutionStart in it.typeList }
    }

    private fun orderResolutionPayloads(
        annotations: MutableList<AnnotationInfo>,
        payloadsByAffector: MutableMap<Int, MutableList<AnnotationInfo>>,
        unmatched: List<AnnotationInfo>,
        damageOwner: Int?,
        damage: List<AnnotationInfo>,
        gainsAfterDamage: List<AnnotationInfo>,
    ) {
        if (damageOwner == null && payloadsByAffector.isEmpty() && unmatched.isEmpty()) return
        val ordered = mutableListOf<AnnotationInfo>()
        for (annotation in annotations) {
            // Keep rolls before their outcome. A subsequent gain follows the damage and its loss.
            if (annotation.affectorId == damageOwner && AnnotationType.ResolutionComplete in annotation.typeList) {
                ordered.addAll(damage)
                ordered.addAll(gainsAfterDamage)
            }
            ordered.add(annotation)
            if (AnnotationType.ResolutionStart in annotation.typeList) {
                payloadsByAffector.remove(annotation.affectorId)?.let(ordered::addAll)
            }
        }
        for ((affectorId, payload) in payloadsByAffector) {
            // A prompt cut this frame, and its ResolutionStart is added later. The result still leads its outcome.
            val outcome = if (payload.any(::isRandomResult)) ordered.indexOfFirst { it.affectorId == affectorId } else -1
            ordered.addAll(if (outcome < 0) ordered.size else outcome, payload)
        }
        ordered.addAll(unmatched)
        annotations.clear()
        annotations.addAll(ordered)
    }

    /** What phased a card, rolled or flipped: the ability, else the card, by its stack id if it left the stack in this frame. */
    private fun resolvingAffector(
        ctx: AnnotationContext,
        abilityForgeId: Int,
        sourceCardId: ForgeCardId?,
    ): Int {
        if (abilityForgeId != 0) return ctx.frameIds.triggerStackAbilityIid(abilityForgeId).value
        val card = sourceCardId ?: return 0
        return ctx.transferResult
            ?.transfers
            ?.firstOrNull { it.srcZoneId == ZoneIds.STACK && it.forgeCardId == card }
            ?.origId
            ?: ctx.frameIds.cardIid(card).value
    }

    private class EtbLifePayment(
        val rows: List<AnnotationInfo>,
        private val landId: Int,
    ) {
        fun playIndex(annotations: List<AnnotationInfo>): Int =
            annotations.indexOfFirst { annotation ->
                AnnotationType.UserActionTaken in annotation.typeList &&
                    landId in annotation.affectedIdsList &&
                    annotation.detailInt(DetailKeys.ACTION_TYPE) == ActionType.Play_add3.number
            }
    }

    private fun etbLifePayment(
        ctx: AnnotationContext,
        event: GameEvent.LifeChanged,
        delta: Int,
    ): EtbLifePayment? {
        val (affector, transfer) = etbLifePaymentReplacement(ctx, event) ?: return null
        return EtbLifePayment(
            listOf(
                AnnotationBuilder.syntheticEvent(affector, event.seatId),
                AnnotationBuilder.modifiedLife(event.seatId, delta, affector),
            ),
            transfer.newId,
        )
    }

    /**
     * Life paid as a land enters names its offer's replacement row. A land without a catalog row
     * has no such row, so its payment names the land itself.
     */
    private fun etbLifePaymentReplacement(
        ctx: AnnotationContext,
        event: GameEvent.LifeChanged,
    ): Pair<InstanceId, AppliedTransfer>? {
        if (event.newLife >= event.oldLife || event.paidFor != null || event.sourceAbilityForgeId != 0) return null
        val transfer =
            ctx.transferResult?.transfers?.singleOrNull {
                it.category == TransferCategory.PlayLand && it.forgeCardId == event.source
            } ?: return null
        val row =
            ctx.editor.persistentAnnotations.activeAnnotations.values.singleOrNull { annotation ->
                annotation.typeList.any { it.number == 62 } &&
                    transfer.newId in annotation.affectedIdsList &&
                    annotation.detailInt(DetailKeys.REPLACEMENT_SOURCE_ZCID) == transfer.origId
            }
        val affector = row?.affectorId ?: transfer.newId
        return InstanceId(affector) to transfer
    }

    /** Life paid as a cost is cued like any other loss. protocol: SyntheticEvent.precedes-life-loss */
    private fun lifeCostCue(
        event: GameEvent.LifeChanged,
        affector: Int,
        delta: Int,
    ): AnnotationInfo? =
        AnnotationBuilder
            .syntheticEvent(InstanceId(affector), event.seatId)
            .takeIf { event.paidFor != null && affector != 0 && delta < 0 }

    private fun lifeAffector(
        ctx: AnnotationContext,
        events: List<GameEvent>,
        index: Int,
        event: GameEvent.LifeChanged,
    ): Int {
        val payment = event.paidFor?.let { costPaidAffector(ctx, events, index, it) }
        return payment ?: resolvingAffector(ctx, event.sourceAbilityForgeId, event.source)
    }

    /** The resolving spell or ability, or the affector fixed before a split cut, else the source card. */
    private fun shuffleAffector(
        ctx: AnnotationContext,
        events: List<GameEvent>,
        index: Int,
        ev: GameEvent.LibraryShuffled,
        resolvingStackIidsByCard: Map<ForgeCardId, InstanceId>,
    ): InstanceId? =
        ev.affectorInstanceId
            ?: ev.affectorCardId?.let { cardId ->
                val ability = events.abilityShuffling(index)
                resolvingStackIidsByCard[cardId]
                    ?: ability?.let { InstanceId(ctx.stackAbilityIid(it.abilityForgeId, cardId)) }
                    ?: ctx.frameIds.cardIid(cardId)
            }

    /**
     * This activation's own source, sacrificed as its cost, wherever the card went. Excludes
     * other permanents paid as costs. A targeted activation appears a frame before its costs,
     * so its source can come from the journal.
     */
    private fun TransferResult.sacrificedSource(
        abilityId: Int,
        events: List<GameEvent>,
        journal: AnnotationProjectionState.Planner,
    ): AppliedTransfer? {
        val source =
            stackAbilityAppearances.firstOrNull { it.abilityInstanceId == abilityId }?.sourceCardInstanceId
                ?: journal.ability(abilityId)?.sourceIidAtCreate
        val transfer = transfers.firstOrNull { it.affectorId == abilityId && it.origId == source } ?: return null
        return transfer.takeIf {
            events.any { event -> event is GameEvent.CardSacrificed && event.costPayment && event.cardId == it.forgeCardId } &&
                events.any { event ->
                    event is GameEvent.SpellCast && event.isAbility && !event.isTrigger && event.cardId == it.forgeCardId
                }
        }
    }

    /** A tap paid as an activation cost names that activation's ability; any other tap names its cause. */
    private fun tapAffector(
        ctx: AnnotationContext,
        events: List<GameEvent>,
        eventIndex: Int,
        ev: GameEvent.CardTapped,
        resolvingStackIidsByCard: Map<ForgeCardId, InstanceId>,
        castStackIidsByCard: Map<ForgeCardId, InstanceId>,
    ): InstanceId? =
        ev.paidFor?.let { costPaidAffector(ctx, events, eventIndex, it) }?.let(::InstanceId)
            ?: MechanicSourceProjection.tapAffectorId(
                ev,
                resolvingStackIidsByCard,
                castStackIidsByCard,
                ctx.frameIds::triggerStackAbilityIid,
                ctx.frameIds::cardIid,
            )

    /**
     * Life paid as a cost names what it paid for: a mana ability's instance, or the stack object
     * of the spell or ability being cast, which Forge records after its costs are paid. When a
     * later cost part prompts first, the activation is recorded in a later frame under a stack ID
     * Forge has not assigned yet. Without a cast, a resolving ability that asked for the payment
     * is named, else the paying card, an object the client holds.
     * protocol: ModifiedLife.affector
     */
    private fun costPaidAffector(
        ctx: AnnotationContext,
        events: List<GameEvent>,
        afterIndex: Int,
        payer: GameEvent.CostPayer,
    ): Int? {
        if (payer.manaAbility) return ctx.frameIds.manaAbilityIid(payer.cardId).value
        val cast =
            events
                .asSequence()
                .drop(afterIndex + 1)
                .filterIsInstance<GameEvent.SpellCast>()
                .firstOrNull { it.cardId == payer.cardId && !it.isTrigger }
        return cast?.let(ctx::castStackIid)?.value
    }

    /**
     * Emit AbilityInstanceCreated / TriggeringObject / ResolutionStart-Complete /
     * AbilityInstanceDeleted for triggered abilities that surfaced via the event
     * stream but were missed by snapshot-diff (auto-resolved between snapshots).
     *
     * The stack ability instanceId comes from
     * [FrameIdResolver.triggerStackAbilityIid] keyed on the event's
     * `abilityForgeId` so back-to-back triggers from one source card mint
     * distinct iids; falls back to source-card-keyed surrogate when the
     * collector didn't surface the SA id (legacy paths, defensive 0).
     */
    @Suppress("CyclomaticComplexMethod", "LongMethod")
    private fun emitTriggerLifecycleAnnotations(
        ctx: AnnotationContext,
        transferResult: TransferResult,
        snapshotSourceIids: Set<Int>,
        snapshotAppearanceIids: Set<Int>,
        snapshotDisappearanceIids: Set<Int>,
        annotations: MutableList<AnnotationInfo>,
        transferPersistent: MutableList<AnnotationInfo>,
        annotationJournal: AnnotationProjectionState.Planner = AnnotationProjectionState.Planner(AnnotationProjectionState()),
        paradigmSourceStackIidLookup: (ForgeCardId, ForgeCardId?) -> Int? = { forgeCardId, _ ->
            annotationJournal.paradigmSourceStackIidFor(forgeCardId)
        },
    ) {
        val events = ctx.events
        val snap = ctx.snap
        val frameIds = ctx.frameIds
        val enlistedIidsByAttacker =
            events
                .filterIsInstance<GameEvent.CardTapped>()
                .mapNotNull { tap -> tap.affectorCardId?.let { attacker -> attacker to frameIds.cardIid(tap.cardId).value } }
                .toMap()

        // Cast half: AbilityInstanceCreated (when snap-diff missed it) + persistent TriggeringObject.
        for (cast in events.filterIsInstance<GameEvent.SpellCast>().filter { it.isTrigger }) {
            val isParadigmTrigger = cast.isParadigmDelayedTrigger()
            val death = TriggeringObjectProjection.deathInFrame(cast, transferResult.transfers, transferResult.patchedObjects)
            val ownDeath = death?.takeIf { it.ownsTrigger }
            val sourceCardIid =
                if (ownDeath != null) {
                    ownDeath.battlefieldId
                } else if (isParadigmTrigger) {
                    paradigmSourceStackIidLookup(cast.cardId, cast.paradigmSourceCardId)
                        ?: frameIds.cardIid(cast.cardId).value
                } else {
                    cast.sourceInstanceIdAtCast?.value ?: frameIds.cardIid(cast.cardId).value
                }
            val abilityIid = ctx.stackAbilityIid(cast.abilityForgeId, cast.cardId)
            val enlistTriggeringObjectIid =
                if (cast.abilityGrpId == KeywordAbilityIds.ENLIST) enlistedIidsByAttacker[cast.cardId] else null
            val triggeringObjectIid: Int =
                cast.triggeringObjectInstanceId?.value
                    ?: enlistTriggeringObjectIid
                    ?: cast.triggeringObjectCardId?.let { frameIds.cardIid(it).value }
                    ?: sourceCardIid
            val sourceZone =
                if (ownDeath != null) {
                    ZoneIds.BATTLEFIELD
                } else if (isParadigmTrigger) {
                    ZoneIds.STACK
                } else {
                    MechanicSourceProjection.sourceZoneId(cast, ctx.mechanicSourceFacts)
                }
            val triggeringObjectZone =
                MechanicSourceProjection.triggeringObjectZoneId(cast, sourceZone, ctx.mechanicSourceFacts)

            if (abilityIid in snapshotAppearanceIids || sourceCardIid in snapshotSourceIids) continue
            // Target selection may already have published this pending trigger.
            if (annotationJournal.ability(abilityIid) == null) {
                annotationJournal.recordAbility(
                    AbilityWireIdentity(
                        abilityIid = abilityIid,
                        sourceIidAtCreate = sourceCardIid,
                        sourceZoneAtCreate = sourceZone,
                        abilityGrpId =
                            cast.abilityGrpId.takeIf { it != 0 }
                                ?: ctx.abilityGrpIdForSource(cast.cardId),
                    ),
                )
                annotations.add(
                    AnnotationBuilder.abilityInstanceCreated(
                        InstanceId(abilityIid),
                        InstanceId(sourceCardIid),
                        sourceZone,
                    ),
                )
            }
            if (TriggeringObjectProjection.shouldEmit(
                    cast.abilityGrpId,
                    isActivatedAbility = false,
                    cast.voidTrigger,
                    ctx.environment.cardReferences,
                )
            ) {
                transferPersistent.add(
                    AnnotationBuilder.triggeringObject(
                        abilityInstanceId = InstanceId(abilityIid),
                        sourceCardInstanceId = InstanceId(death?.battlefieldId ?: triggeringObjectIid),
                        sourceZone = if (death != null) ZoneIds.BATTLEFIELD else triggeringObjectZone,
                        successor = death?.successor?.let(::InstanceId),
                        wardTargetingIid = ctx.stackEntryIidByAbilityId(cast.wardTargetingAbilityId),
                    ),
                )
            }
        }

        // Activated-ability cast half: AbilityInstanceCreated keyed off the
        // event's activationZoneId (cycling=Hand, unearth=Graveyard, …).
        // No persistent TriggeringObject — that annotation is specific to
        // triggered abilities.
        for (cast in events.filterIsInstance<GameEvent.SpellCast>().filter { it.isAbility && !it.isTrigger }) {
            val sourceCardIid = cast.sourceInstanceIdAtCast?.value ?: frameIds.cardIid(cast.cardId).value
            val abilityIid = ctx.stackAbilityIid(cast.abilityForgeId, cast.cardId)
            val sourceZone =
                MechanicSourceProjection.sourceZoneId(cast, ctx.mechanicSourceFacts)

            if (
                abilityIid in snapshotAppearanceIids ||
                sourceCardIid in snapshotSourceIids ||
                annotationJournal.ability(abilityIid) != null
            ) {
                continue
            }
            annotationJournal.recordAbility(
                AbilityWireIdentity(
                    abilityIid = abilityIid,
                    sourceIidAtCreate = sourceCardIid,
                    sourceZoneAtCreate = sourceZone,
                    abilityGrpId =
                        cast.abilityGrpId.takeIf { it != 0 }
                            ?: ctx.abilityGrpIdForSource(cast.cardId),
                ),
            )
            annotations.add(
                AnnotationBuilder.abilityInstanceCreated(
                    InstanceId(abilityIid),
                    InstanceId(sourceCardIid),
                    sourceZone,
                ),
            )
            if (cast.isActivatedDiscover) {
                transferPersistent.add(
                    AnnotationBuilder.linkInfoActivatedAbility(
                        abilityInstanceId = InstanceId(abilityIid),
                        sourceCardInstanceId = InstanceId(sourceCardIid),
                    ),
                )
            }
        }

        // Resolve half: ResolutionStart/Complete (always — snap-diff doesn't emit
        // these for stack-only abilities) + AbilityInstanceDeleted (when snap-diff
        // missed it). Same shape applies for triggered and activated abilities.
        for (resolved in events.filterIsInstance<GameEvent.SpellResolved>().filter { it.isTrigger || it.isAbility }) {
            val sourceCardIid =
                if (resolved.isParadigmDelayedTrigger()) {
                    paradigmSourceStackIidLookup(resolved.cardId, resolved.paradigmSourceCardId)
                        ?: frameIds.cardIid(resolved.cardId).value
                } else {
                    frameIds.cardIid(resolved.cardId).value
                }
            val abilityIid = ctx.stackAbilityIid(resolved.abilityForgeId, resolved.cardId)
            val lineage =
                if (abilityIid in snapshotDisappearanceIids) {
                    annotationJournal.ability(abilityIid)
                } else {
                    annotationJournal.consumeAbility(abilityIid)
                }
            val aidSourceIid = lineage?.sourceIidAtCreate ?: sourceCardIid
            val abilityGrpId =
                lineage?.abilityGrpId?.takeIf { it != 0 }
                    ?: resolved.abilityGrpId.takeIf { it != 0 }
                    ?: ctx.abilityGrpIdForSource(resolved.cardId)

            annotations.add(AnnotationBuilder.resolutionStart(InstanceId(abilityIid), GrpId(abilityGrpId)))
            annotations.add(AnnotationBuilder.resolutionComplete(InstanceId(abilityIid), GrpId(abilityGrpId)))
            if (abilityIid !in snapshotDisappearanceIids) {
                annotations.add(
                    AnnotationBuilder.abilityInstanceDeleted(
                        InstanceId(abilityIid),
                        InstanceId(aidSourceIid),
                    ),
                )
            }
        }
    }

    private fun buildChoiceResultAnnotations(
        promptFacts: PromptProjectionFacts,
        frameIds: FrameIdResolver,
    ): List<AnnotationInfo> =
        promptFacts.choiceResults.map { fact ->
            val result = fact.result
            AnnotationBuilder.choiceResult(
                sourceInstanceId = frameIds.cardIid(result.sourceForgeCardId),
                chooserSeatId = result.chooserSeatId,
                choiceValue = result.choiceValue,
                choiceDomain = result.choiceDomain,
                sentiment = result.sentiment,
                numberDomain = result.numberDomain,
                options = result.options,
            )
        }

    // Local EffectTracker.DiffResult patch consumed only by the persistent-store
    // batch below. Synthesizes destroyed entries for earthbend layers so the
    // store emits LayeredEffectDestroyed for them. Unlike the transfer-model
    // patchers in StateMapper this does not touch the transfer result or GSM
    // zones, so it lives with the spine that consumes it.
    private fun EffectTracker.DiffResult.withDestroyedEarthbendLayers(layerIds: List<Int>): EffectTracker.DiffResult {
        if (layerIds.isEmpty()) return this
        val destroyed =
            layerIds.map { layerId ->
                EffectTracker.TrackedEffect(
                    syntheticId = layerId,
                    fingerprint = EffectTracker.EffectFingerprint(cardInstanceId = 0, timestamp = layerId.toLong(), staticId = 0L),
                    powerDelta = 0,
                    toughnessDelta = 0,
                )
            }
        return copy(destroyed = this.destroyed + destroyed)
    }

    private fun naturalUntapEventIndices(
        events: List<GameEvent>,
        frameEntryStep: Step?,
    ): Set<Int> {
        var untapStep = frameEntryStep == Step.Untap
        return buildSet {
            for ((index, event) in events.withIndex()) {
                if (event is GameEvent.PhaseChanged) {
                    untapStep = event.step == Step.Untap.number
                } else if (event is GameEvent.CardTapped && untapStep && !event.tapped) {
                    val hasExplicitAffector =
                        event.affectorCardId != null || event.affectorAbilityForgeId != 0 || event.affectorSpellCardId != null
                    if (!hasExplicitAffector) add(index)
                }
            }
        }
    }

    /**
     * The frame's last resolution; an ability gives its grpId, a spell none, and an ability of unknown grpId no
     * resolution. Entered permanents are listed under every id their transfers carry: effect rows are keyed
     * by the id the snapshot held before the move.
     */
    internal fun frameResolution(
        events: List<GameEvent>,
        transferResult: TransferResult,
    ): MechanicAnnotations.FrameResolution? {
        val resolved = events.filterIsInstance<GameEvent.SpellResolved>().lastOrNull() ?: return null
        val entered = mutableSetOf<Int>()
        for (moves in transferResult.transfers.groupBy { it.forgeCardId ?: ForgeCardId(-it.newId) }.values) {
            if (moves.any { it.destZoneId == ZoneIds.BATTLEFIELD }) moves.flatMapTo(entered) { listOf(it.origId, it.newId) }
        }
        return when {
            !resolved.isTrigger && !resolved.isAbility -> MechanicAnnotations.FrameResolution(null, entered)
            resolved.abilityGrpId != 0 -> MechanicAnnotations.FrameResolution(GrpId(resolved.abilityGrpId), entered)
            else -> null
        }
    }

    /** RemoveAbility lifecycle. Unlocking a Room door only retires its combined row. */
    private fun abilityRemovalAnnotations(
        removalDiff: EffectTracker.RemovalDiffResult,
        events: List<GameEvent>,
        frameIds: FrameIdResolver,
        resolution: MechanicAnnotations.FrameResolution?,
        previousRows: Collection<AnnotationInfo>,
    ): Pair<List<AnnotationInfo>, List<AnnotationInfo>> {
        val lastResolved = events.filterIsInstance<GameEvent.SpellResolved>().lastOrNull()
        val transient = mutableListOf<AnnotationInfo>()
        val persistent =
            removalDiff.created.map { removal ->
                val effectId = EffectId(removal.syntheticId)
                val (affector, ability) =
                    removal.sourceForgeCardId?.let { frameIds.cardIid(it) to null }
                        ?: (lastResolved?.let { frameIds.cardIid(it.cardId) } to resolution?.abilityGrpId)
                transient.add(AnnotationBuilder.layeredEffectCreated(effectId, affector))
                AnnotationBuilder.removeAbility(
                    instanceId = InstanceId(removal.cardInstanceId),
                    effectId = effectId,
                    removedAbilityGrpIds = removal.removedAbilityGrpIds,
                    lockedDoor = removal.fingerprint.door != null,
                    affectorId = affector,
                    sourceAbilityGrpId = ability,
                )
            }
        val retired = removalDiff.destroyed.filter { it.fingerprint.door == null }
        val oldSources =
            if (retired.any { it.sourceForgeCardId != null }) {
                previousRows.filter { AnnotationType.RemoveAbility in it.typeList }.associateBy { it.detailInt(DetailKeys.EFFECT_ID) }
            } else {
                emptyMap()
            }
        for (removal in retired) {
            // The former battlefield source can already have a new zone instance.
            val source =
                removal.sourceForgeCardId?.let {
                    oldSources[removal.syntheticId]?.affectorId?.takeIf { it != 0 }?.let(::InstanceId)
                }
            transient.add(AnnotationBuilder.layeredEffectDestroyed(EffectId(removal.syntheticId), source))
        }
        return transient to persistent
    }

    private fun boostSourceResolver(
        ctx: AnnotationContext,
        resolution: MechanicAnnotations.FrameResolution?,
    ): (EffectTracker.TrackedEffect, GrpId?) -> InstanceId? {
        val resolutions = ctx.events.filterIsInstance<GameEvent.SpellResolved>()
        val resolvedSpell = resolutions.lastOrNull()?.takeUnless { it.hasFizzled || it.isTrigger || it.isAbility }
        return resolve@{ effect, sourceAbilityGrpId ->
            effect.sourceForgeCardId?.let { return@resolve ctx.frameIds.cardIid(it) }
            if (sourceAbilityGrpId?.value == KeywordAbilityIds.ENLIST) {
                val enlisted =
                    resolutions.lastOrNull { resolved ->
                        resolved.isTrigger &&
                            resolved.abilityGrpId == KeywordAbilityIds.ENLIST &&
                            ctx.frameIds.cardIid(resolved.cardId).value == effect.cardInstanceId
                    }
                return@resolve enlisted?.let { InstanceId(ctx.stackAbilityIid(it.abilityForgeId, it.cardId)) }
            }
            resolvedSpell
                ?.takeIf { resolution?.created(effect.cardInstanceId, effect.fingerprint.staticId) == true }
                ?.let { ctx.frameIds.cardIid(it.cardId) }
        }
    }

    private fun counterTarget(
        event: GameEvent.CountersChanged,
        transfers: List<AppliedTransfer>,
        frameIds: FrameIdResolver,
    ): InstanceId {
        val precedingMoves = event.precedingZoneMoves
        if (precedingMoves != null && event.zoneId != null) {
            val next =
                transfers.firstOrNull { transfer ->
                    transfer.forgeCardId == event.cardId && transfer.moveOrder?.let { it >= precedingMoves } == true
                }
            if (next != null) {
                if (next.srcZoneId == event.zoneId) return InstanceId(next.origId)
                // Forge applies enter-with counters in the destination before firing its zone-change event.
                if (next.destZoneId == event.zoneId) return InstanceId(next.newId)
            }
        }
        return frameIds.cardIid(event.cardId)
    }

    /** Stages 4-5: mechanic + effect annotations and persistent computation. */
    @Suppress("LongParameterList", "LongMethod")
    internal fun computeRemainingAnnotations(
        ctx: AnnotationContext,
        annotations: MutableList<AnnotationInfo>,
        transferPersistent: List<AnnotationInfo>,
        initEffectDiff: EffectTracker.DiffResult,
        effectDiff: EffectTracker.DiffResult,
        persistSnapshot: Map<Int, AnnotationInfo>,
        startPersistentId: Int,
        frameContext: FrameContext,
        keywordDiff: EffectTracker.KeywordDiffResult = EffectTracker.KeywordDiffResult(emptyList(), emptyList()),
        grantedAbilityDiff: EffectTracker.GrantedAbilityDiffResult =
            EffectTracker.GrantedAbilityDiffResult(emptyList(), emptyList()),
        removalDiff: EffectTracker.RemovalDiffResult = EffectTracker.RemovalDiffResult(emptyList(), emptyList()),
        combatResult: CombatAnnotationResult = CombatAnnotationResult(emptyList()),
        persistentFeeds: PersistentFeedSet = PersistentFeedSet(),
        returningExiles: List<PersistentFeedFacts.ReturningExile>,
        convokePaymentsBySource: Map<ForgeCardId, List<TransferAnnotations.ConvokePaymentRecord>> = emptyMap(),
        transferResult: TransferResult,
        sacrificePaymentUnitsByCastEvent: Map<Int, Set<Int>>,
        annotationJournal: AnnotationProjectionState.Planner,
    ): RemainingAnnotationsResult {
        val events = ctx.events
        val snap = ctx.snap
        val frameIds = ctx.frameIds
        val resolution = frameResolution(events, transferResult)
        // A payment bracket claims only the tap of the source that paid a tap cost.
        val castSpellManaTapForgeIds =
            events
                .filterIsInstance<GameEvent.SpellCast>()
                .filterNot { it.isTrigger }
                .flatMap { it.manaPayments.filter { mp -> !mp.fromPool && mp.tapsSource }.map { mp -> mp.sourceCardId } }
                .toSet()
        val convokePaymentForgeIds = convokePaymentsBySource.values.flatten().mapTo(mutableSetOf()) { it.paymentForgeCardId }
        val sacrificedManaForgeIds =
            events
                .filterIsInstance<GameEvent.ManaAbilityActivated>()
                .filter { ma -> events.any { it is GameEvent.CardSacrificed && it.cardId == ma.cardId } }
                .map { it.cardId }
                .toSet()
        val companionManaTapForgeIds =
            events
                .filterIsInstance<GameEvent.CompanionToHand>()
                .flatMap { it.manaPayments.filter { mp -> !mp.fromPool && mp.tapsSource }.map { mp -> mp.sourceCardId } }
                .toSet()
        // A floated activation's tap is part of its own bracket.
        val floatedManaForgeIds = events.filterIsInstance<GameEvent.ManaAbilityActivated>().filter { it.floated }.map { it.cardId }
        val bracketTapForgeCardIds =
            castSpellManaTapForgeIds + sacrificedManaForgeIds + convokePaymentForgeIds + companionManaTapForgeIds + floatedManaForgeIds
        val castStackIidsByCard = ctx.castStackIidsByCard
        val resolvingStackIidsByCard =
            transferResult.transfers
                .asSequence()
                .filter { it.category == TransferCategory.Resolve }
                .mapNotNull { transfer ->
                    val forgeCardId = transfer.forgeCardId ?: return@mapNotNull null
                    val resolvingId = if (transfer.origId != transfer.newId) transfer.origId else transfer.newId
                    forgeCardId to InstanceId(resolvingId)
                }.toMap()
        val castSpellTransferCardIds = castStackIidsByCard.keys
        val naturalUntaps = naturalUntapEventIndices(events, ctx.frameEntryStep)
        val earthbend = EarthbendEmitter.emit(ctx.effects.earthbend, ctx.effectFacts, snap)
        val sourcedEffects = SourcedContinuousEffects.diff(ctx, resolvingStackIidsByCard, persistSnapshot.values)
        val boostCreatedIids = effectDiff.created.flatMap { it.affectedCardInstanceIds }.toSet()
        val counterTargetResolver = { event: GameEvent.CountersChanged -> counterTarget(event, transferResult.transfers, frameIds) }
        val ptRowCardIids =
            boostCreatedIids +
                sourcedEffects.statTargets +
                effectDiff.destroyed.flatMap { it.affectedCardInstanceIds } +
                earthbend.powerToughnessMods.flatMap { it.affectedIdsList } +
                events
                    .filterIsInstance<GameEvent.CountersChanged>()
                    .filter { CounterTypes.counterTypeId(it.counterType) in PT_COUNTER_TYPES }
                    .map { counterTargetResolver(it).value }
        val exiledCards =
            snap.zones[ZoneIds.EXILE]
                ?.contents
                .orEmpty()
                .toSet()
        val mechanicResult =
            MechanicAnnotations.mechanicAnnotations(
                events,
                bracketTapForgeCardIds,
                preEmittedTapEventIndices = naturalUntaps,
                idResolver = { fid -> frameIds.cardIid(fid) },
                effectIdAllocator = { leyline.bridge.types.EffectId(ctx.effects.effects.nextEffectId()) },
                legacyControlLayers = annotationJournal.legacyControlLayers(),
                manaAbilityGrpIdResolver = { fid -> MechanicSourceProjection.manaAbilityGrpId(snap, fid) },
                counterIdsResolver = { eventIndex, event ->
                    val affector = if (event.newCount > event.oldCount) ctx.counterAffectorFor(eventIndex, event) else null
                    counterTargetResolver(event) to affector
                },
                damageCounterLossEvents = combatResult.damageCounterLossEvents,
                playerCounterAffectorResolver = { eventIndex, ev -> ctx.playerCounterAffectorFor(eventIndex, ev) },
                tapSubjectResolver = { ev, affector ->
                    transferResult
                        .sacrificedSource(affector.value, events, annotationJournal)
                        ?.takeIf { ev.tapped && it.forgeCardId == ev.cardId }
                        ?.let { InstanceId(it.origId) }
                },
                tapAffectorResolver = { eventIndex, ev ->
                    tapAffector(ctx, events, eventIndex, ev, resolvingStackIidsByCard, castStackIidsByCard)
                },
                shuffleAffectorResolver = { index, ev -> shuffleAffector(ctx, events, index, ev, resolvingStackIidsByCard) },
                tokenAffectorResolver = { ev ->
                    tokenCreatedAffectorId(
                        ev,
                        resolvingStackIidsByCard,
                        stackAbilityIid = { abilityForgeId, sourceCardId ->
                            InstanceId(ctx.stackAbilityIid(abilityForgeId, sourceCardId))
                        },
                        cardIid = { sourceCardId -> frameIds.cardIid(sourceCardId) },
                        facts = ctx.mechanicSourceFacts,
                    )
                },
                stackInstanceResolver = ctx::stackInstanceForCast,
                sacrificePaymentUnitsByCastEvent = sacrificePaymentUnitsByCastEvent,
                manaCostSacrifices = ctx.manaCostSacrifices,
                castSpellTransferCardIds = castSpellTransferCardIds,
                convokePaymentsBySource = convokePaymentsBySource,
                delayedTriggerHolderResolver = { affected ->
                    snap.pendingTriggers
                        .firstOrNull { it.displaysAffectedCards && affected in it.affectedCardIds }
                        ?.let { pending -> frameIds.cardIid(pending.holderForgeId) }
                },
                hasExileReturn = { source, affected ->
                    returningExiles.any { it.hostId == source && it.exiledId == affected }
                },
                isExiled = exiledCards::contains,
                ptRowCardIids = ptRowCardIids,
                ptModCardIids = boostCreatedIids + sourcedEffects.statTargets,
                sourcedControlCards = sourcedEffects.controlledCards,
                releasedSourcedControlCards = sourcedEffects.releasedControlCards,
                legacyControl = LegacyControlContinuity.observe(ctx, annotationJournal),
            )
        annotations.addAll(earthbend.destroyed)
        annotations.addAll(earthbend.created)
        // Identity-changing mechanic entries belong inside the resolution bracket.
        // The client needs token and shuffle remaps before ResolutionComplete and
        // before any DamageDealt entry that can reference the new identities. A Shuffle
        // that retires a card's arrival in this frame follows that arrival instead
        // (ShuffleFollowsArrivalRule), which can put it after ResolutionComplete.
        val (identityMechanicAnns, otherMechanic) =
            mechanicResult.transient.partition { ann ->
                AnnotationType.TokenCreated in ann.typeList || AnnotationType.Shuffle in ann.typeList
            }
        if (identityMechanicAnns.isNotEmpty()) {
            val firstCompletionOrDamageIdx =
                annotations
                    .indexOfFirst { ann ->
                        AnnotationType.ResolutionComplete in ann.typeList ||
                            AnnotationType.DamageDealt_af5a in ann.typeList
                    }.takeIf { it >= 0 } ?: annotations.size
            annotations.addAll(firstCompletionOrDamageIdx, identityMechanicAnns)
        }
        annotations.addAll(otherMechanic)
        annotations.addAll(sourcedEffects.transient)
        annotations.addAll(libraryArrangementCompletions(events, annotationJournal))
        annotations.addAll(earthbend.powerToughnessMods)
        annotations.addAll(buildChoiceResultAnnotations(ctx.promptFacts, frameIds))

        if (initEffectDiff.created.isNotEmpty()) {
            val (initTransient, _) = MechanicAnnotations.effectAnnotations(initEffectDiff)
            annotations.addAll(initTransient)
        }

        val keywordAffectorFallbackForgeCardId =
            events
                .filterIsInstance<GameEvent.SpellResolved>()
                .lastOrNull()
                ?.cardId
        val suspectedIids =
            snap.boundCards.values
                .asSequence()
                .filter { it.snapshot.isOnBattlefield && it.designations.isSuspected }
                .map { frameIds.cardIid(it.forgeCardId).value }
                .toSet()
        val (effectTransient, effectPersistent) =
            MechanicAnnotations.effectAnnotations(
                diff = effectDiff,
                keywordDiff = keywordDiff,
                grantedAbilityDiff = grantedAbilityDiff,
                grantedAbilitySourceInstanceId = frameIds::cardIid,
                keywordAffectorFallbackForgeCardId = keywordAffectorFallbackForgeCardId,
                keywordAffectorInstanceId = frameIds::cardIid,
                boostAffectorResolver = boostSourceResolver(ctx, resolution),
                uniqueAbilityIdAllocator = { ctx.effects.effects.nextEffectId() },
                resolution = resolution,
                keywordExtraAbilityGrpIds = { instanceId, keyword ->
                    if (keyword == "Menace" && instanceId.value in suspectedIids) {
                        listOf(AnnotationConstants.SUSPECTED_CANT_BLOCK_GRP_ID)
                    } else {
                        emptyList()
                    }
                },
            )
        annotations.addAll(effectTransient)
        val (removalTransient, removalPersistent) =
            abilityRemovalAnnotations(removalDiff, events, frameIds, resolution, persistSnapshot.values)
        annotations.addAll(removalTransient)
        val handLimits = HandLimitEffects.diff(ctx, persistSnapshot.values)
        annotations.addAll(handLimits.transient)
        val permanentCopies = PermanentCopyEffects.diff(ctx)
        annotations.addAll(permanentCopies.transient)

        // TargetSpec pAnn for each targeted spell/ability on the stack
        val pendingTargetSpecs = ctx.promptFacts.targetSpecs
        val revealState = RevealStateContributor.contribute(ctx)
        annotations.addAll(revealState.transient)
        val targetSpec = TargetSpecContributor.contribute(ctx)
        val predictedDamage = PredictedDirectDamageContributor.contribute(ctx)
        val manaDetails = ManaDetailsContributor.contribute(ctx)
        val mutateMerge = MutateMergeContributor.contribute(ctx)
        val abilityExhaustedPersistent = buildAbilityExhaustedAnnotations(ctx.abilityExhaustionFacts, frameIds)
        annotations.addAll(mutateMerge.transient)

        // Vehicle/Attach (Crew + Saddle + Reconfigure) — invoked here so its
        // crew/reconfigure effect-id allocations follow mutate-merge's on the
        // shared frame allocator, preserving emitted effect ids.
        val vehicleAttach = VehicleAttachContributor.contribute(ctx)
        annotations.addAll(vehicleAttach.transient)

        val enrichedMechanicResult =
            mechanicResult.copy(
                perKindPersistent =
                    buildMap<PersistentAnnotationKind, List<AnnotationInfo>> {
                        putAll(persistentFeeds.perKind)
                        put(
                            QualificationKind,
                            persistentFeeds[QualificationKind] +
                                mechanicResult.perKindPersistent[QualificationKind].orEmpty(),
                        )
                        put(CrewedThisTurnKind, vehicleAttach.persistent[CrewedThisTurnKind].orEmpty())
                        put(SaddledThisTurnKind, vehicleAttach.persistent[SaddledThisTurnKind].orEmpty())
                        put(ModifiedTypeForCrewKind, vehicleAttach.persistent[ModifiedTypeForCrewKind].orEmpty())
                        put(CardRevealedKind, revealState.persistent[CardRevealedKind].orEmpty())
                        put(
                            InstanceRevealedToOpponentKind,
                            revealState.persistent[InstanceRevealedToOpponentKind].orEmpty(),
                        )
                        put(
                            TargetSpecKind,
                            targetSpec.persistent[TargetSpecKind].orEmpty().map {
                                TargetSpecKind.animationTargetSpec(it, sourcedEffects.targetSpecOwners) ?: it
                            },
                        )
                        put(PredictedDirectDamageKind, predictedDamage.persistent[PredictedDirectDamageKind].orEmpty())
                        put(MutateLayeredEffectKind, mutateMerge.persistent[MutateLayeredEffectKind].orEmpty())
                        put(ManaCreatureDesignationKind, earthbend.designations)
                        put(ManaDetailsKind, manaDetails.persistent[ManaDetailsKind].orEmpty())
                        put(AbilityExhaustedKind, abilityExhaustedPersistent)
                    },
            )
        val storeEffectDiff = effectDiff.withDestroyedEarthbendLayers(earthbend.destroyedLayerIds)
        // Keyword rows each own one recipient effect lifetime.
        val batch =
            PersistentAnnotationStore.computeBatch(
                currentActive = persistSnapshot,
                startPersistentId = startPersistentId,
                frame =
                    frameContext.copy(
                        retiredDynamicAbilities = keywordDiff.destroyed.mapNotNullTo(mutableSetOf()) { it.fingerprint.dynamicId },
                    ),
                effectPersistent =
                    effectPersistent + removalPersistent + handLimits.persistent + permanentCopies.persistent +
                        earthbend.effectPersistent + sourcedEffects.persistent,
                effectDiff = storeEffectDiff,
                destroyedEffectIds =
                    keywordDiff.destroyed.map { it.syntheticId } +
                        grantedAbilityDiff.destroyed.map { it.syntheticId } +
                        removalDiff.destroyed.map { it.syntheticId } + handLimits.destroyed + permanentCopies.destroyed +
                        sourcedEffects.destroyed,
                sourcedEffectIds = sourcedEffects.activeEffectIds,
                targetSpecOwners = sourcedEffects.targetSpecOwners,
                transferPersistent = transferPersistent,
                mechanicResult = enrichedMechanicResult,
                combatResult = combatResult,
                legacyControlLayers = annotationJournal.legacyControlLayers(),
                resolveInstanceId = ctx.editor.identities::getOrAlloc,
                resolveForgeCardId = ctx.editor.identities::getForgeCardId,
                previousImprintDisplayIds = ctx.editor.persistentAnnotations.imprintDisplayIds,
                startCounterIdentity = ctx.editor.persistentAnnotations.nextCounterIdentity,
            )

        // Emit LayeredEffectDestroyed for reverted steals
        for (effectId in batch.revertedEffectIds) {
            annotations.add(AnnotationBuilder.layeredEffectDestroyed(EffectId(effectId)))
        }

        annotationJournal.replaceLegacyControlLayers(batch.legacyControlLayers)

        return RemainingAnnotationsResult(
            transient = annotations.toList(),
            persistent = batch.allAnnotations,
            batch = batch,
            consumedTargetSpecs = pendingTargetSpecs,
        )
    }

    private fun libraryArrangementCompletions(
        events: List<GameEvent>,
        journal: leyline.game.state.AnnotationProjectionState.Planner,
    ): List<AnnotationInfo> =
        events.mapNotNull { event ->
            // The grouping runtime records at least one card for a completed chooser arrangement.
            val (seat, kind) =
                when {
                    event is GameEvent.Scry && (event.topIds.isNotEmpty() || event.bottomIds.isNotEmpty()) ->
                        event.seatId to LibraryArrangementKind.Scry
                    event is GameEvent.Surveil && (event.libraryIds.isNotEmpty() || event.graveyardIds.isNotEmpty()) ->
                        event.seatId to LibraryArrangementKind.Surveil
                    else -> return@mapNotNull null
                }
            val source = journal.finishLibraryArrangement(seat, kind) ?: return@mapNotNull null
            AnnotationBuilder.libraryArrangement(kind, source, seat, finished = true)
        }

    internal fun tokenCreatedAffectorId(
        event: GameEvent.TokenCreated,
        resolvingStackIidsByCard: Map<ForgeCardId, InstanceId>,
        stackAbilityIid: (Int, ForgeCardId) -> InstanceId,
        cardIid: (ForgeCardId) -> InstanceId,
        facts: MechanicSourceFacts = MechanicSourceFacts(),
    ): InstanceId? =
        MechanicSourceProjection.tokenCreatedAffectorId(
            event,
            facts,
            resolvingStackIidsByCard,
            stackAbilityIid,
            cardIid,
        )
}

/** Counter kinds whose persistent Counter row carries the ModifiedPower/ModifiedToughness co-types. */
private val PT_COUNTER_TYPES = setOf(CounterType.P1P1.number, CounterType.M1M1.number)
