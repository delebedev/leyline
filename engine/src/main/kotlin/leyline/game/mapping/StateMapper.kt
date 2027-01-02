package leyline.game.mapping

import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.InstanceId
import leyline.bridge.types.RevealZone
import leyline.bridge.types.SeatId
import leyline.bridge.types.StackAbilityKey
import leyline.game.annotations.AnnotationContext
import leyline.game.annotations.AnnotationPipeline
import leyline.game.annotations.CombatAnnotationResult
import leyline.game.annotations.ConvokeContributor
import leyline.game.annotations.RedrawnArrival
import leyline.game.annotations.TransferAnnotations
import leyline.game.annotations.TransferCategory
import leyline.game.annotations.TransferResult
import leyline.game.annotations.ZoneMoveLedger
import leyline.game.annotations.ZoneTransferAdapter
import leyline.game.bundle.GsmFrame
import leyline.game.codes.DetailKeys
import leyline.game.data.KeywordAbilityIds
import leyline.game.event.FrameEventLog
import leyline.game.event.GameEvent
import leyline.game.event.Zone
import leyline.game.event.ZoneMove
import leyline.game.snapshot.ActivatedAbilityOccurrence
import leyline.game.snapshot.CardSnapshot
import leyline.game.snapshot.CombatRole
import leyline.game.snapshot.EarthbendProjection
import leyline.game.snapshot.GsmSnapshot
import leyline.game.state.AbilityExhaustionFacts
import leyline.game.state.AbilityRemoval
import leyline.game.state.AnnotationProjectionState
import leyline.game.state.DelayedTriggerAffecteesKind
import leyline.game.state.EarthbendTracker
import leyline.game.state.EffectProjectionFacts
import leyline.game.state.EffectTracker
import leyline.game.state.FrameContext
import leyline.game.state.HolderBatch
import leyline.game.state.HolderRecord
import leyline.game.state.InstanceIdRegistry
import leyline.game.state.MechanicSourceFacts
import leyline.game.state.OpponentKnowledgeTracker
import leyline.game.state.PersistentAnnotationState
import leyline.game.state.PersistentAnnotationStore
import leyline.game.state.PersistentFeedFacts
import leyline.game.state.ProjectionOutput
import leyline.game.state.ProjectionState
import leyline.game.state.PromptFactConsumption
import leyline.game.state.PromptProjectionFacts
import leyline.game.state.RevealStarted
import leyline.game.state.SyntheticEffectProjection
import leyline.game.state.TargetSpecFact
import leyline.game.state.TimedQualificationSources
import org.slf4j.LoggerFactory
import wotc.mtgo.gre.external.messaging.Messages.*

/**
 * Orchestrates the GsmSnapshot → proto state-mapping pipeline.
 *
 * Builds a Full or Diff [GameStateMessage] draft from immutable frame values.
 * [StateProjectionCompiler] owns the public finalized transition boundary.
 *
 * Lifecycle GSM factories (deal-hand, mulligan, transitions) live in [leyline.game.bundle.GsmBuilder].
 * Interactive request builders (targeting, combat) live in [leyline.game.bundle.RequestBuilder].
 * Value-to-proto projection helpers live in the `mapping/` package.
 *
 * ## Tentative compute boundary
 *
 * The compiler supplies one private [ProjectionState.Editor]. This mapper adds
 * base frame state and annotations without freezing or exposing the editor.
 *
 * [StateFrameInput] carries snapshot, event, [PromptProjectionFacts],
 * [EffectProjectionFacts], [MechanicSourceFacts], [AbilityExhaustionFacts], and
 * [PersistentFeedFacts] values for scoped projection inputs.
 *
 * [StateMapperValueBoundaryTest] exercises the direct no-bridge contract across
 * two frames. [PureDiffReplayTest] covers broader shell-materialized replay.
 * Both assert byte-equal messages and equal next state for the same input.
 *
 * All history-dependent operations use one private [ProjectionState.Editor].
 * Stable card metadata and protocol configuration come from the match-scoped
 * [StateProjectionEnvironment]. No shared projection value changes until the
 * shell validates and installs the returned transition.
 */
@Suppress("LargeClass") // pipeline orchestrator; stages already delegated to mapper/* and helper objects
object StateMapper {
    private val log = LoggerFactory.getLogger(StateMapper::class.java)
    private val disturbBackPlayerZoneIds = ZoneIds.hands + ZoneIds.graveyards

    internal data class Draft(
        val gsm: GameStateMessage,
        /** Engine snapshot used as the next viewer diff baseline. */
        val projectionSnapshot: GsmSnapshot,
        /** Compute-only metadata needed to assemble the wire result. */
        val output: ProjectionOutput,
        val firstAnnotationId: Int,
        val idResolver: FrameIdResolver,
        /** Existing objects that must be re-emitted for state projected outside [CardSnapshot]. */
        val objectRefreshInstanceIds: Set<Int>,
    )

    private data class ShuffleIdentityPlan(
        val eventIndex: Int,
        val cardIds: List<ForgeCardId>,
        val reallocations: Map<ForgeCardId, InstanceIdRegistry.IdReallocation>,
    )

    /** What the steps of one snapshot build read. Ending a reveal adds its cleanup to [eventsMutable]. */
    private class FrameInputs(
        val snap: GsmSnapshot,
        val prev: GsmSnapshot?,
        val events: FrameEventLog,
        val eventsMutable: MutableList<GameEvent>,
        val promptFacts: PromptProjectionFacts,
        val persistentFeedFacts: PersistentFeedFacts,
        val effectFacts: EffectProjectionFacts,
        val mechanicSourceFacts: MechanicSourceFacts,
        val abilityExhaustionFacts: AbilityExhaustionFacts,
        val environment: StateProjectionEnvironment,
        val editor: ProjectionState.Editor,
    )

    private class EffectDiffs(
        val initEffectDiff: EffectTracker.DiffResult,
        val effectDiff: EffectTracker.DiffResult,
        val keywordSnapshot: Map<Int, List<EffectTracker.KeywordEntry>>,
        val keywordDiff: EffectTracker.KeywordDiffResult,
        val grantedAbilityDiff: EffectTracker.GrantedAbilityDiffResult,
        val removalDiff: EffectTracker.RemovalDiffResult,
        val activeGrantedAbilities: Map<Int, List<EffectTracker.TrackedGrantedAbility>>,
    )

    private class RevealPlan(
        val activeReveal: RevealStarted?,
        val staleReveals: List<PromptProjectionFacts.RevealFact>,
        val revealChooser: Int?,
        val revealedHandSeat: Int?,
        val partiallyRevealedCards: Set<ForgeCardId>,
        val lookedAtLibraryCards: Set<ForgeCardId>,
    )

    private class TransferPlan(
        val transferResult: TransferResult,
        val frameIds: FrameIdResolver,
        val opponentKnowledge: List<InstanceId>,
        val resolvedStackAbilityIids: Set<Int>,
    )

    private class AnnotatedTransfers(
        val transferAnnotations: AnnotationPipeline.AnnotationPipelineResult,
        val convokePaymentsBySource: Map<ForgeCardId, List<TransferAnnotations.ConvokePaymentRecord>>,
        val convokePlan: ConvokeContributor.Plan,
    )

    private class PersistentFeedPlan(
        val transferResult: TransferResult,
        val persistentFeeds: PersistentFeedSet,
        val timedQualificationSources: TimedQualificationSources,
        val holderBatch: HolderBatch,
        val postDiffActiveIids: Set<Int>,
        val delayedTriggerAffectorReplacements: Map<Int, Int>,
        val stackIids: Set<Int>,
        val resolvingStackIids: Set<Int>,
    )

    /** What the steps of one viewer diff read: the published snapshot and the full state built for this frame. */
    private class DiffInputs(
        val prev: GsmSnapshot,
        val fullResult: Draft,
        val editor: ProjectionState.Editor,
        val viewingSeatId: Int,
        val activeReveal: PromptProjectionFacts.RevealFact?,
        /**
         * Cards that kept their Forge id but received a new instance id since the prior projection,
         * such as a permanent that left and returned within one update. Snapshots are keyed by Forge
         * id, so these cards and their zones can be field-equal while the client still holds the old id.
         */
        val reidentifiedFids: Set<ForgeCardId>,
    ) {
        val current: GameStateMessage = fullResult.gsm
        val projectedCur: GsmSnapshot = fullResult.projectionSnapshot
        val hasActiveReveal: Boolean = activeReveal != null
        val opponentHandZones = if (viewingSeatId > 0) ZoneIds.hands - ZoneIds.handOf(viewingSeatId) else emptySet()
        val opponentSideboardZones = if (viewingSeatId > 0) ZoneIds.sideboards - ZoneIds.sideboardOf(viewingSeatId) else emptySet()
    }

    /**
     * A card drawn after the shuffle takes part in it too: its library ID is renamed first, so the draw
     * starts from the shuffle's new ID. A card that also entered the library in this frame is added to
     * [redrawnArrivals] under the ID its arrival used.
     * protocol: Shuffle.library-lists-remaining, Shuffle.redraw
     */
    private fun planShuffleIdentities(
        events: List<GameEvent>,
        moves: List<ZoneMove>,
        snap: GsmSnapshot,
        prev: GsmSnapshot?,
        editor: ProjectionState.Editor,
        redrawnArrivals: MutableMap<ForgeCardId, RedrawnArrival>,
    ): List<ShuffleIdentityPlan> =
        events.mapIndexedNotNull { index, event ->
            if (event !is GameEvent.LibraryShuffled) return@mapIndexedNotNull null
            val zoneId = ZoneIds.libraryOf(event.seatId.value)
            val cardIds = snap.zones[zoneId]?.contents.orEmpty()
            val priorCardIds =
                prev
                    ?.zones
                    ?.get(zoneId)
                    ?.contents
                    .orEmpty()
                    .toSet()
            val leavingCards = cardsLeavingAfterShuffle(event, moves, priorCardIds, editor).filterKeys { it !in cardIds }
            leavingCards.values.filterNotNull().sortedBy { it.order }.forEach { arrival ->
                redrawnArrivals.getOrPut(arrival.cardId) { RedrawnArrival(arrival, editor.identities.realloc(arrival.cardId)) }
            }
            val leaving =
                leavingCards.keys.map { cardId ->
                    val renamed = editor.identities.realloc(cardId)
                    editor.protoZones[renamed.new.value] = zoneId
                    cardId to renamed
                }
            ShuffleIdentityPlan(
                eventIndex = index,
                cardIds = leaving.map { it.first } + cardIds,
                reallocations =
                    cardIds.filter { prev == null || it in priorCardIds }.associateWith(editor.identities::realloc) + leaving,
            )
        }

    /**
     * The cards a shuffle covers that leave the library later in the frame, in the order they leave, each
     * with its arrival in this frame, if any. A reorder inside the library is neither.
     */
    private fun cardsLeavingAfterShuffle(
        shuffle: GameEvent.LibraryShuffled,
        moves: List<ZoneMove>,
        priorCardIds: Set<ForgeCardId>,
        editor: ProjectionState.Editor,
    ): Map<ForgeCardId, ZoneMove?> {
        val shuffleOrder = shuffle.zoneMovesBefore ?: return emptyMap()
        val result = linkedMapOf<ForgeCardId, ZoneMove?>()
        val (movesBefore, movesAfter) =
            moves
                .filterNot { it.from == Zone.Library && it.to == Zone.Library }
                .sortedBy { it.order }
                .partition { it.order < shuffleOrder }
        for (departure in movesAfter.distinctBy { it.cardId }) {
            val cardId = departure.cardId
            val before = movesBefore.filter { it.cardId == cardId }
            if (departure.from != Zone.Library || departure.fromSeat != shuffle.seatId) continue
            val arrival = before.singleOrNull()
            if (arrival == null) {
                if (before.isEmpty() && cardId in priorCardIds) result[cardId] = null
                continue
            }
            // A spell that shuffles itself in keeps its resolution's own path.
            val entersLibrary = arrival.to == Zone.Library && arrival.toSeat == shuffle.seatId && arrival.from != Zone.Stack
            val published = editor.identities.peek(cardId)?.let { it.value in editor.protoZones } == true
            if (entersLibrary && published) result[cardId] = arrival
        }
        return result
    }

    /**
     * Fills each shuffle's id pairs and renames every card that entered the shuffled library in this
     * frame too: the library lists a fresh id that carries no identity, and the arrival id, the only one
     * the transfer showed, leaves with the next diff like any transient transfer object. The old ids are
     * sorted, so their positions do not tell which card got which new id.
     * protocol: Shuffle.library-lists-remaining, Shuffle.arrival-retired, Shuffle.unpaired
     */
    private fun applyShuffleIdentityPlans(
        events: MutableList<GameEvent>,
        plans: List<ShuffleIdentityPlan>,
        transferResult: TransferResult,
        editor: ProjectionState.Editor,
    ): TransferResult {
        if (plans.isEmpty()) return transferResult
        val transfersByCard = transferResult.transfers.mapNotNull { transfer -> transfer.forgeCardId?.let { it to transfer } }.toMap()
        val arrivals = mutableMapOf<Int, Int>()
        plans.forEach { plan ->
            val pairs =
                plan.cardIds.mapNotNull { cardId ->
                    plan.reallocations[cardId]?.let { it.old.value to it.new.value }
                        ?: transfersByCard[cardId]?.let {
                            val renamed = editor.identities.realloc(cardId)
                            arrivals[renamed.old.value] = renamed.new.value
                            renamed.old.value to renamed.new.value
                        }
                }
            val event = events[plan.eventIndex] as GameEvent.LibraryShuffled
            val retiredIds = event.arrivalCardIds.mapNotNull { plan.reallocations[it]?.old?.value }
            events[plan.eventIndex] =
                event.copy(oldIds = pairs.map { it.first }.sorted(), newIds = pairs.map { it.second }, retiredIds = retiredIds)
        }
        if (arrivals.isEmpty()) return transferResult
        val libraries =
            plans
                .mapTo(
                    mutableSetOf(),
                ) { (events[it.eventIndex] as GameEvent.LibraryShuffled).seatId.value }
                .map(ZoneIds::libraryOf)
        val zones =
            transferResult.patchedZones.map { zone ->
                if (zone.zoneId !in libraries) {
                    zone
                } else {
                    zone
                        .toBuilder()
                        .clearObjectInstanceIds()
                        .addAllObjectInstanceIds(zone.objectInstanceIdsList.map { finalId(it, arrivals) })
                        .build()
                }
            }
        return transferResult.copy(
            patchedZones = zones,
            transientTransferObjectIds = transferResult.transientTransferObjectIds + (arrivals.keys - arrivals.values.toSet()),
        )
    }

    /** A library shuffled twice in one frame renames an arrival twice; the zone lists the last id. */
    private fun finalId(
        id: Int,
        renames: Map<Int, Int>,
    ): Int = renames[id]?.let { finalId(it, renames) } ?: id

    /** Keep the published permanent instance as the target for the rest of this combat. */
    private fun retainCombatDefenders(
        snapshot: GsmSnapshot,
        previous: GsmSnapshot?,
    ): GsmSnapshot {
        if (previous == null ||
            previous.phase.turn != snapshot.phase.turn ||
            previous.phase.combatNumber != snapshot.phase.combatNumber
        ) {
            return snapshot
        }
        val battlefield = snapshot.zones[ZoneIds.BATTLEFIELD]?.contents.orEmpty()
        val defenders =
            battlefield.mapNotNull { cardId ->
                val current = snapshot.boundCards[cardId] ?: return@mapNotNull null
                val attack = current.snapshot.combatRole as? CombatRole.Attacker ?: return@mapNotNull null
                if (!attack.defenderRemoved) return@mapNotNull null
                val priorAttack = previous.objects[cardId]?.combatRole as? CombatRole.Attacker
                val target =
                    priorAttack
                        ?.takeIf { it.attackerTimestamp == attack.attackerTimestamp }
                        ?.targetInstanceId
                        ?.takeIf { it > 0 && previous.seats.none { seat -> seat.seatId.value == it } }
                        ?: return@mapNotNull null
                cardId to current.copy(snapshot = current.snapshot.copy(combatRole = attack.copy(targetInstanceId = target)))
            }
        return if (defenders.isEmpty()) snapshot else snapshot.copy(boundCards = snapshot.boundCards + defenders)
    }

    @Suppress("LongMethod", "LongParameterList", "CyclomaticComplexMethod")
    private fun buildFromSnapshotInternal(
        rawSnap: GsmSnapshot,
        gameStateId: Int,
        matchId: String,
        environment: StateProjectionEnvironment,
        actions: ActionsAvailableReq? = null,
        updateType: GameStateUpdate = GameStateUpdate.SendAndRecord,
        viewingSeatId: Int = 0,
        revealForSeat: Int? = null,
        prev: GsmSnapshot? = null,
        events: FrameEventLog,
        promptFacts: PromptProjectionFacts,
        persistentFeedFacts: PersistentFeedFacts,
        effectFacts: EffectProjectionFacts,
        mechanicSourceFacts: MechanicSourceFacts,
        abilityExhaustionFacts: AbilityExhaustionFacts,
        editor: ProjectionState.Editor,
        combatViewerSeatId: Int = viewingSeatId,
    ): Draft {
        recordEarthbendResolutions(rawSnap, effectFacts, editor)
        // A Full refresh has no diff baseline but still follows the viewer's published combat.
        val combatBaseline = editor.viewerCursors[SeatId(combatViewerSeatId)]?.previousSnapshot ?: prev
        val snap = retainCombatDefenders(rawSnap, combatBaseline)
        rememberParentAbilities(snap, editor)
        val frame = GsmFrame.Companion.from(snap)

        // ═══ GATHER: snapshot mutable state (events arrive from caller) ═══
        // applyRevealProxies may append RevealProxiesDeleted on reveal end; keep local mutable copy.
        val eventsMutable = recipientScopedReveals(events.events, snap, promptFacts.activeReveal).toMutableList()
        val redrawnArrivals = linkedMapOf<ForgeCardId, RedrawnArrival>()
        val shuffleIdentityPlans = planShuffleIdentities(eventsMutable, events.zoneMoves, snap, prev, editor, redrawnArrivals)
        val inputs =
            FrameInputs(
                snap,
                prev,
                events,
                eventsMutable,
                promptFacts,
                persistentFeedFacts,
                effectFacts,
                mechanicSourceFacts,
                abilityExhaustionFacts,
                environment,
                editor,
            )
        val effectDiffs = inputs.diffEffects()
        // Persistent annotation history comes from the tentative projection editor.
        // computeBatch is pure over this value and the current feed set.
        val persistentState = editor.persistentAnnotations
        val persistSnapshot = persistentState.activeAnnotations
        val startAnnotationId = persistentState.nextAnnotationId

        // ═══ MAP: engine state → proto objects ═══
        val gameInfo = StateZoneProjection.buildGameInfo(matchId, environment.matchConfig, snap.seats.size)

        val players = snap.seats.map { PlayerMapper.buildFromSnapshot(snap, it.seatId.value) }
        val teams = PlayerMapper.buildTeams(snap.seats)

        val zones = emptyZones(snap, editor)
        val gameObjects = mutableListOf<GameObjectInfo>()
        val reveal = inputs.planReveal()
        val keywordSlots = editor.effects.effects.withKeywordSlots(effectDiffs.keywordSnapshot)
        inputs.projectPlayerZones(keywordSlots, reveal, zones, gameObjects, viewingSeatId, revealForSeat)
        inputs.projectSharedZones(keywordSlots, effectDiffs.activeGrantedAbilities, zones, gameObjects)
        // RevealedCard view synthesis / cleanup (may append RevealProxiesDeleted to eventsMutable)
        applyRevealProxies(
            reveal.activeReveal,
            reveal.revealChooser,
            snap,
            editor,
            environment,
            zones,
            gameObjects,
            eventsMutable,
            redrawnArrivals.keys,
        )
        addSpeedTriggerHolders(snap, zones, gameObjects)

        traceFrame(snap, gameObjects, zones)

        // ═══ COMPUTE: annotation pipeline (stages 1-5) ═══
        val transfers = inputs.planTransfers(zones, gameObjects, redrawnArrivals.values.toList(), shuffleIdentityPlans)
        val frameIds = transfers.frameIds
        // A table of more than two has no second seat to stand for "the other player".
        val withoutPriority = if (snap.seats.size > 2) snap.phase.activePlayer.value else 2
        val actingSeat = snap.phase.priorityPlayer?.value ?: withoutPriority
        val annotated = inputs.annotateTransfers(transfers, actingSeat)
        val combatResult = annotated.transferAnnotations.combatResult
        val feedPlan = inputs.planPersistentFeeds(transfers, persistentState)
        val holderBatch = feedPlan.holderBatch
        inputs.insertDesignationTransients(annotated.transferAnnotations.annotations, frameIds)
        val remaining = inputs.computeRemainingAnnotations(transfers, annotated, feedPlan, effectDiffs, persistentState)

        var transferResult = inputs.withCompanions(feedPlan.transferResult, frameIds, reveal)

        val cardsByIid = snap.objects.values.associateBy { editor.identities.getOrAlloc(it.forgeCardId).value }
        val activationProjection = ObjectMapper.planActivationOccurrences(transferResult.patchedObjects, cardsByIid)
        transferResult = transferResult.copy(patchedObjects = activationProjection.objects)

        val suppressedGrantIds =
            suppressedGrantIds(
                remaining.persistent,
                editor.effects.effects.activeKeywordEffects(),
                editor.effects.effects.activeGrantedAbilities(),
                cardsByIid,
            )
        val previouslySuppressed = persistentState.suppressedGrantIds
        val visibleBatch = remaining.batch.withoutSuppressedGrants(remaining.persistent, suppressedGrantIds, persistentState)

        // ═══ ASSEMBLE: build the GSM proto ═══
        val built =
            assembleGsm(
                gameStateId,
                gameInfo,
                frame,
                transferResult,
                remaining.copy(persistent = visibleBatch.allAnnotations),
                combatResult,
                teams,
                players,
                updateType,
                actions,
                actingSeat,
            )

        editor.recordPublishedFrame(transferResult, remaining.batch, holderBatch, feedPlan.timedQualificationSources, suppressedGrantIds)

        // ═══ COLLECT assembly metadata (always) ═══
        return Draft(
            gsm = built,
            projectionSnapshot = snap,
            output =
                inputs.projectionOutput(
                    transfers = transfers,
                    transferResult = transferResult,
                    visibleBatch = visibleBatch,
                    staleReveals = reveal.staleReveals,
                    convokePlan = annotated.convokePlan,
                    consumedTargetSpecs = remaining.consumedTargetSpecs,
                    holderBatch = holderBatch,
                    priorPersistentAnnotations = persistSnapshot - previouslySuppressed,
                    activationOccurrences = activationProjection.occurrences,
                ),
            firstAnnotationId = startAnnotationId,
            idResolver = frameIds,
            objectRefreshInstanceIds = inputs.objectRefreshInstanceIds(effectDiffs, reveal.lookedAtLibraryCards),
        )
    }

    /** The batch as the client sees it: a newly suppressed grant is deleted, an already suppressed one is not deleted again. */
    private fun PersistentAnnotationStore.BatchResult.withoutSuppressedGrants(
        persistent: List<AnnotationInfo>,
        suppressedGrantIds: Set<Int>,
        persistentState: PersistentAnnotationState,
    ): PersistentAnnotationStore.BatchResult =
        copy(
            allAnnotations = persistent.filterNot { it.id in suppressedGrantIds },
            deletedIds =
                deletedIds.filterNot { it in persistentState.suppressedGrantIds } +
                    suppressedGrantIds.filter { it in persistentState.activeAnnotations && it !in persistentState.suppressedGrantIds },
        )

    /** Carries this frame's holders, retired ids and persistent rows into the next one. */
    private fun ProjectionState.Editor.recordPublishedFrame(
        transferResult: TransferResult,
        batch: PersistentAnnotationStore.BatchResult,
        holderBatch: HolderBatch,
        timedQualificationSources: TimedQualificationSources,
        suppressedGrantIds: Set<Int>,
    ) {
        holderBatch.removed.forEach(delayedTriggerHolders::remove)
        holderBatch.added.forEach { delayedTriggerHolders[it.iid] = it }
        transferResult.lifecycle.applyTo(this)
        persistentAnnotations =
            persistentAnnotations.copy(
                activeAnnotations = batch.allAnnotations.associateBy { it.id },
                nextPersistentId = batch.nextPersistentId,
                nextCounterIdentity = batch.nextCounterIdentity,
                imprintDisplayIds = batch.imprintDisplayIds,
                timedQualificationSources = timedQualificationSources,
                suppressedGrantIds = suppressedGrantIds,
            )
        transientTransferObjectIds =
            transferResult.transientTransferObjectIds.mapTo(mutableSetOf(), ::InstanceId)
    }

    private fun rememberParentAbilities(
        snap: GsmSnapshot,
        editor: ProjectionState.Editor,
    ) {
        snap.objects.forEach { (cardId, card) ->
            card.emblem?.let { editor.emblemLineage.putIfAbsent(cardId, it) }
            if (card.tokenParentAbilityInstanceId != 0) editor.tokenParentInstanceIds.putIfAbsent(cardId, card.tokenParentAbilityInstanceId)
        }
    }

    private fun traceFrame(
        snap: GsmSnapshot,
        gameObjects: List<GameObjectInfo>,
        zones: List<ZoneInfo>,
    ) {
        log.trace(
            "buildFromSnapshot: phase={} turn={} hand={} objects={} zones={}",
            snap.phase.phase,
            snap.phase.turn,
            snap.zones[ZoneIds.P1_HAND]?.contents?.size ?: 0,
            gameObjects.size,
            zones.size,
        )
    }

    private fun recordEarthbendResolutions(
        rawSnap: GsmSnapshot,
        effectFacts: EffectProjectionFacts,
        editor: ProjectionState.Editor,
    ) {
        val effectPlanner = editor.effects
        val earthbendResolutions = effectFacts.pendingEarthbendResolutions
        val earthbendSignatures = effectFacts.battlefieldEarthbendSignatures
        for (resolution in earthbendResolutions) {
            if (rawSnap.boundCards[resolution.sourceCardId] == null) continue
            val sourceIid = editor.identities.getOrAlloc(resolution.sourceCardId)
            val resolvingIid =
                if (resolution.abilityForgeId != 0) {
                    editor.identities.getOrAlloc(StackAbilityKey.FromAbility(resolution.abilityForgeId))
                } else {
                    sourceIid
                }
            effectPlanner.earthbend.recordResolution(
                resolution = resolution,
                sourceCardGrpId = rawSnap.boundCards[resolution.sourceCardId]?.snapshot?.grpId ?: 0,
                sourceInstanceId = sourceIid.value,
                resolvingInstanceId = resolvingIid.value,
                battlefieldSignatures = earthbendSignatures,
                targetInstanceId = { forgeCardId -> editor.identities.getOrAlloc(forgeCardId).value },
                nextEffectId = effectPlanner.effects::nextEffectId,
            )
        }
    }

    private fun FrameInputs.diffEffects(): EffectDiffs {
        val effectPlanner = editor.effects
        val initEffectDiff = effectPlanner.effects.emitInitEffectsOnce()
        val boostSnapshot = boostEntries(effectFacts, editor.identities)
        val effectDiff = effectPlanner.effects.diffBoosts(boostSnapshot, effectFacts.ptStatics)
        val keywordSnapshot = keywordEntries(effectFacts, effectPlanner.earthbend, editor.identities)
        val keywordDiff = effectPlanner.effects.diffKeywords(keywordSnapshot)
        val grantedAbilitySnapshot = grantedAbilityEntries(effectFacts, editor.identities)
        val grantedAbilityDiff = effectPlanner.effects.diffGrantedAbilities(grantedAbilitySnapshot)
        val removalDiff = effectPlanner.effects.diffAbilityRemovals(abilityRemovalEntries(snap, editor.identities))
        val activeGrantedAbilities = effectPlanner.effects.activeGrantedAbilities().groupBy { it.cardInstanceId }
        return EffectDiffs(
            initEffectDiff,
            effectDiff,
            keywordSnapshot,
            keywordDiff,
            grantedAbilityDiff,
            removalDiff,
            activeGrantedAbilities,
        )
    }

    /** Every zone of a full state, holding nothing yet except Limbo's retired ids. */
    private fun emptyZones(
        snap: GsmSnapshot,
        editor: ProjectionState.Editor,
    ): MutableList<ZoneInfo> {
        val zones = mutableListOf<ZoneInfo>()

        // Full state sends seven shared zones plus one revealed zone and four personal zones per seat.
        for (seat in snap.seats) {
            zones.add(ZoneMapper.makeZone(ZoneIds.revealedOf(seat.seatId), ZoneType.Revealed, seat.seatId.value, Visibility.Public))
        }
        zones.add(ZoneMapper.makeZone(ZoneIds.SUPPRESSED, ZoneType.Suppressed, 0, Visibility.Public))
        zones.add(ZoneMapper.makeZone(ZoneIds.PENDING, ZoneType.Pending, 0, Visibility.Public))
        zones.add(ZoneMapper.makeZone(ZoneIds.COMMAND, ZoneType.Command, 0, Visibility.Public))
        zones.add(ZoneMapper.makeZone(ZoneIds.STACK, ZoneType.Stack, 0, Visibility.Public))
        zones.add(ZoneMapper.makeZone(ZoneIds.BATTLEFIELD, ZoneType.Battlefield, 0, Visibility.Public))
        zones.add(ZoneMapper.makeZone(ZoneIds.EXILE, ZoneType.Exile, 0, Visibility.Public))
        // Limbo zone: include all previously accumulated retired instanceIds.
        // TriggerHolder iids are spliced in after the holder-tracker diff runs
        // below — see the splice that wraps `transferResultWithHolders`. They
        // must reflect post-diff state (holder added → in zone, holder removed
        // → out of zone) so the deletion GSM's Limbo listing doesn't disagree
        // with `diffDeletedInstanceIds`.
        val limboZone =
            ZoneInfo
                .newBuilder()
                .setZoneId(ZoneIds.LIMBO)
                .setType(ZoneType.Limbo)
                .setVisibility(Visibility.Public)
        for (id in editor.limboInstanceIds) {
            limboZone.addObjectInstanceIds(id)
        }
        zones.add(limboZone.build())
        return zones
    }

    private fun FrameInputs.planReveal(): RevealPlan {
        // Classify a stale reveal from materialized prompt facts. Its compare-and-clear
        // intent returns with this draft and runs only after an accepted commit.
        val (pendingReveal, staleReveals) = detectActiveReveal(promptFacts, editor.revealProxies.isEmpty())
        val revealKey = promptFacts.activeReveal?.key
        val continuingPublic = revealKey != null && revealKey == editor.revealProxies.publicPrompt
        editor.revealProxies.publicPrompt = null
        val activeReveal =
            pendingReveal?.let { reveal ->
                if (snap.seats.size <= 2 || reveal.lookOnly) return@let reveal
                val publicCards =
                    eventsMutable
                        .filterIsInstance<GameEvent.CardsRevealed>()
                        .filter { !it.lookOnly && it.ownerSeatId == reveal.ownerSeatId && it.sourceZone == RevealZone.HAND }
                        .flatMapTo(mutableSetOf()) { it.cardIds }
                if (continuingPublic || publicCards.containsAll(reveal.allHandCardIds)) {
                    editor.revealProxies.publicPrompt = revealKey
                    reveal
                } else {
                    reveal.copy(lookOnly = true)
                }
            }
        // Only a reveal of the whole hand makes the hand zone public; a subset travels as reveal proxies,
        // so the unrevealed cards keep their identity.
        val revealChooser =
            promptFacts.activeReveal
                ?.key
                ?.seatId
                ?.value
        val revealedHandSeat = activeReveal?.takeIf { it.revealsWholeHand(snap) }?.ownerSeatId?.value
        // Cards a partial reveal offers to the chooser; they keep their real instance ids so the
        // reveal-choice prompt can address them, and no other card of the hand is emitted.
        val partiallyRevealedCards =
            activeReveal
                ?.takeUnless { it.revealsWholeHand(snap) }
                ?.allHandCardIds
                ?.toSet()
                .orEmpty()
        // Cards an effect has their owner look at in their own library ("look at the top card"):
        // sent privately in this state, before any prompt that names them. The objects' viewers
        // keep them out of other seats' views (Draft.forViewer). A shuffle or random return
        // in this frame can invalidate that reveal: it must not identify the new library IDs.
        val shuffledSeats = eventsMutable.filterIsInstance<GameEvent.LibraryShuffled>().mapTo(mutableSetOf()) { it.seatId }
        val randomizedReturns = ZoneMoveLedger.randomizedReturns(events.zoneMoves)
        val lookedAtLibraryCards =
            eventsMutable
                .filterIsInstance<GameEvent.CardsRevealed>()
                .filter { it.viewerSeatId == it.ownerSeatId && it.sourceZone == RevealZone.LIBRARY }
                .filterNot { it.ownerSeatId in shuffledSeats }
                .flatMapTo(mutableSetOf()) { it.cardIds }
                .apply {
                    if (isNotEmpty() && randomizedReturns.isNotEmpty()) {
                        for (move in events.zoneMoves) if (move.order in randomizedReturns) remove(move.cardId)
                    }
                }
        return RevealPlan(
            activeReveal,
            staleReveals,
            revealChooser,
            revealedHandSeat,
            partiallyRevealedCards,
            lookedAtLibraryCards,
        )
    }

    private fun FrameInputs.projectPlayerZones(
        keywordSlots: Map<Int, List<EffectTracker.KeywordEntry>>,
        reveal: RevealPlan,
        zones: MutableList<ZoneInfo>,
        gameObjects: MutableList<GameObjectInfo>,
        viewingSeatId: Int,
        revealForSeat: Int?,
    ) {
        for ((seat) in snap.seats) {
            ZoneMapper.addPlayerZonesFromSnapshot(
                seat,
                snap,
                environment,
                editor.identities::getOrAlloc,
                zones,
                gameObjects,
                ZoneIds.handOf(seat),
                ZoneIds.libraryOf(seat),
                ZoneIds.graveyardOf(seat),
                ZoneIds.sideboardOf(seat),
                viewingSeatId,
                revealForSeat,
                revealHand = reveal.revealedHandSeat == seat.value,
                lookHand = reveal.activeReveal?.lookOnly == true,
                revealChooser = reveal.revealChooser,
                revealedCardIds = reveal.partiallyRevealedCards,
                previousSnapshot = prev,
                lookedAtLibraryCards = reveal.lookedAtLibraryCards,
                keywordSnapshot = keywordSlots,
            )
        }
    }

    private fun FrameInputs.projectSharedZones(
        keywordSlots: Map<Int, List<EffectTracker.KeywordEntry>>,
        activeGrantedAbilities: Map<Int, List<EffectTracker.TrackedGrantedAbility>>,
        zones: MutableList<ZoneInfo>,
        gameObjects: MutableList<GameObjectInfo>,
    ) {
        val annotationJournal = editor.annotations
        val effectPlanner = editor.effects
        val earthbendSignatures = effectFacts.battlefieldEarthbendSignatures
        val earthbendProjection: (ForgeCardId) -> EarthbendProjection? = { forgeCardId ->
            effectPlanner.earthbend.projectionFor(
                forgeCardId,
                earthbendSignatures.firstOrNull { it.forgeCardId == forgeCardId }?.signature,
            )
        }
        // Populate shared zones with cards.
        projectSharedZone(
            snap,
            ZoneIds.BATTLEFIELD,
            environment,
            editor,
            zones,
            gameObjects,
            keywordSlots,
            earthbendProjection,
            activeGrantedAbilities,
        )
        projectSharedZone(snap, ZoneIds.STACK, environment, editor, zones, gameObjects)
        projectSharedZone(snap, ZoneIds.SUPPRESSED, environment, editor, zones, gameObjects)
        projectSharedZone(snap, ZoneIds.EXILE, environment, editor, zones, gameObjects)
        projectSharedZone(snap, ZoneIds.COMMAND, environment, editor, zones, gameObjects)

        // Stack abilities (triggers, activated abilities not represented as zone cards)
        val stateZoneFacts = StateZoneProjection.zoneTransferFacts(snap)
        ZoneMapper.addStackAbilitiesFromSnapshot(
            snap = snap,
            instanceIdLookup = editor.identities::getOrAlloc,
            activatedSourceLookup = { annotationJournal.ability(it)?.sourceIidAtCreate },
            paradigmSourceStackIidLookup = { forgeCardId ->
                StateZoneProjection.paradigmSourceStackIid(
                    facts = stateZoneFacts,
                    forgeCardId = forgeCardId,
                    stackIidLookup = annotationJournal::paradigmSourceStackIidFor,
                )
            },
            zones = zones,
            gameObjects = gameObjects,
        )
    }

    /** Zone transfers with their new instance ids, and what depends on those ids. */
    private fun FrameInputs.planTransfers(
        zones: List<ZoneInfo>,
        gameObjects: List<GameObjectInfo>,
        redrawnArrivals: List<RedrawnArrival>,
        shuffleIdentityPlans: List<ShuffleIdentityPlan>,
    ): TransferPlan {
        var transferResult =
            ZoneTransferAdapter.detectZoneTransfers(
                gameObjects,
                zones,
                editor,
                snap,
                eventsMutable,
                prev,
                mechanicSourceFacts,
                zoneMoves = events.zoneMoves,
                redrawnArrivals = redrawnArrivals,
            )
        transferResult = applyShuffleIdentityPlans(eventsMutable, shuffleIdentityPlans, transferResult, editor)
        recordParadigmSourceStackIids(transferResult, snap, editor.annotations)
        // Frame-scoped id resolver — uses the planned-realloc map so any consumer
        // asking "what iid will the client see for this card?" gets the
        // post-realloc answer before the transition installs.
        val frameIds =
            FrameIdResolver(
                editor.identities,
                FrameIdResolver.postReallocIids(transferResult),
            )
        // An ability-made token's parent is the stack object TokenCreated names. It is stored so later GSMs,
        // which rebuild the token from its snapshot, name the same object.
        val abilityTokenParents =
            eventsMutable
                .filterIsInstance<GameEvent.TokenCreated>()
                .mapNotNull { event ->
                    val sourceCardId = event.sourceCardId ?: return@mapNotNull null
                    if (event.sourceAbilityForgeId == 0) return@mapNotNull null
                    event.cardId to AnnotationContext.stackAbilityIid(event.sourceAbilityForgeId, sourceCardId, frameIds)
                }
        abilityTokenParents.forEach { (cardId, parentIid) -> editor.tokenParentInstanceIds[cardId] = parentIid }
        val tokenParents = abilityTokenParents.associate { (cardId, parentIid) -> frameIds.cardIid(cardId).value to parentIid }
        if (tokenParents.isNotEmpty()) {
            transferResult =
                transferResult.copy(
                    patchedObjects =
                        transferResult.patchedObjects.map { obj ->
                            tokenParents[obj.instanceId]?.let { obj.toBuilder().setParentId(it).build() } ?: obj
                        },
                )
        }
        val (opponentKnowledge, nextOpponentKnowledge) =
            OpponentKnowledgeTracker.plan(
                editor.opponentKnowledge,
                snap,
                frameIds,
                eventsMutable,
                randomizedLibraryArrivals =
                    transferResult.transfers
                        .filter { it.randomizedReturn }
                        .mapTo(mutableSetOf()) { InstanceId(it.newId) },
            )
        editor.opponentKnowledge = nextOpponentKnowledge
        val resolvedStackAbilityIids =
            eventsMutable
                .filterIsInstance<GameEvent.SpellResolved>()
                .filter { it.isTrigger || it.isAbility }
                .mapTo(linkedSetOf()) { AnnotationContext.stackAbilityIid(it.abilityForgeId, it.cardId, frameIds) }
        transferResult = transferResult.withoutStackAbilities(resolvedStackAbilityIids)
        transferResult =
            transferResult.withDecayedCleanupAffectors(
                eventsMutable,
                snap,
                environment.cardReferences,
                frameIds,
            )
        return TransferPlan(transferResult, frameIds, opponentKnowledge, resolvedStackAbilityIids)
    }

    private fun FrameInputs.annotateTransfers(
        transfers: TransferPlan,
        actingSeat: Int,
    ): AnnotatedTransfers {
        val transferResult = transfers.transferResult
        val annotationContext =
            AnnotationContext(
                editor = editor,
                environment = environment,
                snap = snap,
                frameIds = transfers.frameIds,
                events = eventsMutable,
                frameEntryStep = prev?.let { GsmFrame.from(it).step },
                promptFacts = promptFacts,
                effectFacts = effectFacts,
                opponentKnowledge = transfers.opponentKnowledge,
                transferResult = transferResult,
                mechanicSourceFacts = mechanicSourceFacts,
                abilityExhaustionFacts = abilityExhaustionFacts,
            )
        val transferAnnotations =
            AnnotationPipeline.computeAnnotations(
                ctx = annotationContext,
                transferResult = transferResult,
                actingSeat = actingSeat,
                annotationJournal = editor.annotations,
            )

        val convokePaymentsBySource = annotationContext.activeConvokePaymentsBySource()
        val convokePlan = ConvokeContributor.plan(annotationContext)
        transferAnnotations.annotations.addAll(convokePlan.transient)
        return AnnotatedTransfers(transferAnnotations, convokePaymentsBySource, convokePlan)
    }

    /** Persistent rows of this frame and the delayed-trigger holders that enter or leave with them. */
    private fun FrameInputs.planPersistentFeeds(
        transfers: TransferPlan,
        persistentState: PersistentAnnotationState,
    ): PersistentFeedPlan {
        val frameIds = transfers.frameIds
        var transferResult = transfers.transferResult
        val decayedCleanupSourcesThisGsm =
            updateDecayedCleanupSources(
                eventsMutable,
                snap,
                environment.cardReferences,
                transferResult,
                editor.annotations,
            )

        val persistentFeedResult =
            PersistentFeedBuilder.build(
                events = eventsMutable,
                snap = snap,
                prev = prev,
                frameIds = frameIds,
                decayedCleanupSourcesThisGsm = decayedCleanupSourcesThisGsm,
                transferResult = transferResult,
                promptFacts = promptFacts,
                persistentFeedFacts = persistentFeedFacts,
                references = environment.cardReferences,
                previousTimedQualificationSources = persistentState.timedQualificationSources,
            )
        val activeHolderRecords = editor.delayedTriggerHolders.toMap()
        val carriedHolders =
            delayedTriggerHoldersAwaitingLiveAbility(
                activeHolders = activeHolderRecords.values.toList(),
                currentHolders = persistentFeedResult.currentHolders,
                activeAnnotations = persistentState.activeAnnotations.values,
                snap = snap,
                identities = editor.identities,
            )
        val currentHolders = persistentFeedResult.currentHolders + carriedHolders
        val currentHoldersByIid = currentHolders.associateBy { it.iid }
        val holderBatch =
            HolderBatch(
                added = currentHolders.filter { it.iid !in activeHolderRecords },
                removed = (activeHolderRecords.keys - currentHoldersByIid.keys).toList(),
            )
        val removedHolderRecords = holderBatch.removed.mapNotNull(activeHolderRecords::get)
        val delayedTriggerAffectorReplacements =
            delayedTriggerAffectorReplacements(removedHolderRecords, snap, frameIds)
        val postDiffActiveIids =
            (activeHolderRecords.keys + holderBatch.added.map { it.iid }) -
                holderBatch.removed.toSet()
        transferResult = transferResult.withDelayedTriggerHolders(holderBatch, postDiffActiveIids, editor.effects)
        // Stack contents (cards) plus stack-resident Ability gameObjects — both
        // can own persistent trigger relations.
        val stackIids: Set<Int> = frameIds.stackInstanceIds(snap)
        val resolvingStackIids: Set<Int> =
            (
                transferResult.transfers
                    .filter { it.srcZoneId == ZoneIds.STACK }
                    .map { it.origId } +
                    eventsMutable
                        .filterIsInstance<GameEvent.SpellResolved>()
                        .filter { it.isTrigger || it.isAbility }
                        .map { AnnotationContext.stackAbilityIid(it.abilityForgeId, it.cardId, frameIds) }
            ).toSet()
        val persistentFeeds =
            PersistentFeedBuilder.remapDelayedTriggerAffectees(
                feeds =
                    PersistentFeedBuilder.retainDelayedTriggerAffectees(
                        feeds = persistentFeedResult.feeds,
                        activeAnnotations = persistentState.activeAnnotations.values,
                        holderIids = carriedHolders.map { it.iid }.toSet() + (stackIids - resolvingStackIids),
                    ),
                activeAnnotations = persistentState.activeAnnotations.values,
                affectorReplacements = delayedTriggerAffectorReplacements,
            )
        return PersistentFeedPlan(
            transferResult,
            persistentFeeds,
            persistentFeedResult.timedQualificationSources,
            holderBatch,
            postDiffActiveIids,
            delayedTriggerAffectorReplacements,
            stackIids,
            resolvingStackIids,
        )
    }

    private fun FrameInputs.insertDesignationTransients(
        annotations: MutableList<AnnotationInfo>,
        frameIds: FrameIdResolver,
    ) {
        // Transient gain/lose Designation annotations — diff prev vs cur on the
        // `Source on battlefield with isPrepared` set. Gains insert before the
        // Stack→Battlefield Resolve ZoneTransfer for the same source iid to match
        // the protocol's bracket order (annotation 848 before 849 in the spec).
        // Loses append at the end (cast acceptance has no co-located ZT for the
        // source — the ZT is on the copy moving Exile→Stack). Skipped on full
        // snapshot rebuild (prev == null) — the persistent Designation pAnn alone
        // re-syncs client state on rebuild.
        if (prev != null) {
            val resolvingAbilityIid =
                eventsMutable
                    .filterIsInstance<GameEvent.SpellResolved>()
                    .filter { it.isTrigger || it.isAbility }
                    .map { resolved ->
                        InstanceId(AnnotationContext.stackAbilityIid(resolved.abilityForgeId, resolved.cardId, frameIds))
                    }.singleOrNull()
            insertStateDesignationTransients(
                annotations = annotations,
                prev = prev,
                cur = snap,
                resolveInstanceId = editor.identities::getOrAlloc,
                resolveAffectorId = { spec, _ ->
                    if (spec.kind == DesignationKind.SUSPECTED) resolvingAbilityIid else null
                },
            )
            insertDayNightDesignationTransients(annotations, prev.dayTime, snap.dayTime)
            insertSeatDesignationTransients(annotations, prev.seats, snap.seats)
        }
    }

    private fun FrameInputs.frameContext(
        frameIds: FrameIdResolver,
        feedPlan: PersistentFeedPlan,
    ): FrameContext {
        val transferResult = feedPlan.transferResult
        val stackIids = feedPlan.stackIids
        val resolvingStackIids = feedPlan.resolvingStackIids
        val battlefieldIids: Set<Int> = frameIds.battlefieldInstanceIds(snap)
        val controllerOf: Map<Int, SeatId> =
            snap.boundCards.values.associate { bound ->
                editor.identities.getOrAlloc(bound.forgeCardId).value to bound.snapshot.controller
            }
        return FrameContext(
            phase = snap.phase.phase,
            activePlayerSeats = snap.phase.activePlayers,
            battlefieldIids = battlefieldIids,
            retiredInstanceIds =
                buildList {
                    addAll(transferResult.lifecycle.retiredIds)
                    // A token can disappear without a zone handoff.
                    for (event in eventsMutable) {
                        if (event is GameEvent.TokenDestroyed) add(frameIds.cardIid(event.cardId).value)
                    }
                },
            controllerOf = controllerOf,
            stackIids = stackIids,
            resolvingStackIids = resolvingStackIids,
            displayCardAffectors = battlefieldIids + feedPlan.postDiffActiveIids + (stackIids - resolvingStackIids),
            displayCardExileIds =
                transferResult.patchedZones
                    .firstOrNull { it.zoneId == ZoneIds.EXILE }
                    ?.objectInstanceIdsList
                    .orEmpty()
                    .toSet(),
            delayedTriggerAffectorReplacements = feedPlan.delayedTriggerAffectorReplacements,
            turnChanged = prev != null && prev.phase.turn != snap.phase.turn,
        )
    }

    /** Stages 4-5 + persistent computation. */
    private fun FrameInputs.computeRemainingAnnotations(
        transfers: TransferPlan,
        annotated: AnnotatedTransfers,
        feedPlan: PersistentFeedPlan,
        effectDiffs: EffectDiffs,
        persistentState: PersistentAnnotationState,
    ): AnnotationPipeline.RemainingAnnotationsResult {
        val transferResult = feedPlan.transferResult
        val transferAnnotations = annotated.transferAnnotations
        val (annotations, transferPersistent, combatResult) = transferAnnotations
        val frameContext = frameContext(transfers.frameIds, feedPlan)
        // Stage-4-5 contributors may need the frame's pre-reallocation identities.
        val annCtx =
            AnnotationContext(
                editor = editor,
                environment = environment,
                snap = snap,
                frameIds = transfers.frameIds,
                events = eventsMutable,
                frameEntryStep = prev?.let { GsmFrame.from(it).step },
                promptFacts = promptFacts,
                effectFacts = effectFacts,
                opponentKnowledge = transfers.opponentKnowledge,
                transferResult = transferResult,
                mechanicSourceFacts = mechanicSourceFacts,
                abilityExhaustionFacts = abilityExhaustionFacts,
            )
        return AnnotationPipeline.computeRemainingAnnotations(
            annCtx,
            annotations,
            transferPersistent,
            effectDiffs.initEffectDiff,
            effectDiffs.effectDiff,
            persistentState.activeAnnotations,
            persistentState.nextPersistentId,
            frameContext = frameContext,
            keywordDiff = effectDiffs.keywordDiff,
            grantedAbilityDiff = effectDiffs.grantedAbilityDiff,
            removalDiff = effectDiffs.removalDiff,
            combatResult = combatResult,
            persistentFeeds = feedPlan.persistentFeeds,
            returningExiles = persistentFeedFacts.returningExiles,
            convokePaymentsBySource = annotated.convokePaymentsBySource,
            transferResult = transferResult,
            sacrificePaymentUnitsByCastEvent = transferAnnotations.sacrificePaymentUnitsByCastEvent,
            annotationJournal = editor.annotations,
        )
    }

    private fun FrameInputs.withCompanions(
        transferResult: TransferResult,
        frameIds: FrameIdResolver,
        reveal: RevealPlan,
    ): TransferResult =
        LinkedFaceCompanionProjector
            .append(
                transferResult,
                snap,
                editor,
                environment,
                frameIds,
                prev,
                reveal.revealedHandSeat,
                reveal.revealChooser.takeIf {
                    reveal.activeReveal?.lookOnly == true
                },
            ).withUnavailableCompanions(snap, environment)

    /** A companion that is gone from outside the game stays known to the client as a Limbo object. */
    private fun TransferResult.withUnavailableCompanions(
        snap: GsmSnapshot,
        environment: StateProjectionEnvironment,
    ): TransferResult {
        var transferResult = this
        for (seat in snap.seats) {
            val companion = seat.companion ?: continue
            if (companion.available) continue
            val iid = companion.originalInstanceId
            val ghost =
                ObjectMapper.buildFromSnapshot(
                    companion.card.snapshot,
                    iid,
                    ZoneIds.LIMBO,
                    seat.seatId.value,
                    environment.cardProto,
                    Visibility.Public,
                )
            transferResult =
                transferResult.copy(
                    patchedObjects = transferResult.patchedObjects.filter { it.instanceId != iid } + ghost,
                    patchedZones =
                        transferResult.patchedZones.map { zone ->
                            if (zone.zoneId == ZoneIds.LIMBO && iid !in zone.objectInstanceIdsList) {
                                zone.toBuilder().addObjectInstanceIds(iid).build()
                            } else {
                                zone
                            }
                        },
                )
        }
        return transferResult
    }

    @Suppress("LongParameterList")
    private fun FrameInputs.projectionOutput(
        transfers: TransferPlan,
        transferResult: TransferResult,
        visibleBatch: PersistentAnnotationStore.BatchResult,
        staleReveals: List<PromptProjectionFacts.RevealFact>,
        convokePlan: ConvokeContributor.Plan,
        consumedTargetSpecs: List<TargetSpecFact>,
        holderBatch: HolderBatch,
        priorPersistentAnnotations: Map<Int, AnnotationInfo>,
        activationOccurrences: Map<ForgeCardId, Map<SeatId, List<ActivatedAbilityOccurrence>>>,
    ): ProjectionOutput =
        ProjectionOutput(
            idReallocations = transferResult.idReallocations,
            persistentBatch = visibleBatch,
            promptFactConsumption =
                promptFactConsumption(staleReveals, convokePlan, consumedTargetSpecs),
            holderBatch = holderBatch,
            diffDeletedInstanceIds = deletedStackAndLibraryIds(transfers, transferResult),
            openingHandAbilityDeletedInstanceIds =
                transferResult.transfers
                    .map { it.openingHandAbilityInstanceId }
                    .filter { it != 0 }
                    .distinct()
                    .map(::InstanceId),
            consumedEarthbendResolutionVersions = effectFacts.pendingEarthbendResolutions.mapTo(mutableSetOf()) { it.version },
            priorPersistentAnnotations = priorPersistentAnnotations,
            activationOccurrences = activationOccurrences,
        )

    private fun FrameInputs.promptFactConsumption(
        staleReveals: List<PromptProjectionFacts.RevealFact>,
        convokePlan: ConvokeContributor.Plan,
        consumedTargetSpecs: List<TargetSpecFact>,
    ): PromptFactConsumption =
        PromptFactConsumption(
            choiceResults = promptFacts.choiceResults.map { it.key },
            staleReveals = staleReveals.map { it.key },
            convokePayments = convokePlan.consumedPayments.map { it.key },
            collectEvidenceCosts =
                promptFacts.collectEvidenceCosts
                    .filter { fact ->
                        eventsMutable.any { it is GameEvent.SpellCast && it.cardId == fact.context.sourceForgeCardId }
                    }.map { it.key },
            targetSpecs = consumedTargetSpecs.map { it.key },
        )

    private fun FrameInputs.deletedStackAndLibraryIds(
        transfers: TransferPlan,
        transferResult: TransferResult,
    ): List<InstanceId> =
        (
            stackTransferDeletedIds(transferResult) + transfers.resolvedStackAbilityIids +
                transferResult.stackAbilityDisappearances.filter { it.fromPending }.map { it.abilityInstanceId } +
                eventsMutable.filterIsInstance<GameEvent.LibraryShuffled>().flatMap { it.retiredIds }
        ).distinct()
            .map { InstanceId(it) }

    /** Objects to send again although their [CardSnapshot] may be unchanged. */
    private fun FrameInputs.objectRefreshInstanceIds(
        effectDiffs: EffectDiffs,
        lookedAtLibraryCards: Set<ForgeCardId>,
    ): Set<Int> =
        (
            snap.objects.values
                .filter {
                    it.activationOccurrences.isNotEmpty() ||
                        prev
                            ?.objects
                            ?.get(it.forgeCardId)
                            ?.activationOccurrences
                            ?.isNotEmpty() == true
                }.map { editor.identities.getOrAlloc(it.forgeCardId).value } +
                effectDiffs.keywordDiff.created.map { it.cardInstanceId } +
                effectDiffs.keywordDiff.destroyed.map { it.cardInstanceId } +
                effectDiffs.grantedAbilityDiff.created.map { it.cardInstanceId } +
                effectDiffs.grantedAbilityDiff.destroyed.map { it.cardInstanceId } +
                effectDiffs.removalDiff.created.map { it.cardInstanceId } +
                effectDiffs.removalDiff.destroyed.map { it.cardInstanceId } +
                lookedAtLibraryCards.map { editor.identities.getOrAlloc(it).value }
        ).toSet()

    private fun recordParadigmSourceStackIids(
        transferResult: TransferResult,
        snap: GsmSnapshot,
        annotationJournal: AnnotationProjectionState.Planner,
    ) {
        for (transfer in transferResult.transfers) {
            val forgeCardId = transfer.forgeCardId ?: continue
            if (!StateZoneProjection.isParadigm(snap, forgeCardId)) continue
            val isOriginalCast =
                transfer.category == TransferCategory.CastSpell &&
                    transfer.srcZoneId in ZoneIds.hands &&
                    transfer.destZoneId == ZoneIds.STACK
            val isStackSelfExile =
                transfer.category == TransferCategory.Exile &&
                    transfer.srcZoneId == ZoneIds.STACK &&
                    transfer.destZoneId == ZoneIds.EXILE
            if (isOriginalCast) {
                annotationJournal.recordParadigmSourceStackIid(forgeCardId, transfer.newId)
            } else if (isStackSelfExile) {
                annotationJournal.recordParadigmSourceStackIidIfAbsent(forgeCardId, transfer.origId)
            }
        }
    }

    private fun projectSharedZone(
        snap: GsmSnapshot,
        arenaZoneId: Int,
        environment: StateProjectionEnvironment,
        editor: ProjectionState.Editor,
        zones: MutableList<ZoneInfo>,
        gameObjects: MutableList<GameObjectInfo>,
        keywordSnapshot: Map<Int, List<EffectTracker.KeywordEntry>> = emptyMap(),
        earthbendProjection: (ForgeCardId) -> EarthbendProjection? = { null },
        grantedAbilitySnapshot: Map<Int, List<EffectTracker.TrackedGrantedAbility>> = emptyMap(),
    ) {
        ZoneMapper.addSharedZoneCardsFromSnapshot(
            snap = snap,
            arenaZoneId = arenaZoneId,
            environment = environment,
            instanceIdLookup = editor.identities::getOrAlloc,
            zones = zones,
            gameObjects = gameObjects,
            keywordSnapshot = keywordSnapshot,
            earthbendProjection = earthbendProjection,
            grantedAbilitySnapshot = grantedAbilitySnapshot,
        )
    }

    private fun addSpeedTriggerHolders(
        snap: GsmSnapshot,
        zones: MutableList<ZoneInfo>,
        gameObjects: MutableList<GameObjectInfo>,
    ) {
        val activeSeats = snap.seats.filter { it.speed > 0 }.map { it.seatId }
        if (activeSeats.isEmpty()) return
        val limbo = zones.firstOrNull { it.zoneId == ZoneIds.LIMBO } ?: return
        val limboIids = limbo.objectInstanceIdsList.toMutableSet()
        for (seat in activeSeats) {
            val iid = FrameIdResolver.speedTriggerHolderIid(seat)
            limboIids.add(iid.value)
            if (gameObjects.none { it.instanceId == iid.value }) {
                gameObjects += ObjectMapper.buildTriggerHolderObject(iid.value, seat.value)
            }
        }
        zones.removeIf { it.zoneId == ZoneIds.LIMBO }
        zones +=
            limbo
                .toBuilder()
                .clearObjectInstanceIds()
                .addAllObjectInstanceIds(limboIids)
                .build()
    }

    private fun boostEntries(
        facts: EffectProjectionFacts,
        identities: leyline.game.state.InstanceIdRegistry.Planner,
    ): Map<Int, List<EffectTracker.BoostEntry>> {
        val instanceIds = linkedMapOf<ForgeCardId, Int>()
        val entriesByInstance = linkedMapOf<Int, MutableList<EffectTracker.BoostEntry>>()
        for (entry in facts.boostEntries) {
            val instanceId = instanceIds.getOrPut(entry.forgeCardId) { identities.getOrAlloc(entry.forgeCardId).value }
            entriesByInstance
                .getOrPut(instanceId) { mutableListOf() }
                .add(
                    EffectTracker.BoostEntry(
                        timestamp = entry.timestamp,
                        staticId = entry.staticId,
                        power = entry.power,
                        toughness = entry.toughness,
                        sourceAbilityGrpId = entry.sourceAbilityGrpId,
                        sourceForgeCardId = entry.sourceForgeCardId,
                    ),
                )
        }
        return entriesByInstance.mapValues { (_, entries) -> entries.toList() }
    }

    /** Ability-removing effects per battlefield permanent; a specific removal hiding no row has no client effect. */
    private fun abilityRemovalEntries(
        snap: GsmSnapshot,
        identities: InstanceIdRegistry.Planner,
    ): Map<Int, List<EffectTracker.RemovalEntry>> {
        val entries = linkedMapOf<Int, List<EffectTracker.RemovalEntry>>()
        for (card in snap.objects.values) {
            val removals =
                card.abilityRemovals.mapNotNull { removal ->
                    val all = removal.scope == AbilityRemoval.Scope.All
                    if (!all && removal.removedAbilityGrpIds.isEmpty()) return@mapNotNull null
                    EffectTracker.RemovalEntry(
                        timestamp = removal.timestamp,
                        staticId = removal.staticId,
                        removedAbilityGrpIds = removal.removedAbilityGrpIds.takeUnless { all },
                        sourceForgeCardId = removal.sourceForgeCardId,
                    )
                }
            val doors = card.roomState?.locked.orEmpty()
            if (removals.isNotEmpty() || doors.isNotEmpty()) {
                entries[identities.getOrAlloc(card.forgeCardId).value] = removals +
                    doors.map { (door, ids) ->
                        EffectTracker.RemovalEntry(0L, 0L, ids, card.forgeCardId, door)
                    }
            }
        }
        return entries
    }

    /**
     * Keep the installed grant in the effect tracker and the annotation store, but only
     * omit it while the same removal that hides the object slot applies.
     * Keyword counters have their own persistent row and lifecycle.
     */
    private fun suppressedGrantIds(
        annotations: List<AnnotationInfo>,
        keywords: List<EffectTracker.TrackedKeywordEffect>,
        abilities: List<EffectTracker.TrackedGrantedAbility>,
        cardsByIid: Map<Int, CardSnapshot>,
    ): Set<Int> {
        val hiddenKeywords =
            keywords.filter { grant ->
                grant.counterType == 0 &&
                    cardsByIid[grant.cardInstanceId]?.suppressesKeywordGrant(grant.fingerprint.timestamp, grant.keyword) == true
            }
        val hiddenAbilities =
            abilities.filter { grant ->
                cardsByIid[grant.cardInstanceId]?.suppressesAbilityGrant(grant) == true
            }
        val hiddenEffects = hiddenKeywords.mapTo(mutableSetOf()) { it.syntheticId } + hiddenAbilities.map { it.syntheticId }
        if (hiddenEffects.isEmpty()) return emptySet()
        // protocol: AddAbility.unique-ability-slot
        return annotations
            .filter { row ->
                AnnotationType.AddAbility_af5a in row.typeList &&
                    row.detailsList.any { it.key == DetailKeys.EFFECT_ID && it.valueInt32List.any(hiddenEffects::contains) }
            }.mapTo(mutableSetOf()) { it.id }
    }

    private fun keywordEntries(
        facts: EffectProjectionFacts,
        earthbend: EarthbendTracker,
        identities: leyline.game.state.InstanceIdRegistry.Planner,
    ): Map<Int, List<EffectTracker.KeywordEntry>> {
        val instanceIds = linkedMapOf<ForgeCardId, Int>()
        val entriesByInstance = linkedMapOf<Int, MutableList<EffectTracker.KeywordEntry>>()
        for (entry in facts.keywordEntries) {
            val instanceId = instanceIds.getOrPut(entry.forgeCardId) { identities.getOrAlloc(entry.forgeCardId).value }
            if (
                entry.keyword == "Haste" &&
                earthbend.isEarthbendHasteKeyword(
                    entry.forgeCardId,
                    entry.timestamp,
                    entry.staticId,
                )
            ) {
                continue
            }
            entriesByInstance
                .getOrPut(instanceId) { mutableListOf() }
                .add(
                    EffectTracker.KeywordEntry(
                        timestamp = entry.timestamp,
                        staticId = entry.staticId,
                        keyword = entry.keyword,
                        affectorForgeCardId = entry.affectorForgeCardId,
                        abilityGrpId = entry.abilityGrpId,
                        counterType = entry.counterType,
                        dynamic = entry.dynamic,
                    ),
                )
        }
        return entriesByInstance.mapValues { (_, entries) -> entries.toList() }
    }

    private fun grantedAbilityEntries(
        facts: EffectProjectionFacts,
        identities: leyline.game.state.InstanceIdRegistry.Planner,
    ): Map<Int, List<EffectTracker.GrantedAbilityEntry>> {
        val entriesByInstance = linkedMapOf<Int, MutableList<EffectTracker.GrantedAbilityEntry>>()
        for (entry in facts.grantedAbilityEntries) {
            val instanceId = identities.getOrAlloc(entry.forgeCardId).value
            entriesByInstance
                .getOrPut(instanceId) { mutableListOf() }
                .add(
                    EffectTracker.GrantedAbilityEntry(
                        timestamp = entry.timestamp,
                        staticId = entry.staticId,
                        abilityGrpId = entry.abilityGrpId,
                        uniqueAbilityId = entry.uniqueAbilityId,
                        sourceForgeCardId = entry.sourceForgeCardId,
                        originalForgeCardId = entry.originalForgeCardId,
                        isMana = entry.isMana,
                    ),
                )
        }
        return entriesByInstance.mapValues { (_, entries) -> entries.toList() }
    }

    private fun stackTransferDeletedIds(transferResult: TransferResult): List<Int> =
        (
            transferResult.transfers
                .filter { it.srcZoneId == ZoneIds.STACK && it.destZoneId != ZoneIds.BATTLEFIELD }
                .filter { transfer ->
                    transfer.origId != transfer.newId ||
                        transferResult.patchedObjects.none {
                            it.instanceId == transfer.newId && it.zoneId == transfer.destZoneId
                        }
                }.map { it.origId }
        )

    /**
     * Build a Diff [GameStateMessage] by snap-vs-snap field comparison.
     *
     * Ordering-sensitive history comes from the compiler-supplied prior state.
     * The result remains private to that tentative compilation.
     *
     * `prev == null` → returns the Full GSM built from `cur` (first bundle, post-handshake).
     * Otherwise emits only zones/objects whose CardSnapshot/ZoneSnapshot field-equality
     * differs between `prev` and `cur`. Player/turn/annotation/persistent-annotation
     * lists are taken from the freshly-built current full GSM (current-bundle events
     * already applied).
     */

    /** Internal mapper stage owned by [StateProjectionCompiler]. */
    internal fun buildDraft(
        input: StateFrameInput,
        environment: StateProjectionEnvironment,
        priorProjection: ProjectionState,
        editor: ProjectionState.Editor,
        actions: ActionsAvailableReq? = null,
    ): Draft =
        buildDiffInternal(
            prev = input.previousSnapshot,
            cur = input.snapshot,
            events = input.events,
            promptFacts = input.promptFacts,
            effectFacts = input.effectFacts,
            mechanicSourceFacts = input.mechanicSourceFacts,
            abilityExhaustionFacts = input.abilityExhaustionFacts,
            persistentFeedFacts = input.persistentFeedFacts,
            gameStateId = input.gameStateId,
            matchId = input.snapshot.matchId,
            environment = environment,
            actions = actions,
            updateType = input.updateType,
            viewingSeatId = input.viewingSeatId,
            revealForSeat = input.revealForSeat,
            editor = editor,
            priorProjection = priorProjection,
        )

    /** Plans causal projection lifecycle once without applying a viewer visibility baseline. */
    internal fun planSharedDraft(
        input: StateFrameInput,
        environment: StateProjectionEnvironment,
        editor: ProjectionState.Editor,
    ): Draft =
        buildFromSnapshotInternal(
            rawSnap = input.snapshot,
            gameStateId = input.gameStateId,
            matchId = input.snapshot.matchId,
            environment = environment,
            updateType = input.updateType,
            viewingSeatId = 0,
            revealForSeat = input.revealForSeat,
            prev = input.previousSnapshot,
            events = input.events,
            promptFacts = input.promptFacts,
            persistentFeedFacts = input.persistentFeedFacts,
            effectFacts = input.effectFacts,
            mechanicSourceFacts = input.mechanicSourceFacts,
            abilityExhaustionFacts = input.abilityExhaustionFacts,
            editor = editor,
            combatViewerSeatId = input.viewingSeatId,
        )

    /** Renders one viewer from an already planned shared lifecycle draft. */
    internal fun renderViewerDraft(
        shared: Draft,
        input: StateFrameInput,
        environment: StateProjectionEnvironment,
        priorProjection: ProjectionState,
        editor: ProjectionState.Editor,
        actions: ActionsAvailableReq? = null,
        includePrivateObjects: Boolean = true,
    ): Draft =
        buildDiffInternal(
            prev = input.previousSnapshot,
            cur = input.snapshot,
            events = input.events,
            promptFacts = input.promptFacts,
            effectFacts = input.effectFacts,
            mechanicSourceFacts = input.mechanicSourceFacts,
            abilityExhaustionFacts = input.abilityExhaustionFacts,
            persistentFeedFacts = input.persistentFeedFacts,
            gameStateId = input.gameStateId,
            matchId = input.snapshot.matchId,
            environment = environment,
            actions = actions,
            updateType = input.updateType,
            viewingSeatId = input.viewingSeatId,
            revealForSeat = input.revealForSeat,
            editor = editor,
            priorProjection = priorProjection,
            sharedDraft = shared,
            includePrivateObjects = includePrivateObjects,
        )

    internal fun renderViewerFullState(
        shared: Draft,
        viewingSeatId: Int,
        actions: ActionsAvailableReq?,
        includePrivateObjects: Boolean,
    ): GameStateMessage = shared.forViewer(viewingSeatId, includePrivateObjects, actions).gsm

    @Suppress("LongMethod", "CyclomaticComplexMethod", "LongParameterList")
    private fun buildDiffInternal(
        prev: GsmSnapshot?,
        cur: GsmSnapshot,
        events: FrameEventLog,
        promptFacts: PromptProjectionFacts,
        effectFacts: EffectProjectionFacts,
        mechanicSourceFacts: MechanicSourceFacts,
        abilityExhaustionFacts: AbilityExhaustionFacts,
        persistentFeedFacts: PersistentFeedFacts,
        gameStateId: Int,
        matchId: String,
        environment: StateProjectionEnvironment,
        actions: ActionsAvailableReq? = null,
        updateType: GameStateUpdate = GameStateUpdate.SendAndRecord,
        viewingSeatId: Int = 0,
        revealForSeat: Int? = null,
        editor: ProjectionState.Editor,
        priorProjection: ProjectionState,
        sharedDraft: Draft? = null,
        includePrivateObjects: Boolean = true,
    ): Draft {
        if (prev == null) {
            // First bundle — Full GSM with one complete transition.
            return sharedDraft?.forViewer(viewingSeatId, includePrivateObjects, actions) ?: buildFromSnapshotInternal(
                rawSnap = cur,
                gameStateId = gameStateId,
                matchId = matchId,
                environment = environment,
                actions = actions,
                updateType = updateType,
                viewingSeatId = viewingSeatId,
                revealForSeat = revealForSeat,
                editor = editor,
                prev = null,
                events = events,
                promptFacts = promptFacts,
                persistentFeedFacts = persistentFeedFacts,
                effectFacts = effectFacts,
                mechanicSourceFacts = mechanicSourceFacts,
                abilityExhaustionFacts = abilityExhaustionFacts,
            )
        }

        // Library reveal forces a Full GSM. Library cards don't move zones or
        // change CardSnapshot fields when a search reveals them, so the diff
        // filter (snap-vs-snap object delta + zone-moved fids) discards them
        // and the picker can't render face-up. Sending Full re-emits every
        // game object including the library, with per-object visibility set
        // to Private + viewers=[searchingSeat] so only the searcher sees the
        // contents (matches the protocol shape Arena uses for cycling /
        // tutor searches).
        if (revealForSeat != null) {
            return sharedDraft?.forViewer(viewingSeatId, includePrivateObjects, actions) ?: buildFromSnapshotInternal(
                rawSnap = cur,
                gameStateId = gameStateId,
                matchId = matchId,
                environment = environment,
                actions = actions,
                updateType = updateType,
                viewingSeatId = viewingSeatId,
                revealForSeat = revealForSeat,
                editor = editor,
                prev = prev,
                events = events,
                promptFacts = promptFacts,
                persistentFeedFacts = persistentFeedFacts,
                effectFacts = effectFacts,
                mechanicSourceFacts = mechanicSourceFacts,
                abilityExhaustionFacts = abilityExhaustionFacts,
            )
        }

        // Build current full GSM (viewingSeatId=0 to include all objects for accurate diff).
        val fullResult =
            sharedDraft ?: buildFromSnapshotInternal(
                rawSnap = cur,
                gameStateId = gameStateId,
                matchId = matchId,
                environment = environment,
                revealForSeat = revealForSeat,
                editor = editor,
                prev = prev,
                events = events,
                promptFacts = promptFacts,
                persistentFeedFacts = persistentFeedFacts,
                effectFacts = effectFacts,
                mechanicSourceFacts = mechanicSourceFacts,
                abilityExhaustionFacts = abilityExhaustionFacts,
            )
        val currentCompanionIds = companionIds(fullResult.gsm)
        val previousCompanionIds =
            LinkedFaceCompanionProjector.instanceIds(
                prev,
                editor,
                viewingSeatId,
                parentIidLookup = priorProjection.identities.keyToInstanceId::get,
            )
        val previousTransientTransferObjectIds = priorProjection.transientTransferObjectIds.map { it.value }

        val reidentifiedFids = reidentifiedCards(fullResult, priorProjection)
        val inputs = DiffInputs(prev, fullResult, editor, viewingSeatId, promptFacts.activeReveal, reidentifiedFids)
        val changedZones = inputs.changedZones()

        val prevDisturbBackSourceFids = projectedDisturbBackSourceFids(prev)
        val curDisturbBackSourceFids = projectedDisturbBackSourceFids(fullResult.projectionSnapshot)
        val changedInstanceIds = inputs.changedInstanceIds(prevDisturbBackSourceFids, curDisturbBackSourceFids)
        val prevInstanceIds = inputs.previousInstanceIds(prevDisturbBackSourceFids, previousCompanionIds)
        val changedObjects = inputs.changedObjects(changedInstanceIds, prevInstanceIds)
        val deletedIds =
            inputs.deletedInstanceIds(
                disturbBackSourceFids = prevDisturbBackSourceFids - curDisturbBackSourceFids,
                companionIds = previousCompanionIds - currentCompanionIds,
            ) + previousTransientTransferObjectIds

        val draft =
            Draft(
                gsm = inputs.diffMessage(changedZones, changedObjects, deletedIds, events, gameStateId, updateType, actions),
                projectionSnapshot = fullResult.projectionSnapshot,
                output = fullResult.output,
                firstAnnotationId = fullResult.firstAnnotationId,
                idResolver = fullResult.idResolver,
                objectRefreshInstanceIds = fullResult.objectRefreshInstanceIds,
            )
        return draft.forViewer(viewingSeatId, includePrivateObjects, actions)
    }

    private fun companionIds(gsm: GameStateMessage): Set<Int> =
        gsm.gameObjectsList
            .filter { LinkedFaceCompanionProjector.isCompanionType(it.type) }
            .mapTo(mutableSetOf()) { it.instanceId }

    /** Instance ids tracked in the prev snapshot, to detect truly new objects like RevealedCard proxies. */
    private fun DiffInputs.previousInstanceIds(
        disturbBackSourceFids: Set<ForgeCardId>,
        companionIds: Set<Int>,
    ): Set<Int> =
        prev.objects.keys
            .map { editor.identities.getOrAlloc(it).value }
            .toSet() +
            disturbBackInstanceIds(disturbBackSourceFids, editor.identities) +
            companionIds

    private fun reidentifiedCards(
        fullResult: Draft,
        priorProjection: ProjectionState,
    ): Set<ForgeCardId> =
        fullResult.projectionSnapshot.objects.keys
            .asSequence()
            .filter { fid ->
                val priorIid = priorProjection.identities.keyToInstanceId[fid]
                priorIid != null && priorIid != fullResult.idResolver.cardIid(fid)
            }.toSet()

    private fun DiffInputs.changedZones(): List<ZoneInfo> {
        // Snap-vs-snap zone delta: any zone whose snapshot field-equality differs.
        val changedZoneIds =
            projectedCur.zones.keys
                .asSequence()
                .filter { id ->
                    prev.zones[id] != projectedCur.zones[id] ||
                        projectedCur.zones[id]?.contents?.any { it in reidentifiedFids } == true
                }.toSet()
        // Protocol-only zones not tracked in GsmSnapshot must always be included when non-empty:
        //   - Limbo (id=30): grows monotonically; always send when it has content.
        //   - REVEALED_P1/P2 (id=18/19): synthesized by applyRevealProxies during active reveal.
        //   - Hand zone of revealed seat: visibility flipped to Public by buildFromSnapshot but
        //     ZoneSnapshot still records Private, so snap equality check misses the change.
        val opponentRevealedHandZoneId: Int? =
            activeReveal
                ?.reveal
                ?.ownerSeatId
                ?.value
                ?.let { ZoneIds.handOf(it) }
        val hasStackRetirement = fullResult.output.diffDeletedInstanceIds.isNotEmpty()
        // Ability membership is projected from stack entries, outside ZoneSnapshot.contents.
        val hasStackChanges = prev.stack != projectedCur.stack || hasStackRetirement
        return current.zonesList
            .filter { zone ->
                zone.zoneId in changedZoneIds ||
                    (zone.zoneId == ZoneIds.STACK && hasStackChanges) ||
                    (zone.zoneId == ZoneIds.PENDING && prev.stack.pending != projectedCur.stack.pending) ||
                    (
                        zone.zoneId == ZoneIds.LIMBO &&
                            (
                                zone.objectInstanceIdsCount > 0 ||
                                    fullResult.output.holderBatch.removed
                                        .isNotEmpty()
                            )
                    ) ||
                    zone.zoneId in ZoneIds.revealed ||
                    (opponentRevealedHandZoneId != null && zone.zoneId == opponentRevealedHandZoneId)
            }.map { zone ->
                redactOpponentSideboardZone(zone, opponentSideboardZones)
            }
    }

    private fun DiffInputs.changedInstanceIds(
        prevDisturbBackSourceFids: Set<ForgeCardId>,
        curDisturbBackSourceFids: Set<ForgeCardId>,
    ): Set<Int> {
        // Snap-vs-snap object delta: any card whose CardSnapshot field-equality differs.
        // Plus opponent-hand filter + active-reveal exception preserved.
        val cardSnapshotChangedFids =
            projectedCur.objects.keys
                .asSequence()
                .filter { fid -> prev.objects[fid] != projectedCur.objects[fid] }
                .toSet()

        // Cards whose zone changed (CardSnapshot doesn't carry zoneId; ZoneSnapshot.contents does).
        val prevZoneOf: Map<ForgeCardId, Int> =
            prev.zones.values
                .flatMap { z -> z.contents.map { it to z.id } }
                .toMap()
        val curZoneOf: Map<ForgeCardId, Int> =
            projectedCur.zones.values
                .flatMap { z -> z.contents.map { it to z.id } }
                .toMap()
        val zoneMovedFids =
            (prevZoneOf.keys + curZoneOf.keys)
                .asSequence()
                .filter { fid -> prevZoneOf[fid] != curZoneOf[fid] }
                .toSet()

        val changedFids = cardSnapshotChangedFids + zoneMovedFids + reidentifiedFids
        val currentParentIds =
            changedFids.mapTo(mutableSetOf()) { fid ->
                fullResult.idResolver.cardIid(fid).value
            }
        val changedCompanionIds =
            current.gameObjectsList
                .filter { LinkedFaceCompanionProjector.isCompanionType(it.type) && it.parentId in currentParentIds }
                .mapTo(mutableSetOf()) { it.instanceId }
        val changedDisturbBackIds =
            disturbBackInstanceIds(
                changedFids.filter { it in prevDisturbBackSourceFids || it in curDisturbBackSourceFids },
                editor.identities,
            )
        return changedFids.map { editor.identities.getOrAlloc(it).value }.toSet() +
            changedDisturbBackIds +
            changedCompanionIds +
            fullResult.objectRefreshInstanceIds
    }

    @Suppress("ComplexCondition")
    private fun DiffInputs.changedObjects(
        changedInstanceIds: Set<Int>,
        prevInstanceIds: Set<Int>,
    ): List<GameObjectInfo> =
        current.gameObjectsList.filter { obj ->
            // Always include new objects absent from prev (e.g. RevealedCard proxies synthesized mid-diff).
            if (obj.instanceId !in prevInstanceIds) {
                // Opponent hand objects require a current viewer permission or active public reveal.
                if (obj.zoneId in opponentHandZones) {
                    return@filter obj.type == GameObjectType.RevealedCard ||
                        (hasActiveReveal && obj.visibility == Visibility.Public) ||
                        (obj.visibility == Visibility.Private && viewingSeatId in obj.viewersList)
                }
                if (obj.zoneId in opponentSideboardZones) return@filter false
                return@filter true
            }
            if (obj.instanceId !in changedInstanceIds) {
                // During active reveal, always include opponent hand cards (visibility changed outside CardSnapshot)
                if (hasActiveReveal &&
                    obj.zoneId in opponentHandZones &&
                    (
                        obj.type == GameObjectType.RevealedCard ||
                            obj.visibility == Visibility.Public ||
                            (obj.visibility == Visibility.Private && viewingSeatId in obj.viewersList)
                    )
                ) {
                    return@filter true
                }
                return@filter false
            }
            if (obj.zoneId in opponentHandZones) {
                if (obj.type == GameObjectType.RevealedCard ||
                    (hasActiveReveal && obj.visibility == Visibility.Public) ||
                    (obj.visibility == Visibility.Private && viewingSeatId in obj.viewersList)
                ) {
                    // fall through
                } else {
                    return@filter false
                }
            }
            if (obj.zoneId in opponentSideboardZones) return@filter false
            true
        }

    /**
     * In prev.objects but not in cur.objects, minus IDs still tracked
     * in cur zone listings (limbo-retired IDs that still appear in zone contents).
     */
    private fun DiffInputs.deletedInstanceIds(
        disturbBackSourceFids: Set<ForgeCardId>,
        companionIds: Set<Int>,
    ): List<Int> {
        val currentObjIds = current.gameObjectsList.map { it.instanceId }.toSet()
        val currentZoneTrackedIds = current.zonesList.flatMap { it.objectInstanceIdsList }.toSet()
        val deletedDisturbBackIds = disturbBackInstanceIds(disturbBackSourceFids, editor.identities)
        return (
            (prev.objects.keys - projectedCur.objects.keys).map { editor.identities.getOrAlloc(it).value } +
                deletedDisturbBackIds +
                companionIds
        ).filter { it !in currentObjIds && it !in currentZoneTrackedIds }
    }

    @Suppress("LongParameterList")
    private fun DiffInputs.diffMessage(
        changedZones: List<ZoneInfo>,
        changedObjects: List<GameObjectInfo>,
        deletedIds: List<Int>,
        events: FrameEventLog,
        gameStateId: Int,
        updateType: GameStateUpdate,
        actions: ActionsAvailableReq?,
    ): GameStateMessage {
        val builder =
            GameStateMessage
                .newBuilder()
                .setType(GameStateType.Diff)
                .setGameStateId(gameStateId)
                .addAllZones(changedZones.sortedBy { it.zoneId })
                .addAllGameObjects(changedObjects)
                .addAllAnnotations(current.annotationsList)
                // Emit new and in-place-updated persistent annotations. The client
                // accumulates unchanged rows by id and removes them through the
                // deletion list. Baseline is cur's state at frame entry.
                .addAllPersistentAnnotations(
                    current.persistentAnnotationsList.filter { annotation ->
                        fullResult.output.priorPersistentAnnotations[annotation.id] != annotation
                    },
                )
                // Drain THIS frame's deletions directly from the just-computed batch.
                // Use this frame's batch so deletion cannot lag the value transition.
                .addAllDiffDeletedPersistentAnnotationIds(fullResult.output.persistentBatch.deletedIds)
                .addAllTimers(PlayerMapper.buildTimers(current.playersList.map { it.systemSeatNumber }))
                .setUpdate(updateType)

        if (turnInfoNeeded()) builder.setTurnInfo(current.turnInfo)
        if (playersNeeded(events)) builder.addAllPlayers(current.playersList)
        if (projectedCur.seats.any { seat -> prev.seats.find { it.seatId == seat.seatId }?.eliminated != seat.eliminated }) {
            builder.addAllTeams(current.teamsList)
        }

        val allDeletedIds = allDeletedInstanceIds(deletedIds)
        if (allDeletedIds.isNotEmpty()) {
            builder.addAllDiffDeletedInstanceIds(allDeletedIds)
        }

        // Embed stripped actions + set pendingMessageCount when AAR follows
        if (actions != null) builder.embedActions(actions, current.turnInfo.priorityPlayer)
        return builder.build()
    }

    private fun DiffInputs.turnInfoNeeded(): Boolean {
        val previousTurnInfo = GsmFrame.Companion.from(prev).turnInfo()
        return current.turnInfo != previousTurnInfo ||
            current.annotationsList.any { ann ->
                AnnotationType.PhaseOrStepModified in ann.typeList ||
                    AnnotationType.ResolutionStart in ann.typeList ||
                    AnnotationType.ResolutionComplete in ann.typeList
            }
    }

    private fun DiffInputs.playersNeeded(events: FrameEventLog): Boolean {
        val previousPlayers = prev.seats.map { PlayerMapper.buildFromSnapshot(prev, it.seatId.value) }
        val playerPayloadNeeded =
            events.events.any { it is GameEvent.ManaAbilityActivated } ||
                current.annotationsList.any { ann ->
                    AnnotationType.ModifiedLife in ann.typeList || AnnotationType.LossOfGame_af5a in ann.typeList
                }
        return current.playersList != previousPlayers || playerPayloadNeeded
    }

    private fun DiffInputs.allDeletedInstanceIds(deletedIds: List<Int>): List<Int> {
        // Fold TriggerHolder gameObjects retired this GSM into the delete list.
        // The batch is compute metadata; the transition already contains its next state.
        val holderDeletions = fullResult.output.holderBatch.removed
        return (
            deletedIds +
                holderDeletions +
                fullResult.output.diffDeletedInstanceIds.map { it.value } +
                fullResult.output.openingHandAbilityDeletedInstanceIds.map { it.value }
        ).distinct()
    }

    private fun GameStateMessage.Builder.embedActions(
        actions: ActionsAvailableReq,
        activeSeat: Int,
    ) {
        setPendingMessageCount(1)
        for (action in actions.actionsList) {
            addActions(
                ActionInfo
                    .newBuilder()
                    .setSeatId(activeSeat)
                    .setAction(ActionMapper.stripActionForGsm(action)),
            )
        }
    }

    private fun Draft.forViewer(
        viewingSeatId: Int,
        includePrivateObjects: Boolean,
        actions: ActionsAvailableReq? = null,
    ): Draft {
        val projectedBuilder =
            if (viewingSeatId == 0 && includePrivateObjects) {
                gsm.toBuilder().clearActions()
            } else {
                val opponentSideboardZones = if (viewingSeatId > 0) ZoneIds.sideboards - ZoneIds.sideboardOf(viewingSeatId) else emptySet()
                val visibleObjects =
                    gsm.gameObjectsList
                        .map { obj ->
                            if (obj.visibility == Visibility.Private &&
                                obj.isFacedown &&
                                (!includePrivateObjects || viewingSeatId !in obj.viewersList)
                            ) {
                                val facade =
                                    if (obj.zoneId == ZoneIds.EXILE) {
                                        ZoneMapper
                                            .hiddenCardObject(obj.instanceId, obj.zoneId, SeatId(obj.ownerSeatId))
                                            .toBuilder()
                                            .setControllerSeatId(obj.controllerSeatId)
                                            .addAllViewers(obj.viewersList)
                                    } else {
                                        obj.toBuilder()
                                    }
                                facade
                                    .setVisibility(Visibility.Public)
                                    .setGrpId(3)
                                    .setOverlayGrpId(3)
                                    .setIsFacedown(true)
                                    .build()
                            } else {
                                obj
                            }
                        }.filter { obj ->
                            obj.visibility != Visibility.Private || includePrivateObjects && viewingSeatId in obj.viewersList
                        }
                gsm
                    .toBuilder()
                    .clearZones()
                    .addAllZones(
                        gsm.zonesList.map { zone ->
                            if (!includePrivateObjects && zone.visibility == Visibility.Private) {
                                zone.toBuilder().clearObjectInstanceIds().build()
                            } else {
                                if (zone.type == ZoneType.Revealed) {
                                    val hiddenIds =
                                        gsm.gameObjectsList
                                            .filter {
                                                it.visibility == Visibility.Private &&
                                                    (!includePrivateObjects || viewingSeatId !in it.viewersList)
                                            }.mapTo(mutableSetOf()) { it.instanceId }
                                    zone
                                        .toBuilder()
                                        .clearObjectInstanceIds()
                                        .addAllObjectInstanceIds(zone.objectInstanceIdsList.filterNot { it in hiddenIds })
                                        .build()
                                } else {
                                    redactOpponentSideboardZone(zone, opponentSideboardZones)
                                }
                            }
                        },
                    ).clearGameObjects()
                    .addAllGameObjects(visibleObjects)
                    .clearActions()
            }
        if (actions != null) {
            val actionSeat = viewingSeatId.takeIf { it != 0 } ?: gsm.turnInfo.priorityPlayer
            actions.actionsList.forEach { action ->
                projectedBuilder.addActions(
                    ActionInfo
                        .newBuilder()
                        .setSeatId(actionSeat)
                        .setAction(ActionMapper.stripActionForGsm(action)),
                )
            }
        }
        return copy(gsm = projectedBuilder.build())
    }

    private fun redactOpponentSideboardZone(
        zone: ZoneInfo,
        opponentSideboardZones: Set<Int>,
    ): ZoneInfo {
        if (zone.zoneId !in opponentSideboardZones) return zone
        return zone.toBuilder().clearObjectInstanceIds().build()
    }

    /**
     * Resolve the correct updateType for a game state message.
     * - SendAndRecord: state change the client must persist (zone transfers, actions)
     * - SendHiFi: transient update (phase echoes, state refreshes)
     *
     * Note: protocol uses SendAndRecord for ALL zone-transfer diffs, regardless
     * of whose turn it is. This heuristic (acting == viewing) is an approximation
     * used by postAction. Playback frames start as SendHiFi; BundleBuilder promotes
     * persistent type changes to SendAndRecord so clients refresh battlefield layout.
     */
    fun resolveUpdateType(
        snap: GsmSnapshot,
        viewingSeatId: Int,
    ): GameStateUpdate {
        val actingSeat = snap.phase.priorityPlayer?.value ?: snap.phase.activePlayer.value
        return if (actingSeat == viewingSeatId) {
            GameStateUpdate.SendAndRecord
        } else {
            GameStateUpdate.SendHiFi
        }
    }

    /** Assemble the final GameStateMessage proto from computed components. */
    @Suppress("LongParameterList")
    private fun assembleGsm(
        gameStateId: Int,
        gameInfo: GameInfo,
        frame: GsmFrame,
        transferResult: TransferResult,
        remaining: AnnotationPipeline.RemainingAnnotationsResult,
        combatResult: CombatAnnotationResult,
        teams: List<TeamInfo>,
        players: List<PlayerInfo>,
        updateType: GameStateUpdate,
        actions: ActionsAvailableReq?,
        prioritySeat: Int,
    ): GameStateMessage {
        val stepAfterDamage =
            if (combatResult.damageStep == Step.FirstStrikeDamage_a2cb) Step.CombatDamage_a2cb else Step.EndCombat_a2cb
        val effectiveTurnInfo =
            if (combatResult.hasCombatDamage) {
                frame
                    .turnInfo()
                    .toBuilder()
                    .setPhase(Phase.Combat_a549)
                    .setStep(combatResult.damageStep)
                    .setNextPhase(Phase.Combat_a549)
                    .setNextStep(stepAfterDamage)
            } else {
                frame.turnInfo().toBuilder()
            }

        val builder =
            GameStateMessage
                .newBuilder()
                .setType(GameStateType.Full)
                .setGameStateId(gameStateId)
                .setGameInfo(gameInfo)
                .addAllTeams(teams)
                .setTurnInfo(effectiveTurnInfo)
                .addAllPlayers(players)
                .addAllZones(transferResult.patchedZones.sortedBy { it.zoneId }.map(ZoneMapper::clientOrderedZone))
                .addAllGameObjects(transferResult.patchedObjects)
                .addAllAnnotations(remaining.transient)
                .addAllPersistentAnnotations(remaining.persistent)
                .addAllTimers(PlayerMapper.buildTimers(players.map { it.systemSeatNumber }))
                .setUpdate(updateType)

        if (actions != null) {
            for (action in actions.actionsList) {
                builder.addActions(
                    ActionInfo
                        .newBuilder()
                        .setSeatId(prioritySeat)
                        .setAction(ActionMapper.stripActionForGsm(action)),
                )
            }
        }
        return builder.build()
    }

    private fun projectedDisturbBackSourceFids(snap: GsmSnapshot): Set<ForgeCardId> {
        val playerZoneFids =
            disturbBackPlayerZoneIds
                .asSequence()
                .flatMap { zoneId ->
                    snap.zones[zoneId]
                        ?.contents
                        .orEmpty()
                        .asSequence()
                }

        return playerZoneFids
            .filter { fid ->
                val cardSnap = snap.objects[fid] ?: return@filter false
                cardSnap.othersideGrpId != 0 &&
                    snap.boundCards[fid]?.altCost(KeywordAbilityIds.DISTURB) != null
            }.toSet()
    }

    private fun disturbBackInstanceIds(
        sourceFids: Iterable<ForgeCardId>,
        identities: leyline.game.state.InstanceIdRegistry.Planner,
    ): Set<Int> =
        sourceFids
            .mapTo(mutableSetOf()) { fid ->
                identities.getOrAlloc(FrameIdResolver.disturbBackForgeId(fid)).value
            }

    private fun TransferResult.withDecayedCleanupAffectors(
        events: List<GameEvent>,
        snap: GsmSnapshot,
        references: ProjectionCardReferences,
        frameIds: FrameIdResolver,
    ): TransferResult {
        val cleanupAbilityIids =
            events
                .filterIsInstance<GameEvent.SpellResolved>()
                .filter { it.isTrigger && it.abilityGrpId != 0 }
                .mapNotNull { ev ->
                    val cleanupGrpId =
                        PersistentFeedBuilder.decayedCleanupGrpIdForSource(ev.cardId, snap, references, this)
                            ?: return@mapNotNull null
                    if (ev.abilityGrpId != cleanupGrpId) return@mapNotNull null
                    ev.cardId to AnnotationContext.stackAbilityIid(ev.abilityForgeId, ev.cardId, frameIds)
                }.toMap()
        if (cleanupAbilityIids.isEmpty()) return this
        val patchedTransfers =
            transfers.map { transfer ->
                val affector = transfer.forgeCardId?.let { cleanupAbilityIids[it] } ?: return@map transfer
                if (transfer.affectorId != 0) return@map transfer
                val category =
                    if (transfer.srcZoneId == ZoneIds.BATTLEFIELD && transfer.destZoneId in graveyardZoneIds) {
                        TransferCategory.Sacrifice
                    } else {
                        transfer.category
                    }
                transfer.copy(category = category, affectorId = affector)
            }
        return copy(transfers = patchedTransfers)
    }

    /**
     * Resolution events are authoritative when Forge's stack snapshot still
     * carries the resolved ability for the current frame. Remove those stale
     * projections before diffing; [ProjectionOutput.diffDeletedInstanceIds]
     * retires their client identity without placing abilities in Limbo.
     */
    private fun TransferResult.withoutStackAbilities(resolvedIids: Set<Int>): TransferResult {
        if (resolvedIids.isEmpty()) return this
        val updatedObjects = patchedObjects.filterNot { it.instanceId in resolvedIids }
        val updatedZones =
            patchedZones.map { zone ->
                if (zone.zoneId != ZoneIds.STACK && zone.zoneId != ZoneIds.LIMBO) {
                    zone
                } else {
                    zone
                        .toBuilder()
                        .clearObjectInstanceIds()
                        .addAllObjectInstanceIds(zone.objectInstanceIdsList.filterNot { it in resolvedIids })
                        .build()
                }
            }
        return copy(
            patchedObjects = updatedObjects,
            patchedZones = updatedZones,
            lifecycle = lifecycle.copy(retiredIds = lifecycle.retiredIds.filterNot { it in resolvedIids }),
        )
    }

    private fun TransferResult.withDelayedTriggerHolders(
        holderBatch: HolderBatch,
        postDiffActiveIids: Set<Int>,
        effects: SyntheticEffectProjection.Planner,
    ): TransferResult {
        if (holderBatch.added.isEmpty() && holderBatch.removed.isEmpty() && postDiffActiveIids.isEmpty()) return this

        val patchedZones = this.patchedZones.toMutableList()
        val patchedObjects = this.patchedObjects.toMutableList()
        val existingLimbo = patchedZones.find { it.zoneId == ZoneIds.LIMBO }
        val limboBuilder =
            existingLimbo?.toBuilder() ?: ZoneInfo.newBuilder().setZoneId(ZoneIds.LIMBO).setType(ZoneType.Limbo)
        if (existingLimbo != null) patchedZones.removeIf { it.zoneId == ZoneIds.LIMBO }

        val limboIids = limboBuilder.objectInstanceIdsList.toMutableSet()
        limboIids.removeAll(holderBatch.removed.toSet())
        limboIids.addAll(postDiffActiveIids)
        limboBuilder.clearObjectInstanceIds()
        for (iid in limboIids) limboBuilder.addObjectInstanceIds(iid)

        for (holder in holderBatch.added) {
            patchedObjects.add(
                ObjectMapper.buildTriggerHolderObject(
                    instanceId = holder.iid,
                    ownerSeatId = holder.ownerSeat,
                    objectSourceGrpId = holder.objectSourceGrpId,
                    parentInstanceId = holder.parentIid,
                    uniqueAbilityGrpId = holder.cleanupGrpId,
                    uniqueAbilityId = effects.effects.nextEffectId(),
                ),
            )
        }
        patchedZones.add(limboBuilder.build())
        return copy(patchedZones = patchedZones, patchedObjects = patchedObjects)
    }

    private val graveyardZoneIds = ZoneIds.graveyards

    private fun updateDecayedCleanupSources(
        events: List<GameEvent>,
        snap: GsmSnapshot,
        references: ProjectionCardReferences,
        transferResult: TransferResult,
        annotationJournal: AnnotationProjectionState.Planner,
    ): Set<ForgeCardId> {
        val visibleThisGsm = annotationJournal.activeDecayedCleanupSources().toMutableSet()
        val addedThisGsm = linkedSetOf<ForgeCardId>()
        for (ev in events) {
            if (ev is GameEvent.SpellResolved) {
                val cleanupGrpId =
                    PersistentFeedBuilder.decayedCleanupGrpIdForSource(ev.cardId, snap, references, transferResult)
                val abilityGrpId =
                    ev.abilityGrpId.takeIf { it != 0 }
                        ?: (snap.boundCards[ev.cardId]?.snapshot?.grpId ?: 0)
                if (ev.isTrigger && cleanupGrpId != null && abilityGrpId == KeywordAbilityIds.DECAYED) {
                    annotationJournal.recordDecayedCleanupSource(ev.cardId)
                    visibleThisGsm.add(ev.cardId)
                    addedThisGsm.add(ev.cardId)
                }
            } else if (ev is GameEvent.SpellCast) {
                val cleanupGrpId =
                    PersistentFeedBuilder.decayedCleanupGrpIdForSource(ev.cardId, snap, references, transferResult)
                val abilityGrpId =
                    ev.abilityGrpId.takeIf { it != 0 }
                        ?: (snap.boundCards[ev.cardId]?.snapshot?.grpId ?: 0)
                if (ev.isTrigger && cleanupGrpId != null && abilityGrpId == cleanupGrpId) {
                    annotationJournal.clearDecayedCleanupSource(ev.cardId)
                    if (ev.cardId !in addedThisGsm) visibleThisGsm.remove(ev.cardId)
                }
            } else if (ev is GameEvent.CardSacrificed) {
                clearDecayedCleanupSource(ev.cardId, addedThisGsm, visibleThisGsm, annotationJournal)
            } else if (ev is GameEvent.CardDestroyed) {
                clearDecayedCleanupSource(ev.cardId, addedThisGsm, visibleThisGsm, annotationJournal)
            } else if (ev is GameEvent.CardBounced) {
                clearDecayedCleanupSource(ev.cardId, addedThisGsm, visibleThisGsm, annotationJournal)
            } else if (ev is GameEvent.CardExiled) {
                clearDecayedCleanupSource(ev.cardId, addedThisGsm, visibleThisGsm, annotationJournal)
            } else if (ev is GameEvent.ZoneChanged) {
                if (ev.from == leyline.game.event.Zone.Battlefield && ev.to != leyline.game.event.Zone.Battlefield) {
                    clearDecayedCleanupSource(ev.cardId, addedThisGsm, visibleThisGsm, annotationJournal)
                }
            }
        }
        return visibleThisGsm
    }

    private fun clearDecayedCleanupSource(
        sourceForgeId: ForgeCardId,
        addedThisGsm: Set<ForgeCardId>,
        visibleThisGsm: MutableSet<ForgeCardId>,
        annotationJournal: AnnotationProjectionState.Planner,
    ) {
        annotationJournal.clearDecayedCleanupSource(sourceForgeId)
        if (sourceForgeId !in addedThisGsm) visibleThisGsm.remove(sourceForgeId)
    }

    private fun delayedTriggerAffectorReplacements(
        removedHolders: List<HolderRecord>,
        snap: GsmSnapshot,
        frameIds: FrameIdResolver,
    ): Map<Int, Int> {
        val available =
            snap.stack.entries
                .filterNot { it.isSpell }
                .toMutableList()
        return buildMap {
            for (holder in removedHolders) {
                val matchIndex =
                    available.indexOfFirst { entry ->
                        if (holder.runtimeTriggerId != null) {
                            entry.runtimeTriggerId == holder.runtimeTriggerId
                        } else {
                            holder.sourceForgeCardId != null &&
                                entry.forgeCardId == holder.sourceForgeCardId &&
                                entry.grpId == holder.cleanupGrpId
                        }
                    }
                if (matchIndex < 0) continue
                val entry = available.removeAt(matchIndex)
                val abilityIid =
                    if (entry.forgeAbilityId != 0) {
                        frameIds.triggerStackAbilityIid(entry.forgeAbilityId)
                    } else {
                        frameIds.stackAbilityIid(entry.forgeCardId)
                    }
                put(holder.iid, abilityIid.value)
            }
        }
    }

    private fun delayedTriggerHoldersAwaitingLiveAbility(
        activeHolders: List<HolderRecord>,
        currentHolders: List<HolderRecord>,
        activeAnnotations: Collection<AnnotationInfo>,
        snap: GsmSnapshot,
        identities: leyline.game.state.InstanceIdRegistry.Planner,
    ): List<HolderRecord> {
        val currentIids = currentHolders.map { it.iid }.toSet()
        val battlefieldCards =
            snap.zones[ZoneIds.BATTLEFIELD]
                ?.contents
                .orEmpty()
                .toSet()
        return activeHolders.filter { holder ->
            if (holder.iid in currentIids || holder.runtimeTriggerId == null) return@filter false
            val liveAbilityPresent = snap.stack.entries.any { it.runtimeTriggerId == holder.runtimeTriggerId }
            if (liveAbilityPresent) return@filter false
            activeAnnotations
                .firstOrNull {
                    DelayedTriggerAffecteesKind.matches(it) && it.affectorId == holder.iid
                }?.affectedIdsList
                ?.mapNotNull { iid -> identities.getForgeCardId(InstanceId(iid)) }
                ?.any { it !in battlefieldCards } == true
        }
    }

    /** Whether the reveal covers every card currently in the owner's hand. */
    private fun RevealStarted.revealsWholeHand(snap: GsmSnapshot): Boolean {
        val handZone = ZoneIds.handOf(ownerSeatId)
        val hand =
            snap.zones[handZone]
                ?.contents
                ?.map { it.value }
                ?.toSet()
                .orEmpty()
        return hand.isNotEmpty() && allHandCardIds.map { it.value }.toSet() == hand
    }

    /** Classify stale reveal state without touching the prompt journal. */
    private fun detectActiveReveal(
        promptFacts: PromptProjectionFacts,
        revealProxiesEmpty: Boolean,
    ): Pair<RevealStarted?, List<PromptProjectionFacts.RevealFact>> {
        val reveal = promptFacts.activeReveal ?: return null to emptyList()
        return if (!revealProxiesEmpty && !reveal.hasPendingPrompt) {
            null to listOf(reveal)
        } else {
            reveal.reveal to emptyList()
        }
    }

    /**
     * Forge calls one controller to show a private look, and calls the individual controllers
     * when broadcasting a reveal. A callback on its own establishes only that seat's knowledge.
     * Preserve the subset when an effect privately inspects cards and then reveals some of them.
     */
    private fun recipientScopedReveals(
        events: List<GameEvent>,
        snap: GsmSnapshot,
        activeReveal: PromptProjectionFacts.RevealFact?,
    ): List<GameEvent> {
        if (snap.seats.size <= 2 || events.none { it is GameEvent.CardsRevealed }) return events
        val participants =
            snap.seats
                .filterNot { it.eliminated }
                .map { it.seatId }
                .toSet()
        val callbacks = events.filterIsInstance<GameEvent.CardsRevealed>()
        return events.flatMap { event ->
            if (event !is GameEvent.CardsRevealed || event.lookOnly) return@flatMap listOf(event)
            val (broadcast, privateCards) =
                event.cardIds.partition { card ->
                    val recipients =
                        callbacks
                            .filter { other ->
                                !other.lookOnly &&
                                    other.ownerSeatId == event.ownerSeatId &&
                                    other.sourceZone == event.sourceZone &&
                                    other.sourceCardId == event.sourceCardId &&
                                    card in other.cardIds
                            }.mapTo(mutableSetOf()) { it.viewerSeatId }
                    // A hand and a sideboard are already known to their owner, and so is a card that has
                    // reached the owner's hand.
                    if (event.sourceZone == RevealZone.SIDEBOARD ||
                        card in snap.zones[ZoneIds.handOf(event.ownerSeatId)]?.contents.orEmpty()
                    ) {
                        recipients.add(event.ownerSeatId)
                    }
                    if (event.sourceZone == RevealZone.HAND) {
                        recipients.add(event.ownerSeatId)
                        // A chooser who sees the hand through their prompt gets no separate reveal callback.
                        activeReveal?.let { (key, reveal) ->
                            if (!reveal.lookOnly && reveal.ownerSeatId == event.ownerSeatId && card in reveal.allHandCardIds) {
                                recipients.add(key.seatId)
                            }
                        }
                    }
                    // Forge skips the owner when it shows a card to the table, and shows a private look to one
                    // player. With a single opponent left the two look the same; keep that one to its recipient.
                    val others = participants - event.ownerSeatId
                    recipients.containsAll(if (others.size > 1) others else participants)
                }
            buildList {
                if (broadcast.isNotEmpty()) add(event.copy(cardIds = broadcast))
                if (privateCards.isNotEmpty()) add(event.copy(cardIds = privateCards, lookOnly = true))
            }
        }
    }

    /** Keep known companion hand views and prompt-bound reveal views visible to the opponent. */
    // Nullable `activeReveal` is intentional: the function has two branches —
    // synthesize proxies when non-null, cleanup-and-clear when null.
    @Suppress("CanBeNonNullable")
    private fun privateLookCards(
        activeReveal: RevealStarted?,
        events: List<GameEvent.CardsRevealed>,
    ): Set<ForgeCardId> {
        val looked = events.filter { it.lookOnly }.flatMap { it.cardIds }.toMutableSet()
        if (activeReveal?.lookOnly == true) looked.addAll(activeReveal.allHandCardIds)
        return looked - events.filterNot { it.lookOnly }.flatMap { it.cardIds }.toSet()
    }

    private fun applyRevealProxies(
        activeReveal: RevealStarted?,
        revealChooser: Int?,
        snap: GsmSnapshot,
        editor: ProjectionState.Editor,
        environment: StateProjectionEnvironment,
        zones: MutableList<ZoneInfo>,
        gameObjects: MutableList<GameObjectInfo>,
        events: MutableList<GameEvent>,
        redrawnCardIds: Set<ForgeCardId>,
    ) {
        val eventReveals =
            events.filterIsInstance<GameEvent.CardsRevealed>().filter { it.viewerSeatId != it.ownerSeatId }
        val visibleCompanions =
            snap.seats
                .mapNotNull { seat ->
                    seat.companion
                        ?.card
                        ?.forgeCardId
                        ?.takeIf { it in snap.zones[ZoneIds.handOf(seat.seatId)]?.contents.orEmpty() }
                }.toSet()
        val privateLookCards = privateLookCards(activeReveal, eventReveals) - visibleCompanions
        val revealFacts =
            buildList {
                snap.seats.forEach { seat ->
                    val companion = seat.companion ?: return@forEach
                    val handZone = ZoneIds.handOf(seat.seatId)
                    if (companion.card.forgeCardId in snap.zones[handZone]?.contents.orEmpty()) {
                        add(Triple(companion.card.forgeCardId, seat.seatId.value, handZone))
                    }
                }
                eventReveals.forEach { reveal ->
                    reveal.cardIds.forEach {
                        add(
                            Triple(
                                it,
                                reveal.ownerSeatId.value,
                                reveal.sourceZone?.let { zone ->
                                    ZoneIds.revealZone(zone, reveal.ownerSeatId)
                                },
                            ),
                        )
                    }
                }
                events.filterIsInstance<GameEvent.CardBounced>().filterNot { it.cardId in redrawnCardIds }.forEach { returned ->
                    val card = snap.boundCards[returned.cardId]?.snapshot ?: return@forEach
                    val handZone = ZoneIds.handOf(card.owner)
                    if (returned.cardId in
                        snap.zones[handZone]?.contents.orEmpty()
                    ) {
                        add(Triple(returned.cardId, card.owner.value, handZone))
                    }
                }
                activeReveal?.allHandCardIds?.forEach { cardId ->
                    add(Triple(cardId, activeReveal.ownerSeatId.value, ZoneIds.handOf(activeReveal.ownerSeatId)))
                }
            }.distinctBy { it.first }

        if (revealFacts.isNotEmpty()) {
            val survivingSeats = snap.seats.filterNot { it.eliminated }.map { it.seatId.value }
            val retiredViews = editor.revealProxies.retain(revealFacts.mapTo(mutableSetOf()) { it.first })
            if (retiredViews.isNotEmpty()) events.add(GameEvent.RevealProxiesDeleted(retiredViews))
            for ((ownerSeat, ownerFacts) in revealFacts.groupBy { it.second }) {
                val revealedZoneId = ZoneIds.revealedOf(ownerSeat)
                val revealedZoneIdx = zones.indexOfFirst { it.zoneId == revealedZoneId }
                val revealedZoneBuilder =
                    if (revealedZoneIdx >= 0) {
                        zones.removeAt(revealedZoneIdx).toBuilder()
                    } else {
                        ZoneMapper.makeZone(revealedZoneId, ZoneType.Revealed, ownerSeat, Visibility.Public).toBuilder()
                    }

                for ((forgeCardId, _, sourceZoneId) in ownerFacts) {
                    val cardSnap = snap.objects[forgeCardId] ?: continue
                    val proxyId =
                        editor.revealProxies.lookup(forgeCardId) ?: run {
                            val id = editor.identities.reserve()
                            editor.revealProxies.allocate(forgeCardId, id)
                            id
                        }
                    revealedZoneBuilder.addObjectInstanceIds(proxyId.value)
                    gameObjects.add(
                        ObjectMapper.buildRevealedCardProxy(
                            cardSnap,
                            proxyId.value,
                            sourceZoneId
                                ?: snap.zones.values
                                    .firstOrNull { forgeCardId in it.contents }
                                    ?.id
                                ?: ZoneIds.handOf(ownerSeat),
                            ownerSeat,
                            if (forgeCardId in privateLookCards) {
                                eventReveals
                                    .filter { it.lookOnly && forgeCardId in it.cardIds }
                                    .map { it.viewerSeatId.value } +
                                    listOfNotNull(revealChooser.takeIf { activeReveal?.allHandCardIds?.contains(forgeCardId) == true })
                            } else {
                                survivingSeats - ownerSeat
                            },
                            environment.cardProto,
                            parentLinkage = snap.boundCards[forgeCardId]?.parentLinkage,
                            lookOnly = forgeCardId in privateLookCards,
                        ),
                    )
                }
                zones.add(revealedZoneBuilder.build())
            }
        } else if (!editor.revealProxies.isEmpty()) {
            // Reveal ended — emit cleanup annotations and clear tracking.
            // Diff naturally detects missing view objects via snapshot-compare.
            val deletedProxies = editor.revealProxies.drain()
            events.add(GameEvent.RevealProxiesDeleted(deletedProxies))
        }
    }
}
