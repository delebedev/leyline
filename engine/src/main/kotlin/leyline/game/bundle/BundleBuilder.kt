package leyline.game.bundle

import forge.game.Game
import forge.game.card.Card
import forge.game.phase.PhaseType
import forge.game.player.Player
import leyline.bridge.OfferAccounting
import leyline.bridge.PriorityActionCandidates
import leyline.bridge.handoff.BlockingInteraction
import leyline.bridge.handoff.CardSelectWindowValue
import leyline.bridge.handoff.CommanderReturnPromptContext
import leyline.bridge.handoff.DistributionWindowValue
import leyline.bridge.handoff.GameActionBridge.ActionOffer
import leyline.bridge.handoff.GroupingWindowValue
import leyline.bridge.handoff.OrderWindowValue
import leyline.bridge.handoff.PendingActionKind
import leyline.bridge.handoff.PlayerAction
import leyline.bridge.handoff.PromptOptionGap
import leyline.bridge.handoff.PromptRequest
import leyline.bridge.handoff.ReplacementWindowValue
import leyline.bridge.handoff.RevealChoiceWindowValue
import leyline.bridge.handoff.SearchWindowValue
import leyline.bridge.handoff.StaticChoiceKind
import leyline.bridge.handoff.TargetingInteractionKind
import leyline.bridge.handoff.TargetingWindowValue
import leyline.bridge.handoff.hasPrivateCandidates
import leyline.bridge.handoff.recordOptionGap
import leyline.bridge.types.AskingAbility
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.ForgePlayerId
import leyline.bridge.types.InstanceId
import leyline.bridge.types.SeatId
import leyline.bridge.types.StackAbilityKey
import leyline.config.CostChoicePresentation
import leyline.game.annotations.AnnotationBuilder
import leyline.game.annotations.AnnotationLossReason
import leyline.game.codes.DetailKeys
import leyline.game.event.FrameEventLog
import leyline.game.event.GameEvent
import leyline.game.event.Zone
import leyline.game.event.ZoneMove
import leyline.game.mapping.ActionMapper
import leyline.game.mapping.CapturedStateFrame
import leyline.game.mapping.ObjectMapper
import leyline.game.mapping.OrderPromptProjection
import leyline.game.mapping.OrderZoneMoveFact
import leyline.game.mapping.PlayerMapper
import leyline.game.mapping.PrivateCardPromptProjection
import leyline.game.mapping.ProjectionSupplement
import leyline.game.mapping.PromptIds
import leyline.game.mapping.StateFrameInput
import leyline.game.mapping.StateMapper
import leyline.game.mapping.StateProjectionCompiler
import leyline.game.mapping.StateZoneProjection
import leyline.game.mapping.ViewerProjectionIntent
import leyline.game.mapping.ZoneIds
import leyline.game.snapshot.BoundCard
import leyline.game.snapshot.GsmSnapshot
import leyline.game.snapshot.PhaseSnapshot
import leyline.game.snapshot.SnapshotCapture
import leyline.game.state.EffectProjectionFacts
import leyline.game.state.GameBridge
import leyline.game.state.PendingSubmittedTargets
import leyline.game.state.ProjectionAcknowledgements
import leyline.game.state.ProjectionState
import leyline.game.state.ProjectionTransition
import leyline.game.state.ProjectionViewer
import leyline.game.state.ProjectionViewerRole
import leyline.game.state.PromptFactConsumption
import leyline.game.state.PromptFactKey
import leyline.game.state.PromptProjectionFacts
import leyline.game.state.ViewerProjectionCursor
import wotc.mtgo.gre.external.messaging.Messages.*
import forge.game.zone.ZoneType as ForgeZoneType

/**
 * Builds GRE message bundles for each flow milestone.
 *
 * Frame computation reads one snapshot, then installs projection history and the
 * shared viewer baseline through one seam. There is no Netty or mutable
 * handler state here. Callers prepare and install cuts while holding the
 * coordinator publication lock; isolated test helpers call preparation sequentially.
 *
 * Captures a [GsmSnapshot] at entry; every stage reads from the snapshot.
 *
 * **Update types** (what the client does with each GSM):
 * - [GameStateUpdate.SendAndRecord] — checkpoint; client persists state.
 *   Precedes [ActionsAvailableReq] at human decision points and carries persistent type changes.
 * - [GameStateUpdate.SendHiFi] — animation-quality intermediate. AI actions,
 *   phase echoes, combat toggles. Client animates but doesn't save.
 * - [GameStateUpdate.Send] — speculative/transient. Targeting, selection
 *   prompts. Client may discard on undo/cancel.
 *
 * **pendingMessageCount:** when 1, tells the client another message follows
 * in the same logical batch (GSM + request pair). Client defers processing
 * until both arrive. Omit for standalone GSMs (AI actions, echoes).
 *
 * Naming: `xxxBundle` → [BundleResult] (multi-message). Standalone helpers
 * ([queuedGameState], [edictalPass]) return single [GREToClientMessage].
 */
@Suppress("LargeClass") // coherent unit; split assessed 2026-04-05, marginal leverage
class BundleBuilder(
    private val bridge: GameBridge,
    private val matchId: String,
    val seatId: Int,
) {
    private val blockingInteractions = BlockingInteractionMaterializer(seatId)
    private val cardSelectWindows = CardSelectWindowMaterializer()
    private val revealChoiceWindows = RevealChoiceWindowMaterializer()
    private val staticChoiceWindows = StaticChoiceWindowMaterializer()
    private val modalChoiceWindows = ModalChoiceWindowMaterializer()
    private val targetingWindows = TargetingWindowMaterializer(seatId)
    private val searchWindows = SearchWindowMaterializer(SeatId(seatId))
    private val replacementWindows = ReplacementWindowMaterializer()
    private val orderWindows = OrderWindowMaterializer()
    private val distributionWindows = DistributionWindowMaterializer()
    private val groupingWindows = GroupingWindowMaterializer()
    private val manaSourcePayments = ManaSourcePaymentMaterializer(seatId)
    private val oneShotPayCosts = OneShotPayCostsMaterializer()
    private val gatherCounters = GatherCountersWindowMaterializer()
    private val stateFrameInputCapture = StateFrameInputCapture(bridge, matchId, seatId)

    /** Frozen on first projection, after the match game and variant exist; retries reuse the same value. */
    private val stateProjectionEnvironment get() = bridge.stateProjectionEnvironment

    data class BundleResult(
        val messages: List<GREToClientMessage>,
        val actionOffers: List<ActionOffer> = emptyList(),
        val actionGameStateId: Int? = null,
        /** The priority projection's candidate outcomes, when it accounted for them. */
        val offerAccounting: OfferAccounting.Result? = null,
    )

    internal data class ActionWindowPrepared(
        val bundle: BundleResult,
        val transition: ProjectionTransition? = null,
        val closesPlaybackFrame: Boolean = false,
        val presentationActions: ActionsAvailableReq = ActionsAvailableReq.getDefaultInstance(),
    )

    data class FullStateResult(
        val snapshot: GsmSnapshot,
        val gsm: GameStateMessage,
        val actions: ActionsAvailableReq,
        val actionOffers: List<ActionOffer>,
    )

    internal data class PreparedFullState(
        val result: FullStateResult,
        val transition: ProjectionTransition,
    )

    private typealias FrameInput = StateFrameInputCapture.Materialized

    /** One immutable frame inside an ordinary-playback cut. Logical ids are reserved exactly once. */
    internal data class PlaybackFrameCut(
        val frame: CapturedStateFrame,
        val intent: ViewerProjectionIntent,
        val contentMsgId: Int,
        val coinFlipMsgIds: List<Int>,
        val echoGsId: Int?,
        val echoMsgId: Int?,
        val lifeTotals: Map<Int, Int> = emptyMap(),
    )

    /** Exact initial state plus every ordered frame produced from one closed journal. */
    internal data class PlaybackCut(
        val priorProjection: ProjectionState,
        val actions: ActionsAvailableReq,
        val frames: List<PlaybackFrameCut>,
    )

    internal data class ViewerRoute(
        val viewer: ProjectionViewer,
        val builder: BundleBuilder,
    )

    internal data class ViewerBatches(
        val seatId: SeatId,
        val batches: List<List<GREToClientMessage>>,
    )

    internal data class PreparedViewerCut<T>(
        val player: T,
        val viewers: List<ViewerBatches>,
        val transition: ProjectionTransition,
        val closesPlaybackFrame: Boolean = false,
        val gameStateId: Int? = null,
    ) {
        /** Isolated one-view materializer compatibility. */
        val batches: List<List<GREToClientMessage>> get() = viewers.single().batches
    }

    private data class ViewerPromptProjection(
        val gameStateId: Int,
        val playerIndex: Int,
        val routes: List<ViewerRoute>,
        val playerInput: StateFrameInput,
        val fold: StateProjectionCompiler.FoldResult,
        val closesPlaybackFrame: Boolean,
    ) {
        fun outputs(playerMessages: List<GREToClientMessage>): List<ViewerBatches> {
            val content = playerMessages.first { it.hasGameStateMessage() }
            return routes.mapIndexed { index, route ->
                val (viewer, builder) = route
                val messages =
                    if (index == playerIndex) {
                        playerMessages
                    } else {
                        listOf(
                            builder.makeGRE(GREMessageType.GameStateMessage_695e, gameStateId, content.msgId) {
                                it.gameStateMessage = fold.viewers[index].result.gsm
                            },
                        )
                    }
                ViewerBatches(viewer.seatId, listOf(messages))
            }
        }
    }

    internal data class PlaybackFrameSpec(
        val events: FrameEventLog,
        val lifeTotals: Map<Int, Int> = emptyMap(),
        /** False when the next frame follows this one directly, with no empty diff between them. */
        val echo: Boolean = true,
        /**
         * Moves into each library zone this frame, in order, before a shuffle the next frame carries. The
         * frame lists each where it entered the library's prior order, not where the shuffle put it.
         */
        val libraryArrivals: Map<Int, List<ZoneMove>> = emptyMap(),
    )

    internal fun prepareFullState(
        game: Game,
        gameStateId: Int,
    ): PreparedFullState {
        val prior = bridge.projectionStateSnapshot()
        val input =
            stateFrameInputCapture.capture(
                game = game,
                gameStateId = gameStateId,
                revealForSeat = null,
                events = StateFrameInputCapture.Events.Supplied(FrameEventLog.EMPTY),
                priorProjectionOverride = prior,
                includePreviousSnapshot = false,
            ) { _, _ -> GameStateUpdate.SendAndRecord }
        val snapshot = input.state.snapshot
        val result =
            StateProjectionCompiler.compileOneViewer(
                environment = stateProjectionEnvironment,
                input = input.state,
                prior = input.priorProjection,
                intent = ViewerProjectionIntent.EMPTY,
            )
        val transition = result.transition
        val tentative = transition.nextState.copy(revision = transition.expectedRevision)
        val (actions, next) =
            bridge.editProjection(tentative) {
                ActionMapper.buildProjectionFromSnapshot(
                    seatId,
                    snapshot,
                    bridge,
                    activationOccurrences = result.output.activationOccurrences,
                )
            }
        return PreparedFullState(
            result =
                FullStateResult(
                    snapshot = snapshot,
                    gsm = GsmBuilder.embedActions(result.gsm, actions.actions, GsmFrame.from(snapshot), recipientSeatId = seatId),
                    actions = actions.actions,
                    actionOffers = actions.offers,
                ),
            transition = transition.copy(nextState = next),
        )
    }

    private data class FrameDiff(
        val gameStateId: Int,
        val snap: GsmSnapshot,
        val result: StateProjectionCompiler.Result,
        val events: FrameEventLog,
        val previousSnap: GsmSnapshot?,
    )

    private fun frameInput(
        game: Game,
        counter: LogicalSequencePlanner,
        revealForSeat: Int?,
        eventsOverride: FrameEventLog?,
        priorProjectionOverride: ProjectionState? = null,
        previousSnapshotOverride: GsmSnapshot? = null,
        promptFactsOverride: PromptProjectionFacts? = null,
        effectFactsOverride: EffectProjectionFacts? = null,
        updateType: (GsmSnapshot, FrameEventLog) -> GameStateUpdate,
    ): FrameInput {
        val nextGs = counter.nextGsId()
        return stateFrameInputCapture.capture(
            game = game,
            gameStateId = nextGs,
            revealForSeat = revealForSeat,
            events =
                eventsOverride?.let(StateFrameInputCapture.Events::Supplied)
                    ?: StateFrameInputCapture.Events.CloseBundleFrame,
            priorProjectionOverride = priorProjectionOverride,
            previousSnapshotOverride = previousSnapshotOverride,
            promptFactsOverride = promptFactsOverride,
            effectFactsOverride = effectFactsOverride,
            updateType = updateType,
        )
    }

    private fun compileFrame(
        input: FrameInput,
        projectionState: ProjectionState = input.priorProjection,
        intent: ViewerProjectionIntent = ViewerProjectionIntent.EMPTY,
    ): StateProjectionCompiler.Result =
        StateProjectionCompiler.compileOneViewer(
            environment = stateProjectionEnvironment,
            input = input.state,
            prior = projectionState,
            intent = intent,
        )

    private fun prepareFrameInputLocked(
        input: FrameInput,
        intent: ViewerProjectionIntent = ViewerProjectionIntent.EMPTY,
    ): FrameDiff {
        val result = compileFrame(input, intent = intent)
        bridge.diffListener?.invoke(
            input.priorProjection,
            listOf(GameBridge.ProjectionFoldViewer(StateProjectionCompiler.ViewerInput(input.state, intent), result.gsm)),
        )
        return FrameDiff(
            input.state.gameStateId,
            result.projectionSnapshot,
            result,
            input.state.events,
            input.state.previousSnapshot,
        )
    }

    internal fun pendingSubmittedTargets(): PendingSubmittedTargets? = bridge.viewerProjectionCursor(SeatId(seatId)).pendingSubmittedTargets

    internal fun previousProjectionSnapshot(): GsmSnapshot? = bridge.viewerProjectionCursor(SeatId(seatId)).previousSnapshot

    internal fun preparePostAction(
        game: Game,
        counter: LogicalSequencePlanner,
        revealForSeat: Int? = null,
        priorityCandidates: PriorityActionCandidates? = null,
    ): ActionWindowPrepared {
        val input =
            frameInput(
                game,
                counter,
                revealForSeat = revealForSeat,
                eventsOverride = null,
            ) { snap, events -> resolveFrameUpdateType(snap, events) }
        val pendingSubmittedTargets = input.priorProjection.viewerCursors[SeatId(seatId)]?.pendingSubmittedTargets
        val intent =
            ViewerProjectionIntent.of(
                pendingSubmittedTargets
                    ?.let { pending ->
                        listOf(
                            ProjectionSupplement.SubmitPendingTargets(
                                pending.spellInstanceId,
                                pending.casterSeatId,
                                pending.version,
                            ),
                        )
                    }.orEmpty(),
            )
        val compiled = compileFrame(input, intent = intent)
        bridge.diffListener?.invoke(
            input.priorProjection,
            listOf(GameBridge.ProjectionFoldViewer(StateProjectionCompiler.ViewerInput(input.state, intent), compiled.gsm)),
        )
        val tentative = compiled.transition.nextState.copy(revision = compiled.transition.expectedRevision)
        val (projection, next) =
            bridge.editProjection(tentative) {
                ActionMapper.buildProjectionFromSnapshot(
                    seatId,
                    compiled.projectionSnapshot,
                    bridge,
                    priorityCandidates,
                    compiled.output.activationOccurrences,
                )
            }
        val diff =
            FrameDiff(
                input.state.gameStateId,
                compiled.projectionSnapshot,
                compiled,
                input.state.events,
                input.state.previousSnapshot,
            )
        val nextGs = diff.gameStateId
        val snap = diff.snap
        val frame = GsmFrame.from(snap)
        // Build state first (without actions) — triggers instanceId realloc on zone transfers.
        // Then build actions so they reference the new (post-move) instanceIds.
        val result = diff.result
        val actions = projection.actions

        // PhaseOrStepModified is now emitted event-driven from GameEvent.PhaseChanged
        // in StateMapper Stage 2b — no injection needed here.

        val gs = GsmBuilder.embedActions(result.gsm, actions, frame, recipientSeatId = seatId)

        // Stop at ActionsAvailableReq for human-priority prompts. A trailing
        // empty GSM advances the visual state after the prompt and can clear
        // zone-cast affordances while the action is still available.
        val messages =
            listOf(
                makeGRE(GREMessageType.GameStateMessage_695e, nextGs, counter.nextMsgId()) {
                    it.gameStateMessage = gs
                },
            ) + coinFlipPromptMessages(diff.events.events, nextGs, counter) +
                listOf(
                    makeGRE(GREMessageType.ActionsAvailableReq_695e, nextGs, counter.nextMsgId()) {
                        it.actionsAvailableReq = actions
                        it.setPrompt(Prompt.newBuilder().setPromptId(PromptIds.PASS_PRIORITY).build())
                    },
                )

        return ActionWindowPrepared(
            BundleResult(messages, projection.offers, nextGs, projection.accounting),
            compiled.transition.copy(nextState = next),
            closesPlaybackFrame = true,
        )
    }

    /** Prepare one initial action window for every registered viewer from one frame. */
    internal fun prepareInitialActionWindow(
        game: Game,
        counter: LogicalSequencePlanner,
        routes: List<ViewerRoute>,
        kind: PendingActionKind,
        priorityCandidates: PriorityActionCandidates? = null,
        intent: ViewerProjectionIntent = ViewerProjectionIntent.EMPTY,
        combatant: ForgePlayerId? = null,
        retryAttack: PlayerAction.DeclareAttackers? = null,
        retryBlock: PlayerAction.DeclareBlockers? = null,
    ): PreparedViewerCut<ActionWindowPrepared> {
        require(kind != PendingActionKind.SYNC_ONLY) { "Synchronization windows have no action presentation" }
        val frame =
            prepareViewerPromptProjection(
                game = game,
                counter = counter,
                routes = routes,
                intent = intent,
                fullState = retryAttack != null || retryBlock != null,
                intentForViewer =
                    { viewer ->
                        intent.takeIf { viewer.role == ProjectionViewerRole.Player } ?: ViewerProjectionIntent.EMPTY
                    },
                updateType =
                    when (kind) {
                        PendingActionKind.PRIORITY -> ::resolveFrameUpdateType
                        PendingActionKind.DECLARE_ATTACKERS,
                        PendingActionKind.DECLARE_BLOCKERS,
                        PendingActionKind.SYNC_ONLY,
                        -> { snap, _ -> if (retryAttack != null) GameStateUpdate.Undo else StateMapper.resolveUpdateType(snap, seatId) }
                    },
            )
        val playerRoute = routes[frame.playerIndex]
        val playerSeatId = playerRoute.viewer.seatId.value
        val player = frame.fold.viewers[frame.playerIndex].result
        val diff =
            FrameDiff(
                gameStateId = frame.gameStateId,
                snap = player.projectionSnapshot,
                result = player,
                events = frame.playerInput.events,
                previousSnap = frame.playerInput.previousSnapshot,
            )
        val tentative =
            frame.fold.transition.nextState.copy(
                revision = frame.fold.transition.expectedRevision,
            )
        val (bundle, next, presentationActions) =
            when (kind) {
                PendingActionKind.PRIORITY -> prepareInitialPriority(frame, counter, tentative, playerSeatId, priorityCandidates)
                PendingActionKind.DECLARE_ATTACKERS,
                PendingActionKind.DECLARE_BLOCKERS,
                ->
                    prepareInitialDeclaration(
                        game,
                        frame.gameStateId,
                        counter,
                        tentative,
                        playerSeatId,
                        kind,
                        diff,
                        combatant,
                        retryAttack,
                        retryBlock,
                    )
                PendingActionKind.SYNC_ONLY -> error("Synchronization windows have no action presentation")
            }
        val prepared =
            ActionWindowPrepared(
                bundle = bundle,
                transition = frame.fold.transition.copy(nextState = next),
                closesPlaybackFrame = frame.closesPlaybackFrame,
                presentationActions = presentationActions,
            )
        return PreparedViewerCut(
            player = prepared,
            viewers = frame.outputs(prepared.bundle.messages),
            transition = checkNotNull(prepared.transition),
            closesPlaybackFrame = prepared.closesPlaybackFrame,
            gameStateId = frame.gameStateId,
        )
    }

    private fun prepareInitialPriority(
        frame: ViewerPromptProjection,
        counter: LogicalSequencePlanner,
        tentative: ProjectionState,
        playerSeatId: Int,
        priorityCandidates: PriorityActionCandidates?,
    ): Triple<BundleResult, ProjectionState, ActionsAvailableReq> {
        val player = frame.fold.viewers[frame.playerIndex].result
        val (projection, projectionNext) =
            bridge.editProjection(tentative) {
                ActionMapper.buildProjectionFromSnapshot(
                    playerSeatId,
                    player.projectionSnapshot,
                    bridge,
                    priorityCandidates,
                    player.output.activationOccurrences,
                )
            }
        val actions = projection.actions
        val gs =
            GsmBuilder.embedActions(
                player.gsm,
                actions,
                GsmFrame.from(player.projectionSnapshot),
                recipientSeatId = playerSeatId,
            )
        val messages =
            listOf(
                makeGRE(GREMessageType.GameStateMessage_695e, frame.gameStateId, counter.nextMsgId()) {
                    it.gameStateMessage = gs
                },
            ) + coinFlipPromptMessages(frame.playerInput.events.events, frame.gameStateId, counter) +
                listOf(
                    makeGRE(GREMessageType.ActionsAvailableReq_695e, frame.gameStateId, counter.nextMsgId()) {
                        it.actionsAvailableReq = actions
                        it.setPrompt(Prompt.newBuilder().setPromptId(PromptIds.PASS_PRIORITY).build())
                    },
                )
        return Triple(BundleResult(messages, projection.offers, frame.gameStateId, projection.accounting), projectionNext, actions)
    }

    private fun prepareInitialDeclaration(
        game: Game,
        gameStateId: Int,
        counter: LogicalSequencePlanner,
        tentative: ProjectionState,
        playerSeatId: Int,
        kind: PendingActionKind,
        diff: FrameDiff,
        combatant: ForgePlayerId?,
        retryAttack: PlayerAction.DeclareAttackers?,
        retryBlock: PlayerAction.DeclareBlockers?,
    ): Triple<BundleResult, ProjectionState, ActionsAvailableReq> {
        val combatantPlayer = combatantPlayer(game, combatant)
        val (projected, projectionNext) =
            bridge.editProjection(tentative) {
                val bundle =
                    when (kind) {
                        PendingActionKind.DECLARE_ATTACKERS -> {
                            val req = RequestBuilder.buildDeclareAttackersReq(combatantPlayer, bridge, retryAttack)
                            val gsm =
                                if (retryAttack == null) diff.result.gsm else restoredAttackState(diff.result.gsm, req)
                            promptRequestBundle(diff, counter, gsm, GREMessageType.DeclareAttackersReq_695e) {
                                it.declareAttackersReq = req
                                it.setPrompt(Prompt.newBuilder().setPromptId(PromptIds.DECLARE_ATTACKERS).build())
                            }
                        }
                        PendingActionKind.DECLARE_BLOCKERS -> {
                            val assignments =
                                retryBlock?.blockAssignments.orEmpty().entries.associate { (blocker, attackers) ->
                                    bridge.instanceId(checkNotNull(bridge.findCard(blocker))) to
                                        attackers.map { bridge.instanceId(checkNotNull(bridge.findCard(it))) }
                                }
                            val req = RequestBuilder.buildDeclareBlockersReq(game, combatantPlayer, bridge, assignments)
                            val gsm =
                                if (assignments.isEmpty()) {
                                    diff.result.gsm
                                } else {
                                    diff.result.gsm
                                        .toBuilder()
                                        .clearGameObjects()
                                        .addAllGameObjects(
                                            diff.result.gsm.gameObjectsList.map {
                                                it.withProvisionalCombatState(assignments[it.instanceId], null)
                                            },
                                        ).build()
                                }
                            promptRequestBundle(diff, counter, gsm, GREMessageType.DeclareBlockersReq_695e) {
                                it.declareBlockersReq = req
                                it.setPrompt(Prompt.newBuilder().setPromptId(PromptIds.ORDER_BLOCKERS).build())
                            }
                        }
                        PendingActionKind.PRIORITY,
                        PendingActionKind.SYNC_ONLY,
                        -> error("Unsupported initial action kind $kind")
                    }.copy(actionGameStateId = gameStateId)
                bundle to ActionMapper.buildNaiveActionsFromSnapshot(playerSeatId, diff.snap, bridge)
            }
        return Triple(projected.first, projectionNext, projected.second)
    }

    private fun restoredAttackState(
        gsm: GameStateMessage,
        req: DeclareAttackersReq,
    ): GameStateMessage {
        val targets =
            req.attackersList
                .filter { it.hasSelectedDamageRecipient() }
                .associate { it.attackerInstanceId to it.selectedDamageRecipient }
        return gsm
            .toBuilder()
            .clearGameObjects()
            .addAllGameObjects(gsm.gameObjectsList.map { it.withProvisionalCombatState(null, targets[it.instanceId]) })
            .build()
    }

    /** Prepare one state-only cut for a pre-block synchronization window. */
    internal fun prepareStateOnlyDiff(
        game: Game,
        counter: LogicalSequencePlanner,
        routes: List<ViewerRoute>,
        phaseTransition: Boolean = false,
    ): PreparedViewerCut<Unit> {
        val pending = bridge.projectionStateSnapshot().viewerCursors[SeatId(seatId)]?.pendingSubmittedTargets
        val intent =
            ViewerProjectionIntent.of(
                listOfNotNull(
                    pending?.let {
                        ProjectionSupplement.SubmitPendingTargets(it.spellInstanceId, it.casterSeatId, it.version)
                    },
                    ProjectionSupplement.PhaseTransition.takeIf { phaseTransition },
                ),
            )
        val frame =
            prepareViewerPromptProjection(
                game,
                counter,
                routes,
                intent,
                intentForViewer = { viewer ->
                    if (viewer.seatId.value == seatId) {
                        intent
                    } else {
                        ViewerProjectionIntent.of(listOfNotNull(ProjectionSupplement.PhaseTransition.takeIf { phaseTransition }))
                    }
                },
                requirePlayer = false,
                updateType = ::resolveFrameUpdateType,
            )
        val contentMsgId = counter.nextMsgId()
        val echoGsId = counter.nextGsId().takeIf { phaseTransition }
        val echoMsgId = counter.nextMsgId().takeIf { phaseTransition }
        val commitGsId = counter.nextGsId().takeIf { phaseTransition }
        val commitMsgId = counter.nextMsgId().takeIf { phaseTransition }
        val outputs =
            routes.mapIndexed { index, route ->
                val (viewer, builder) = route
                val state =
                    frame.fold.viewers[index]
                        .result.gsm
                val messages =
                    if (phaseTransition) {
                        builder.phaseTransitionStateMessages(
                            state,
                            contentMsgId,
                            checkNotNull(echoGsId),
                            checkNotNull(echoMsgId),
                            checkNotNull(commitGsId),
                            checkNotNull(commitMsgId),
                        )
                    } else {
                        listOf(
                            builder.makeGRE(GREMessageType.GameStateMessage_695e, frame.gameStateId, contentMsgId) {
                                it.gameStateMessage = state
                            },
                        )
                    }
                ViewerBatches(viewer.seatId, listOf(messages))
            }
        return PreparedViewerCut(Unit, outputs, frame.fold.transition, frame.closesPlaybackFrame, frame.gameStateId)
    }

    private fun phaseTransitionStateMessages(
        state: GameStateMessage,
        contentMsgId: Int,
        echoGsId: Int,
        echoMsgId: Int,
        commitGsId: Int,
        commitMsgId: Int,
    ): List<GREToClientMessage> {
        val contentAnnotations = applicablePhaseTransitionAnnotations(state)
        val contentState =
            state
                .toBuilder()
                .setGameInfo(GsmBuilder.buildTransitionGameInfo(matchId))
                .clearAnnotations()
                .addAllAnnotations(contentAnnotations)
                .setUpdate(GameStateUpdate.SendHiFi)
                .build()
        val echoStateBuilder =
            GameStateMessage
                .newBuilder()
                .setType(GameStateType.Diff)
                .setGameStateId(echoGsId)
                .setUpdate(GameStateUpdate.SendHiFi)
        if (state.hasTurnInfo()) echoStateBuilder.setTurnInfo(state.turnInfo)
        val commitStateBuilder =
            GameStateMessage
                .newBuilder()
                .setType(GameStateType.Diff)
                .setGameStateId(commitGsId)
                .addAllTimers(PlayerMapper.buildTimers(bridge.seatIds.map { it.value }))
                .setUpdate(GameStateUpdate.SendAndRecord)
        if (state.hasTurnInfo()) commitStateBuilder.setTurnInfo(state.turnInfo)
        return listOf(
            makeGRE(GREMessageType.GameStateMessage_695e, state.gameStateId, contentMsgId) {
                it.gameStateMessage = contentState
            },
            makeGRE(GREMessageType.GameStateMessage_695e, echoGsId, echoMsgId) {
                it.gameStateMessage = echoStateBuilder.build()
            },
            makeGRE(GREMessageType.GameStateMessage_695e, commitGsId, commitMsgId) {
                it.gameStateMessage = commitStateBuilder.build()
            },
        )
    }

    private fun applicablePhaseTransitionAnnotations(state: GameStateMessage): List<AnnotationInfo> {
        if (!state.hasTurnInfo() || state.annotationsList.none { AnnotationType.DamageDealt_af5a in it.typeList }) {
            return state.annotationsList
        }
        val applicable =
            state.annotationsList.lastOrNull { annotation ->
                AnnotationType.PhaseOrStepModified in annotation.typeList &&
                    annotation.detailsList.any { detail ->
                        detail.key == DetailKeys.STEP && state.turnInfo.step.number in detail.valueInt32List
                    }
            } ?: return state.annotationsList
        return listOf(applicable) +
            state.annotationsList.filterNot { AnnotationType.PhaseOrStepModified in it.typeList }
    }

    private fun resolveFrameUpdateType(
        snap: GsmSnapshot,
        events: FrameEventLog,
    ): GameStateUpdate =
        if (isTurnOrTriggerDraw(events.events, snap, snap.phase.activePlayer)) {
            GameStateUpdate.SendHiFi
        } else {
            StateMapper.resolveUpdateType(snap, seatId)
        }

    internal fun materializePlaybackCut(
        game: Game,
        counter: LogicalSequencePlanner,
        events: FrameEventLog,
    ): PlaybackCut = materializePlaybackCut(game, counter, listOf(PlaybackFrameSpec(events)))

    /** Materializes every frame for one closed journal before projection starts. */
    internal fun materializePlaybackCut(
        game: Game,
        counter: LogicalSequencePlanner,
        frameSpecs: List<PlaybackFrameSpec>,
    ): PlaybackCut {
        require(frameSpecs.isNotEmpty()) { "Playback cut must contain at least one frame" }
        val initialProjection = bridge.projectionStateSnapshot()
        val shellPromptFacts = bridge.materializePromptProjectionFacts()
        val shellEffectFacts = bridge.materializeEffectProjectionFacts()
        val laterEffectFacts = shellEffectFacts.withoutPendingEarthbendResolutions()
        var captureProjection = initialProjection
        var actions: ActionsAvailableReq? = null
        val frames =
            frameSpecs.mapIndexed { index, spec ->
                val input =
                    stateFrameInputCapture.captureNeutral(
                        game = game,
                        gameStateId = counter.nextGsId(),
                        revealForSeat = null,
                        events = StateFrameInputCapture.Events.Supplied(spec.events),
                        priorProjectionOverride = captureProjection,
                        promptFactsOverride = if (index == 0) shellPromptFacts else PromptProjectionFacts(),
                        effectFactsOverride = if (index == 0) shellEffectFacts else laterEffectFacts,
                    )
                captureProjection = input.priorProjection
                val frame = input.frame.withLibraryArrivalsInPlace(spec.libraryArrivals, initialProjection)
                if (actions == null) {
                    val (mappedActions, actionProjection) =
                        bridge.editProjection(captureProjection) {
                            ActionMapper.buildNaiveActionsFromSnapshot(seatId, frame.snapshot, bridge)
                        }
                    actions = mappedActions
                    captureProjection = actionProjection.copy(revision = initialProjection.revision)
                }
                val pending = captureProjection.viewerCursors[SeatId(seatId)]?.pendingSubmittedTargets.takeIf { index == 0 }
                val supplements =
                    listOfNotNull(
                        pending?.let {
                            ProjectionSupplement.SubmitPendingTargets(it.spellInstanceId, it.casterSeatId, it.version)
                        },
                    )
                val contentMsgId = counter.nextMsgId()
                val coinFlipMsgIds =
                    frame.events.events
                        .filterIsInstance<GameEvent.CoinFlipped>()
                        .map { counter.nextMsgId() }
                val echoGsId = if (spec.echo) counter.nextGsId() else null
                val echoMsgId = if (spec.echo) counter.nextMsgId() else null
                PlaybackFrameCut(
                    frame = frame,
                    intent = ViewerProjectionIntent.of(supplements),
                    contentMsgId = contentMsgId,
                    coinFlipMsgIds = coinFlipMsgIds,
                    echoGsId = echoGsId,
                    echoMsgId = echoMsgId,
                    lifeTotals = spec.lifeTotals.toMap(),
                )
            }
        return PlaybackCut(
            priorProjection = captureProjection.copy(revision = initialProjection.revision),
            actions = checkNotNull(actions),
            frames = frames,
        )
    }

    /** The prior library order with each arrival put back where it entered: the shuffle that reorders it comes next. */
    private fun CapturedStateFrame.withLibraryArrivalsInPlace(
        arrivals: Map<Int, List<ZoneMove>>,
        prior: ProjectionState,
    ): CapturedStateFrame {
        if (arrivals.isEmpty()) return this
        val priorZones =
            prior.viewerCursors[SeatId(seatId)]
                ?.previousSnapshot
                ?.zones
                .orEmpty()
        val zones =
            snapshot.zones.mapValues { (zoneId, zone) ->
                val moves = arrivals[zoneId] ?: return@mapValues zone
                val arrived = moves.mapTo(mutableSetOf()) { it.cardId }
                val present = zone.contents.toSet()
                val order = priorZones[zoneId]?.contents.orEmpty().filterTo(mutableListOf()) { it in present && it !in arrived }
                order += zone.contents.filter { it !in arrived && it !in order }
                moves.forEach { move -> order.add((move.libraryIndex ?: 0).coerceIn(0, order.size), move.cardId) }
                zone.copy(contents = order)
            }
        return copy(snapshot = snapshot.copy(zones = zones))
    }

    internal fun compilePlaybackCut(
        cut: PlaybackCut,
        routes: List<ViewerRoute> =
            listOf(ViewerRoute(ProjectionViewer(SeatId(seatId), ProjectionViewerRole.Player), this)),
    ): PreparedViewerCut<Unit> {
        var framePrior = cut.priorProjection
        var acknowledgements = ProjectionAcknowledgements()
        val batches = routes.associate { it.viewer.seatId to mutableListOf<List<GREToClientMessage>>() }
        cut.frames.forEach { frame ->
            val inputs =
                routes.map { route ->
                    val viewer = route.viewer
                    val state =
                        frame.frame.forViewer(
                            viewingSeatId = viewer.seatId.value,
                            previousSnapshot = framePrior.viewerCursors[viewer.seatId]?.previousSnapshot,
                            updateType = GameStateUpdate.SendHiFi,
                        )
                    StateProjectionCompiler.ViewerInput(
                        input = state,
                        intent = frame.intent,
                        actions = cut.actions.takeIf { viewer.role == ProjectionViewerRole.Player && viewer.seatId.value == seatId },
                        decisionPending = false,
                        role = viewer.role,
                    )
                }
            val fold = StateProjectionCompiler.compileViewers(stateProjectionEnvironment, framePrior, inputs)
            bridge.diffListener?.invoke(
                framePrior,
                inputs.zip(fold.viewers) { input, projected ->
                    val gsm = playbackGsm(projected.result.gsm)
                    GameBridge.ProjectionFoldViewer(input.copy(input = input.input.copy(updateType = gsm.update)), gsm)
                },
            )
            routes.zip(fold.viewers).forEach { entry ->
                val (viewer, builder) = entry.first
                val projected = entry.second
                check(viewer.seatId == projected.seatId)
                val state = inputs.first { it.input.viewingSeatId == viewer.seatId.value }.input
                val gsm = playbackGsm(projected.result.gsm)
                val content =
                    builder.makeGRE(GREMessageType.GameStateMessage_695e, state.gameStateId, frame.contentMsgId) {
                        it.gameStateMessage = gsm
                    }
                val prompts = builder.coinFlipPromptMessages(state.events.events, state.gameStateId, frame.coinFlipMsgIds)
                val echo =
                    frame.echoGsId?.let { echoGsId ->
                        builder.buildEchoDiffGsm(echoGsId, checkNotNull(frame.echoMsgId), GameStateUpdate.SendHiFi)
                    }
                batches.getValue(viewer.seatId) += (listOf(content) + prompts + listOfNotNull(echo)).withLifeTotals(frame.lifeTotals)
            }
            framePrior = fold.transition.nextState
            acknowledgements = acknowledgements.merge(fold.transition.acknowledgements)
        }
        return PreparedViewerCut(
            player = Unit,
            viewers = routes.map { ViewerBatches(it.viewer.seatId, batches.getValue(it.viewer.seatId)) },
            transition =
                ProjectionTransition(
                    expectedRevision = cut.priorProjection.revision,
                    nextState = framePrior.copy(revision = cut.priorProjection.revision + 1),
                    acknowledgements = acknowledgements,
                ),
        )
    }

    private fun playbackGsm(gsm: GameStateMessage): GameStateMessage =
        if (gsm.persistentAnnotationsList.any { AnnotationType.ModifiedType in it.typeList }) {
            gsm.toBuilder().setUpdate(GameStateUpdate.SendAndRecord).build()
        } else {
            gsm
        }

    private fun ProjectionAcknowledgements.merge(next: ProjectionAcknowledgements): ProjectionAcknowledgements =
        ProjectionAcknowledgements(
            consumedEarthbendResolutionVersions =
                consumedEarthbendResolutionVersions + next.consumedEarthbendResolutionVersions,
            promptFacts = promptFacts.merge(next.promptFacts),
        )

    private fun PromptFactConsumption.merge(next: PromptFactConsumption): PromptFactConsumption =
        PromptFactConsumption(
            choiceResults = choiceResults + next.choiceResults,
            staleReveals = staleReveals + next.staleReveals,
            convokePayments = convokePayments + next.convokePayments,
            collectEvidenceCosts = collectEvidenceCosts + next.collectEvidenceCosts,
            targetSpecs = targetSpecs + next.targetSpecs,
        )

    private fun List<GREToClientMessage>.withLifeTotals(lifeTotals: Map<Int, Int>): List<GREToClientMessage> {
        if (lifeTotals.isEmpty()) return this
        return mapIndexed { index, message ->
            if (index != 0 || !message.hasGameStateMessage()) return@mapIndexed message
            val gsm = message.gameStateMessage
            val patchedPlayers =
                gsm.playersList.map { player ->
                    val life = lifeTotals[player.systemSeatNumber]
                    if (life == null) player else player.toBuilder().setLifeTotal(life).build()
                }
            message
                .toBuilder()
                .setGameStateMessage(
                    gsm
                        .toBuilder()
                        .clearPlayers()
                        .addAllPlayers(patchedPlayers)
                        .build(),
                ).build()
        }
    }

    /**
     * True when the only action available is Pass (no Cast, Play, Activate).
     * Used by the coordinator runtime to skip empty priority
     * points — mainly on the opponent's turn.
     *
     * This is the protocol-shape check used by the runtime policy:
     *
     * 1. **Engine-side** — [leyline.bridge.PriorityActionCandidates.hasLegalNonManaAction] runs
     *    inside [PlayerController.chooseSpellAbilityToPlay] on the engine
     *    thread, own-turn only. When false, the engine auto-passes before the
     *    bridge round-trip even happens. The session thread never sees it.
     *
     * The coordinator applies this check to the immutable action list it is
     * about to publish. Session code does not invoke it to drive progression.
     *
     * Stateless — lives in [Companion] so callers don't need an instance.
     */

    // --- Request builders (delegate to RequestBuilder) ---
    // MatchSession uses these instead of calling RequestBuilder directly,
    // keeping RequestBuilder as an internal dependency of the bundle layer.

    /** Null when the catalog cannot name the entering permanent's payment: the caller asks the general optional request. */
    @Suppress("CanBeNonNullable", "UnnecessarySafeCall")
    internal fun optionalInteractionBundle(
        game: Game,
        counter: LogicalSequencePlanner,
        interaction: BlockingInteraction.Optional,
        routes: List<ViewerRoute>,
        sourceCard: Card? = null,
    ): PreparedViewerCut<BlockingInteractionMaterializer.Prepared>? {
        require(interaction.commanderReturn != null || interaction.forceSnapshotBeforePrompt || interaction.etbPayLifeReplacement) {
            "Optional interaction does not require a state snapshot"
        }
        if (interaction.etbPayLifeReplacement) {
            val card = checkNotNull(sourceCard) { "ETB replacement interaction requires its source card" }
            val data = stateProjectionEnvironment.cardReferences.cardDataByName(card.name)
            val abilityGrpId = stateProjectionEnvironment.cardReferences.firstStaticAbilityGrpId(data)
            if (data == null || abilityGrpId == null) {
                val request = PromptRequest(promptType = "etb_pay_life", message = card.name, options = emptyList())
                bridge.promptBridge(SeatId(seatId)).recordOptionGap(request, PromptOptionGap.MissingLabel, emptyList())
                return null
            }
            val player =
                blockingInteractions.etbPayLifeOptional(
                    bridge.projectionStateSnapshot(),
                    counter,
                    interaction,
                    ForgeCardId(card.id),
                    data,
                    abilityGrpId,
                    stateProjectionEnvironment.cardProto,
                )
            val content = player.bundle.messages.first { it.hasGameStateMessage() }
            return PreparedViewerCut(
                player,
                routes.map { (viewer) ->
                    val own = viewer.seatId.value == seatId
                    val messages = if (own) player.bundle.messages else listOf(content.withoutRequest(viewer.seatId))
                    ViewerBatches(viewer.seatId, listOf(messages))
                },
                checkNotNull(player.transition),
                player.closesPlaybackFrame,
                player.bundle.actionGameStateId,
            )
        }
        if (interaction.customPromptId == PromptIds.OPTIONAL_UNTAP_FOR_TURN) {
            return optionalUntapForTurnBundle(prepareViewerPromptProjection(game, counter, routes), counter, interaction)
        }
        val projectedSourceCard = sourceCard ?: interaction.sourceId?.let(bridge::findCard)
        val transientSourceCard =
            projectedSourceCard?.let { card ->
                bridge
                    .editProjection(bridge.projectionStateSnapshot()) {
                        SnapshotCapture.captureBoundCard(card, game, bridge)
                    }.first
            }
        val intent =
            transientSourceCard
                ?.let { ViewerProjectionIntent.of(listOf(ProjectionSupplement.PreStackSpell(it))) }
                ?: ViewerProjectionIntent.EMPTY
        val frame = prepareViewerPromptProjection(game, counter, routes, intent)
        val playerResult = frame.fold.viewers[frame.playerIndex].result
        val stateMessages = stateOnlyMessages(playerResult.gsm, frame.playerInput.events.events, counter)
        val player =
            interaction.commanderReturn?.let { context ->
                commanderOptionalInteractionBundle(
                    playerResult,
                    counter,
                    interaction,
                    context,
                    frame.fold.transition,
                    stateMessages,
                )
            } ?: blockingInteractions.snapshotOptional(
                stateMessages,
                counter,
                interaction,
                frame.fold.transition,
            )
        return PreparedViewerCut(
            player,
            frame.outputs(player.bundle.messages),
            checkNotNull(player.transition),
            player.closesPlaybackFrame,
            player.bundle.actionGameStateId,
        )
    }

    private fun optionalUntapForTurnBundle(
        frame: ViewerPromptProjection,
        counter: LogicalSequencePlanner,
        interaction: BlockingInteraction.Optional,
    ): PreparedViewerCut<BlockingInteractionMaterializer.Prepared> {
        // Each choice uses the untap step, including when several permanents ask in the same step.
        val turnInfo =
            GsmFrame
                .from(frame.playerInput.snapshot)
                .turnInfo()
                .toBuilder()
                .clearPriorityPlayer()
                .setDecisionPlayer(seatId)
                .build()
        val pending =
            frame.fold.viewers[frame.playerIndex]
                .result.gsm
                .toBuilder()
                .setTurnInfo(turnInfo)
                .setPendingMessageCount(1)
                .build()
        val next = frame.fold.transition.nextState
        val decider = SeatId(seatId)
        val cursor = next.viewerCursors.getValue(decider)
        val full = checkNotNull(cursor.fullState).toBuilder().setTurnInfo(turnInfo).build()
        val transition =
            frame.fold.transition.copy(
                nextState = next.copy(viewerCursors = next.viewerCursors + (decider to cursor.copy(fullState = full))),
            )
        val player = blockingInteractions.snapshotOptional(emptyList(), counter, interaction, transition, untapState = pending)
        return PreparedViewerCut(player, frame.outputs(player.bundle.messages), transition, frame.closesPlaybackFrame, frame.gameStateId)
    }

    internal fun generalOptionalInteractionBundle(
        counter: LogicalSequencePlanner,
        interaction: BlockingInteraction.Optional,
    ): BlockingInteractionMaterializer.Prepared =
        blockingInteractions.generalOptional(bridge.projectionStateSnapshot(), counter, interaction)

    /** The state that introduces another player's request, for a [viewer] to whom no request follows. */
    private fun GREToClientMessage.withoutRequest(viewer: SeatId): GREToClientMessage =
        toBuilder()
            .clearSystemSeatIds()
            .addSystemSeatIds(viewer.value)
            .apply { gameStateMessageBuilder.clearPendingMessageCount() }
            .build()

    private fun commanderOptionalInteractionBundle(
        compiled: StateProjectionCompiler.Result,
        counter: LogicalSequencePlanner,
        interaction: BlockingInteraction.Optional,
        context: CommanderReturnPromptContext,
        transition: ProjectionTransition,
        stateMessages: List<GREToClientMessage>,
    ): BlockingInteractionMaterializer.Prepared {
        val tentative = transition.nextState.copy(revision = transition.expectedRevision)
        val gameStateId = counter.nextGsId()
        val (bundle, next) =
            bridge.editProjection(tentative) { editor ->
                val snap = compiled.projectionSnapshot.withGameStateId(gameStateId)
                val actions = ActionMapper.buildFromSnapshot(seatId, snap, bridge, compiled.output.activationOccurrences)
                blockingInteractions.commanderOptional(
                    stateMessages,
                    snap,
                    actions,
                    gameStateId,
                    counter,
                    interaction,
                    context,
                    editor,
                    bridge.cardProto,
                )
            }
        return BlockingInteractionMaterializer.Prepared(
            bundle = bundle,
            transition = transition.copy(nextState = next),
            closesPlaybackFrame = true,
        )
    }

    private fun stateOnlyMessages(
        gsm: GameStateMessage,
        events: List<GameEvent>,
        counter: LogicalSequencePlanner,
    ): List<GREToClientMessage> =
        listOf(
            makeGRE(GREMessageType.GameStateMessage_695e, gsm.gameStateId, counter.nextMsgId()) {
                it.gameStateMessage = gsm
            },
        ) + coinFlipPromptMessages(events, gsm.gameStateId, counter) +
            listOf(buildEchoDiffGsm(counter, gsm.update))

    internal fun commanderPromptCleanup(
        game: Game,
        counter: LogicalSequencePlanner,
        context: CommanderReturnPromptContext,
        beforeMaterialization: (() -> Unit)? = null,
    ): BlockingInteractionMaterializer.Prepared {
        val prior = bridge.projectionStateSnapshot()
        val gameStateId = counter.nextGsId()
        beforeMaterialization?.invoke()
        val (snap, frameProjection) =
            bridge.editProjection(prior) { GsmSnapshot.capture(game, bridge, matchId, gameStateId) }
        return blockingInteractions.commanderCleanup(
            frameProjection.copy(revision = prior.revision),
            snap,
            gameStateId,
            counter,
            context,
        )
    }

    internal fun cardNameInteractionBundle(
        counter: LogicalSequencePlanner,
        interaction: BlockingInteraction.CardName,
    ): BlockingInteractionMaterializer.Prepared =
        CardNameInteractionMaterializer.prepare(seatId, bridge.projectionStateSnapshot(), counter, interaction)

    /**
     * The name request with the hand this seat was just shown, or without the one an earlier choice showed;
     * null when neither is there and the request needs no new state.
     */
    internal fun cardNameWithReveal(
        game: Game,
        counter: LogicalSequencePlanner,
        interaction: BlockingInteraction.CardName,
        routes: List<ViewerRoute>,
    ): PreparedViewerCut<BlockingInteractionMaterializer.Prepared>? {
        val facts = bridge.materializePromptProjectionFacts()
        val reveal = facts.reveals.firstOrNull { it.key.seatId.value == seatId }
        if (reveal == null &&
            bridge
                .projectionStateSnapshot()
                .revealProxies.entries
                .isEmpty()
        ) {
            return null
        }
        val promptFacts = reveal?.let { facts.withClaimedReveal(it.key) } ?: facts
        val projected = prepareViewerPromptProjection(game, counter, routes, promptFacts = promptFacts)
        // A token still entering is in no zone, so the projection has not given it an id.
        val transition = projected.fold.transition
        val identities = transition.nextState.editor()
        identities.identities.getOrAlloc(interaction.sourceId)
        val nextState = identities.freeze().copy(revision = transition.nextState.revision)
        val frame = projected.copy(fold = projected.fold.copy(transition = transition.copy(nextState = nextState)))
        return finishSettledPrompt(
            frame,
            counter,
            { context ->
                CardNameInteractionMaterializer.prepared(
                    seatId,
                    counter,
                    interaction,
                    context.requiredInstanceId(interaction.sourceId, "Card name source"),
                    context.gameState
                        .toBuilder()
                        .setPendingMessageCount(1)
                        .build(),
                    frame.fold.transition,
                    frame.closesPlaybackFrame,
                )
            },
            { it.bundle.messages },
        )
    }

    internal fun openingHandActionsBundle(
        game: Game,
        counter: LogicalSequencePlanner,
        interaction: BlockingInteraction.OpeningHandActions,
    ): BlockingInteractionMaterializer.Prepared =
        blockingInteractions.openingHandActions(
            bridge.projectionStateSnapshot(),
            counter,
            interaction.offers.map { offer ->
                val card = checkNotNull(game.findById(offer.sourceId.value)) { "Opening-hand card is not in the game" }
                OpeningHandOffer(
                    offer.sourceId,
                    bridge.cardGrpId(card) ?: 0,
                    bridge.openingHandAbilityGrpId(card.name) ?: 0,
                )
            },
        )

    internal fun numericInteractionBundle(
        counter: LogicalSequencePlanner,
        interaction: BlockingInteraction.Numeric,
    ): BlockingInteractionMaterializer.Prepared {
        val reduction = interaction.genericXReduction
        val instruction =
            if (bridge.engineSettings.costChoicePresentation == CostChoicePresentation.ForgeText && reduction != null && reduction > 0) {
                "Cost reduction covers $reduction generic mana of the X cost."
            } else {
                interaction.instruction
            }
        return blockingInteractions.numeric(bridge.projectionStateSnapshot(), counter, interaction, instruction)
    }

    internal fun damageInteractionBundle(
        counter: LogicalSequencePlanner,
        interaction: BlockingInteraction.Damage,
        blockerLethal: Map<ForgeCardId, Int>,
    ): BlockingInteractionMaterializer.Prepared =
        blockingInteractions.damage(bridge.projectionStateSnapshot(), counter, interaction, blockerLethal)

    internal fun damageAssignmentConfirmation(counter: LogicalSequencePlanner): BundleResult =
        blockingInteractions.damageConfirmation(counter)

    internal fun preparePhaseTransitionDiff(
        game: Game,
        counter: LogicalSequencePlanner,
        priorityActions: ActionsAvailableReq? = null,
        includePriorityPrompt: Boolean = true,
        priorProjection: ProjectionState = bridge.projectionStateSnapshot(),
    ): ActionWindowPrepared {
        val compiled =
            if (priorityActions == null) {
                val input =
                    frameInput(
                        game,
                        counter,
                        revealForSeat = null,
                        eventsOverride = FrameEventLog.EMPTY,
                        priorProjectionOverride = priorProjection,
                    ) { _, _ -> GameStateUpdate.SendAndRecord }
                compileFrame(input)
            } else {
                null
            }
        val sourceMessages =
            compiled
                ?.let {
                    listOf(
                        makeGRE(GREMessageType.GameStateMessage_695e, it.gsm.gameStateId, counter.nextMsgId()) { message ->
                            message.gameStateMessage = it.gsm
                        },
                    )
                }.orEmpty()
        val tentative = compiled?.transition?.let { it.nextState.copy(revision = it.expectedRevision) } ?: priorProjection
        val (result, next) =
            bridge.editProjection(tentative) {
                val fallback =
                    compiled?.let {
                        ActionMapper.buildProjectionFromSnapshot(
                            seatId,
                            it.projectionSnapshot,
                            bridge,
                            activationOccurrences = it.output.activationOccurrences,
                        )
                    }
                buildPhaseTransitionDiff(
                    game,
                    counter,
                    priorityActions,
                    includePriorityPrompt,
                    fallback,
                    compiled?.projectionSnapshot,
                    viewerPriorPhase = priorProjection.viewerCursors[SeatId(seatId)]?.previousSnapshot?.phase,
                )
            }
        val viewerSeatId = SeatId(seatId)
        val priorCursor = next.viewerCursors[viewerSeatId] ?: ViewerProjectionCursor()
        val fullState =
            priorCursor.fullState?.let { retained ->
                result.bundle.messages
                    .asSequence()
                    .filter { it.hasGameStateMessage() }
                    .map { it.gameStateMessage }
                    .fold(retained) { baseline, diff -> baseline.applyDiff(diff) }
                    .toBuilder()
                    .setGameStateId(checkNotNull(result.bundle.actionGameStateId))
                    .build()
            }
        return ActionWindowPrepared(
            result.bundle.copy(messages = sourceMessages + result.bundle.messages),
            ProjectionTransition(
                expectedRevision = priorProjection.revision,
                acknowledgements = compiled?.transition?.acknowledgements ?: ProjectionAcknowledgements(),
                nextState =
                    next.copy(
                        viewerCursors =
                            next.viewerCursors +
                                (
                                    viewerSeatId to
                                        priorCursor.copy(
                                            previousSnapshot = result.snapshot,
                                            fullState = fullState,
                                        )
                                ),
                    ),
            ),
        )
    }

    private data class PhaseTransitionResult(
        val bundle: BundleResult,
        val snapshot: GsmSnapshot,
    )

    private fun buildPhaseTransitionDiff(
        game: Game,
        counter: LogicalSequencePlanner,
        priorityActions: ActionsAvailableReq?,
        includePriorityPrompt: Boolean,
        fallback: ActionMapper.ActionProjection? = null,
        snapshot: GsmSnapshot? = null,
        viewerPriorPhase: PhaseSnapshot? = null,
    ): PhaseTransitionResult {
        val nextGs = counter.nextGsId()
        val snap = snapshot?.withGameStateId(nextGs) ?: GsmSnapshot.capture(game, bridge, matchId, nextGs)

        val frame = GsmFrame.from(snap)
        val stepAnnounced = snap.phase.continuesStepOf(viewerPriorPhase)
        // Naive actions: always show human's full hand (Cast/Play) regardless of phase.
        // Client expects Cast/Play actions embedded regardless of current phase (cosmetic only;
        // actual priority gating uses ActionsAvailableReq sent when human gets priority).
        val priorityProjection = fallback
        val projectedPriority = priorityActions ?: checkNotNull(priorityProjection).actions
        val actions = priorityActions ?: ActionMapper.buildNaiveActionsFromSnapshot(seatId, snap, bridge)
        val actionOffers = priorityProjection?.offers ?: emptyList()

        // Message 1: SendHiFi + gameInfo, with the step's PhaseOrStepModified unless the viewer already has it
        val gs1 =
            GsmBuilder.buildTransitionState(
                nextGs,
                matchId,
                bridge,
                frame,
                snap = snap,
                isStageTransition = true,
                actions = actions,
                actionSeatId = seatId,
                announceStep = !stepAnnounced,
            )
        val msg1 =
            makeGRE(GREMessageType.GameStateMessage_695e, nextGs, counter.nextMsgId()) {
                it.gameStateMessage = gs1
            }

        // Message 2: SendHiFi echo (turnInfo + actions, no annotations)
        val echoGs = counter.nextGsId()
        val echoBuilder =
            GameStateMessage
                .newBuilder()
                .setType(GameStateType.Diff)
                .setGameStateId(echoGs)
                .setTurnInfo(frame.turnInfo())
                .setUpdate(GameStateUpdate.SendHiFi)
        embedActions(echoBuilder, actions, seatId, pending = false)
        val msg2 =
            makeGRE(GREMessageType.GameStateMessage_695e, echoGs, counter.nextMsgId()) {
                it.gameStateMessage = echoBuilder.build()
            }

        // Message 3: SendAndRecord commit; message 1 already carried any step row.
        val commitGs = counter.nextGsId()
        val commitBuilder =
            GameStateMessage
                .newBuilder()
                .setType(GameStateType.Diff)
                .setGameStateId(commitGs)
                .setTurnInfo(frame.turnInfo())
                .addAllTimers(PlayerMapper.buildTimers(snap.seats.map { it.seatId.value }))
                .setUpdate(GameStateUpdate.SendAndRecord)
        embedActions(commitBuilder, actions, seatId, pending = includePriorityPrompt)
        val msg3 =
            makeGRE(GREMessageType.GameStateMessage_695e, commitGs, counter.nextMsgId()) {
                it.gameStateMessage = commitBuilder.build()
            }

        val messages = mutableListOf(msg1, msg2, msg3)
        if (includePriorityPrompt) {
            messages +=
                makeGRE(GREMessageType.PromptReq, commitGs, counter.nextMsgId()) {
                    it.setPrompt(Prompt.newBuilder().setPromptId(PromptIds.STARTING_PLAYER).build())
                }
            messages +=
                makeGRE(GREMessageType.ActionsAvailableReq_695e, commitGs, counter.nextMsgId()) {
                    it.actionsAvailableReq = projectedPriority
                    it.setPrompt(Prompt.newBuilder().setPromptId(PromptIds.PASS_PRIORITY).build())
                }
        }

        return PhaseTransitionResult(
            BundleResult(
                messages,
                actionOffers = actionOffers,
                actionGameStateId = commitGs,
                offerAccounting = priorityProjection?.accounting,
            ),
            snap,
        )
    }

    /** Embed stripped-down actions from ActionsAvailableReq into a GSM builder. */
    private fun embedActions(
        builder: GameStateMessage.Builder,
        actions: ActionsAvailableReq,
        seatId: Int,
        pending: Boolean = true,
    ) {
        if (pending) builder.setPendingMessageCount(1)
        for (action in actions.actionsList) {
            builder.addActions(
                ActionInfo
                    .newBuilder()
                    .setSeatId(seatId)
                    .setAction(ActionMapper.stripActionForGsm(action)),
            )
        }
    }

    /**
     * Echo-back bundle for iterative attacker toggle: thin Diff with base creature
     * objects + fresh DeclareAttackersReq.
     *
     * Selected echo objects carry Declared combat state and the provisional target.
     * The refreshed DeclareAttackersReq carries the matching selectedDamageRecipient.
     *
     * @param selectedAttackerIds instanceIds currently selected as attackers
     * @param allLegalAttackerIds all instanceIds eligible to attack (for deselect detection)
     */
    internal fun prepareEchoAttackers(
        game: Game,
        counter: LogicalSequencePlanner,
        selectedAttackerIds: List<Int>,
        allLegalAttackerIds: Collection<Int>,
        selectedAttackAlternatives: Map<Int, Int> = emptyMap(),
        selectedDamageRecipients: Map<Int, DamageRecipient> = emptyMap(),
        presentationActions: ActionsAvailableReq,
        combatant: ForgePlayerId? = null,
    ): ActionWindowPrepared {
        val attacker = combatantPlayer(game, combatant)
        return prepareCombatEcho(
            game,
            counter,
            allLegalAttackerIds,
            GREMessageType.DeclareAttackersReq_695e,
            presentationActions,
            attacker,
            provisionalAttackTargets = selectedDamageRecipients.filterKeys { it in selectedAttackerIds },
        ) {
            val req =
                RequestBuilder.buildDeclareAttackersReq(
                    attacker,
                    bridge,
                    committedAttackerIds = selectedAttackerIds.toSet(),
                    committedAttackAlternatives = selectedAttackAlternatives,
                    committedDamageRecipients = selectedDamageRecipients,
                )
            val configureRequest: (GREToClientMessage.Builder) -> Unit = {
                it.declareAttackersReq = req
                it.setPrompt(Prompt.newBuilder().setPromptId(PromptIds.DECLARE_ATTACKERS).build())
            }
            configureRequest
        }
    }

    internal fun prepareDeclareAttackers(
        game: Game,
        counter: LogicalSequencePlanner,
        prebuiltReq: DeclareAttackersReq? = null,
    ): ActionWindowPrepared {
        val input =
            frameInput(
                game,
                counter,
                revealForSeat = null,
                eventsOverride = null,
            ) { snap, _ -> StateMapper.resolveUpdateType(snap, seatId) }
        val diff = prepareFrameInputLocked(input)
        val tentative =
            diff.result.transition.nextState
                .copy(revision = diff.result.transition.expectedRevision)
        val (projected, next) =
            bridge.editProjection(tentative) {
                val req = prebuiltReq ?: RequestBuilder.buildDeclareAttackersReq(combatantPlayer(game, null), bridge)
                promptRequestBundle(diff, counter, diff.result.gsm, GREMessageType.DeclareAttackersReq_695e) {
                    it.declareAttackersReq = req
                    it.setPrompt(Prompt.newBuilder().setPromptId(PromptIds.DECLARE_ATTACKERS).build())
                }.copy(actionGameStateId = diff.gameStateId) to ActionMapper.buildNaiveActionsFromSnapshot(seatId, diff.snap, bridge)
            }
        return ActionWindowPrepared(
            projected.first,
            diff.result.transition.copy(nextState = next),
            closesPlaybackFrame = true,
            presentationActions = projected.second,
        )
    }

    /**
     * Echo-back for iterative blocker toggle: thin Diff GSM with provisional
     * blocker state on toggled creatures + fresh DeclareBlockersReq.
     *
     * Same pattern as [echoAttackersBundle] — engine's combat object doesn't
     * track provisional blocker selections during iterative declaration.
     */
    internal fun prepareEchoBlockers(
        game: Game,
        counter: LogicalSequencePlanner,
        blockAssignments: Map<Int, List<Int>>,
        allLegalBlockerIds: Collection<Int>,
        presentationActions: ActionsAvailableReq,
        combatant: ForgePlayerId? = null,
    ): ActionWindowPrepared {
        val defender = combatantPlayer(game, combatant)
        return prepareCombatEcho(
            game,
            counter,
            allLegalBlockerIds,
            GREMessageType.DeclareBlockersReq_695e,
            presentationActions,
            defender,
            provisionalBlockAssignments = blockAssignments,
        ) {
            // Re-prompt with each blocker's assignments; a full blocker offers no more attackers
            val req =
                RequestBuilder.buildDeclareBlockersReq(
                    game,
                    defender,
                    bridge,
                    blockerAssignments = blockAssignments,
                )
            val configureRequest: (GREToClientMessage.Builder) -> Unit = {
                it.declareBlockersReq = req
                it.setPrompt(Prompt.newBuilder().setPromptId(PromptIds.ORDER_BLOCKERS).build())
            }
            configureRequest
        }
    }

    /** Apply the selected but not yet declared block or attack to a provisional combat row. */
    private fun GameObjectInfo.withProvisionalCombatState(
        blockedAttackerIds: List<Int>?,
        attackRecipient: DamageRecipient?,
    ): GameObjectInfo =
        when {
            !blockedAttackerIds.isNullOrEmpty() ->
                toBuilder()
                    .setBlockState(BlockState.Declared_aa2d)
                    .setBlockInfo(BlockInfo.newBuilder().addAllAttackerIds(blockedAttackerIds))
                    .build()
            attackRecipient != null -> {
                val target =
                    when (attackRecipient.type) {
                        DamageRecType.Player_a0e5 -> attackRecipient.playerSystemSeatId
                        DamageRecType.PlanesWalker -> attackRecipient.planeswalkerInstanceId
                        else -> error("Unsupported provisional attack recipient")
                    }
                toBuilder()
                    .setAttackState(AttackState.Declared_a3a9)
                    .setAttackInfo(AttackInfo.newBuilder().setTargetId(target))
                    .build()
            }
            else -> this
        }

    private fun prepareCombatEcho(
        game: Game,
        counter: LogicalSequencePlanner,
        includedInstanceIds: Collection<Int>,
        requestType: GREMessageType,
        presentationActions: ActionsAvailableReq,
        combatant: Player,
        provisionalBlockAssignments: Map<Int, List<Int>> = emptyMap(),
        provisionalAttackTargets: Map<Int, DamageRecipient> = emptyMap(),
        buildRequestConfig: () -> (GREToClientMessage.Builder) -> Unit,
    ): ActionWindowPrepared {
        val prior = bridge.projectionStateSnapshot()
        val (bundle, next) =
            bridge.editProjection(prior) {
                val nextGs = counter.nextGsId()
                val snap = GsmSnapshot.capture(game, bridge, matchId, nextGs)
                val committedEffects = prior.effects.effects

                // Provisional combat objects reflect the selection before Forge accepts the declaration.
                val objects = mutableListOf<GameObjectInfo>()
                for (card in combatant.getZone(ForgeZoneType.Battlefield).cards) {
                    if (!card.isCreature) continue
                    val fid = ForgeCardId(card.id)
                    val iid = bridge.getOrAllocInstanceId(fid).value
                    if (iid !in includedInstanceIds) continue
                    val cardSnap = snap.objects[fid] ?: continue
                    // A face-down row is private to its controller, so another player's face-down creature keeps no echo row.
                    if (cardSnap.isFaceDown && cardSnap.controller.value != seatId) continue

                    objects.add(
                        ObjectMapper
                            .buildProvisionalCombatObject(
                                cardSnap,
                                iid,
                                ZoneIds.BATTLEFIELD,
                                ownerSeatId = cardSnap.owner.value,
                                cardProto = bridge.cardProto,
                                parentLinkage = snap.boundCards[fid]?.parentLinkage,
                                keywordGrants = committedEffects.keywordGrantsFor(iid),
                                grantedAbilities = committedEffects.grantedAbilitiesFor(iid),
                            ).withProvisionalCombatState(provisionalBlockAssignments[iid], provisionalAttackTargets[iid]),
                    )
                }

                // Cumulative turn-level actions (Cast, Play, ActivateMana, Activate).
                // Client expects echo GSMs to include this running log.
                val gsmBuilder =
                    GameStateMessage
                        .newBuilder()
                        .setType(GameStateType.Diff)
                        .setGameStateId(nextGs)
                        .addAllGameObjects(objects)
                        .setUpdate(GameStateUpdate.SendAndRecord)
                embedActions(gsmBuilder, presentationActions, seatId, pending = false)

                val msg1 =
                    makeGRE(GREMessageType.GameStateMessage_695e, nextGs, counter.nextMsgId()) {
                        it.gameStateMessage = gsmBuilder.build()
                    }

                val configureRequest = buildRequestConfig()
                val msg2 = makeGRE(requestType, nextGs, counter.nextMsgId(), configureRequest)

                BundleResult(listOf(msg1, msg2), actionGameStateId = nextGs)
            }
        return ActionWindowPrepared(bundle, ProjectionTransition(prior.revision, next))
    }

    /**
     * The player whose creatures a combat declaration covers. A delegated declaration
     * names that player; without one the receiving seat declares its own combatants.
     */
    private fun combatantPlayer(
        game: Game,
        combatant: ForgePlayerId?,
    ): Player =
        if (combatant == null) {
            checkNotNull(bridge.getPlayer(SeatId(seatId))) { "No player for seat $seatId" }
        } else {
            game.players.single { it.id == combatant.value }
        }

    internal fun prepareDeclareBlockers(
        game: Game,
        counter: LogicalSequencePlanner,
    ): ActionWindowPrepared {
        val input =
            frameInput(
                game,
                counter,
                revealForSeat = null,
                eventsOverride = null,
            ) { snap, _ -> StateMapper.resolveUpdateType(snap, seatId) }
        val diff = prepareFrameInputLocked(input)
        val tentative =
            diff.result.transition.nextState
                .copy(revision = diff.result.transition.expectedRevision)
        val (projected, next) =
            bridge.editProjection(tentative) {
                val req = RequestBuilder.buildDeclareBlockersReq(game, combatantPlayer(game, null), bridge)
                promptRequestBundle(diff, counter, diff.result.gsm, GREMessageType.DeclareBlockersReq_695e) {
                    it.declareBlockersReq = req
                    it.setPrompt(Prompt.newBuilder().setPromptId(PromptIds.ORDER_BLOCKERS).build())
                }.copy(actionGameStateId = diff.gameStateId) to ActionMapper.buildNaiveActionsFromSnapshot(seatId, diff.snap, bridge)
            }
        return ActionWindowPrepared(
            projected.first,
            diff.result.transition.copy(nextState = next),
            closesPlaybackFrame = true,
            presentationActions = projected.second,
        )
    }

    /** Prepare, but do not install, one coordinator-owned targeting window. */
    internal fun prepareTargetingWindow(
        game: Game,
        counter: LogicalSequencePlanner,
        window: TargetingWindowValue,
        transientSourceCard: BoundCard? = null,
        routes: List<ViewerRoute>,
        kind: TargetingInteractionKind = TargetingInteractionKind.Targeting,
    ): PreparedViewerCut<TargetingWindowMaterializer.Prepared> {
        val intent = ViewerProjectionIntent.of(targetingSupplements(window, transientSourceCard, kind))
        val frame = prepareViewerPromptProjection(game, counter, routes, intent)
        return finishViewerPrompt(
            frame,
            { gsm, gameStateId, transition ->
                targetingWindows.initial(gsm, gameStateId, counter, transition.nextState, transition, window)
            },
            { it.bundle.messages },
        )
    }

    private fun prepareViewerPromptProjection(
        game: Game,
        counter: LogicalSequencePlanner,
        routes: List<ViewerRoute>,
        intent: ViewerProjectionIntent = ViewerProjectionIntent.EMPTY,
        intentForViewer: (ProjectionViewer) -> ViewerProjectionIntent = { intent },
        promptFacts: PromptProjectionFacts? = null,
        revealPlayerCards: Boolean = false,
        requirePlayer: Boolean = true,
        fullState: Boolean = false,
        updateType: (GsmSnapshot, FrameEventLog) -> GameStateUpdate = { _, _ -> GameStateUpdate.Send },
    ): ViewerPromptProjection {
        val gameStateId = counter.nextGsId()
        val observation =
            stateFrameInputCapture.captureNeutral(
                game = game,
                gameStateId = gameStateId,
                revealForSeat = null,
                events = StateFrameInputCapture.Events.CloseBundleFrame,
                promptFactsOverride = promptFacts,
            )
        val playerIndex = routes.indexOfFirst { it.viewer.role == ProjectionViewerRole.Player }
        if (requirePlayer) require(playerIndex >= 0) { "A state-bearing prompt requires one Player viewer" }
        val inputs =
            routes.map { route ->
                val viewer = route.viewer
                StateProjectionCompiler.ViewerInput(
                    observation.frame.forViewer(
                        viewingSeatId = viewer.seatId.value,
                        previousSnapshot =
                            if (fullState) {
                                null
                            } else {
                                observation.priorProjection.viewerCursors[viewer.seatId]
                                    ?.previousSnapshot
                            },
                        updateType = updateType(observation.frame.snapshot, observation.frame.events),
                        revealForSeat = viewer.seatId.value.takeIf { revealPlayerCards && viewer.role.seesSeatPrivateCards },
                    ),
                    intentForViewer(viewer).let { viewerIntent ->
                        ViewerProjectionIntent.of(
                            supplements =
                                listOfNotNull(
                                    observation.frame.snapshot.stack.resolvingEntry
                                        ?.let(ProjectionSupplement::ResolutionStarted),
                                ) +
                                    viewerIntent.supplements,
                            privateCardPrompt = viewerIntent.privateCardPrompt,
                            orderPrompt = viewerIntent.orderPrompt,
                        )
                    },
                    role = viewer.role,
                )
            }
        val fold = StateProjectionCompiler.compileViewers(stateProjectionEnvironment, observation.priorProjection, inputs)
        val selectedPlayerIndex = playerIndex.coerceAtLeast(0)
        return ViewerPromptProjection(
            gameStateId,
            selectedPlayerIndex,
            routes,
            inputs[selectedPlayerIndex].input,
            fold,
            observation.closesPlaybackFrame,
        )
    }

    private fun <T> finishViewerPrompt(
        frame: ViewerPromptProjection,
        prepare: (GameStateMessage, Int, ProjectionTransition) -> T,
        messages: (T) -> List<GREToClientMessage>,
    ): PreparedViewerCut<T> {
        val result = frame.fold.viewers[frame.playerIndex].result
        val player = prepare(result.gsm, frame.gameStateId, frame.fold.transition)
        return PreparedViewerCut(
            player,
            frame.outputs(messages(player)),
            frame.fold.transition,
            frame.closesPlaybackFrame,
            frame.gameStateId,
        )
    }

    private fun <T> finishSettledPrompt(
        frame: ViewerPromptProjection,
        counter: LogicalSequencePlanner,
        prepare: (SettledPromptMaterializationContext) -> T,
        messages: (T) -> List<GREToClientMessage>,
        gameState: (GameStateMessage) -> GameStateMessage = { it },
    ): PreparedViewerCut<T> =
        finishViewerPrompt(
            frame,
            { gsm, gameStateId, transition ->
                prepare(
                    SettledPromptMaterializationContext(
                        gameState(gsm),
                        gameStateId,
                        counter,
                        transition.nextState,
                        transition,
                        seatId,
                    ),
                )
            },
            messages,
        )

    internal fun prepareTargetingRePrompt(
        counter: LogicalSequencePlanner,
        projection: ProjectionState,
        window: TargetingWindowValue,
        selectedOptionIndices: Set<Int>,
        legalOptionIndices: Set<Int>,
    ): TargetingWindowMaterializer.Prepared =
        targetingWindows.rePrompt(counter, projection, window, selectedOptionIndices, legalOptionIndices)

    internal fun prepareTargetingSubmit(
        counter: LogicalSequencePlanner,
        prior: ProjectionState,
        sourceInstanceId: InstanceId?,
        casterSeatId: SeatId,
    ): TargetingWindowMaterializer.Prepared = targetingWindows.submit(counter, prior, sourceInstanceId, casterSeatId)

    /** Prepare, but do not install, one coordinator-owned library-search window. */
    internal fun prepareSearchWindow(
        game: Game,
        counter: LogicalSequencePlanner,
        window: SearchWindowValue,
        routes: List<ViewerRoute>,
    ): PreparedViewerCut<SettledPromptMaterialization> {
        requireChooserPrompted(routes)
        val pendingSubmittedTargets = bridge.viewerProjectionCursor(SeatId(seatId)).pendingSubmittedTargets
        val supplements =
            buildList {
                pendingSubmittedTargets?.let {
                    add(ProjectionSupplement.SubmitPendingTargets(it.spellInstanceId, it.casterSeatId, it.version))
                }
                window.source
                    ?.takeIf { it.abilityOnStack && it.forgeAbilityId != 0 }
                    ?.let { add(ProjectionSupplement.ReserveTriggeredAbility(it.forgeAbilityId)) }
            }
        val frame =
            prepareViewerPromptProjection(
                game,
                counter,
                routes,
                intentForViewer = { viewer ->
                    ViewerProjectionIntent.of(
                        supplements.filterNot { it is ProjectionSupplement.SubmitPendingTargets && !isChooser(viewer) },
                        privateCardPrompt =
                            if (isChooser(viewer)) {
                                PrivateCardPromptProjection.of(window.libraryCardIds + window.handCardIds, null)
                            } else {
                                null
                            },
                    )
                },
                updateType = { snap, events -> resolveFrameUpdateType(snap, events) },
            )
        return finishSettledPrompt(
            frame,
            counter,
            { context ->
                val stateMessages = stateOnlyMessages(context.gameState, emptyList(), context.sequence)
                searchWindows.initial(stateMessages, context.atCurrentGameState(), window)
            },
            { it.bundle.messages },
        )
    }

    internal fun prepareSearchBaselineReset(prior: ProjectionState): ProjectionTransition = searchWindows.resetBaseline(prior)

    /** Prepare, but do not install, one coordinator-owned competing-replacement window. */
    internal fun prepareReplacementWindow(
        game: Game,
        counter: LogicalSequencePlanner,
        window: ReplacementWindowValue,
        routes: List<ViewerRoute>,
    ): PreparedViewerCut<SettledPromptMaterialization> {
        val frame = prepareViewerPromptProjection(game, counter, routes)
        return finishSettledPrompt(
            frame,
            counter,
            { context -> replacementWindows.prepare(context, window) },
            { it.bundle.messages },
        )
    }

    /**
     * Prepare, but do not install, the optional-cost request of a spell cast while another spell or
     * ability resolves. Forge asks before it moves the spell, so the rows name it where it is.
     */
    internal fun prepareResolutionCastCostWindow(
        game: Game,
        counter: LogicalSequencePlanner,
        window: leyline.bridge.handoff.ResolutionCastCostWindowValue,
        routes: List<ViewerRoute>,
    ): PreparedViewerCut<SettledPromptMaterialization> {
        val frame = prepareViewerPromptProjection(game, counter, routes)
        return finishSettledPrompt(
            frame,
            counter,
            { context ->
                val request =
                    CastingTimeOptionsBuilder.buildOptionalCostCastingTimeOptionsReq(
                        instanceId = context.requiredInstanceId(window.spellForgeCardId, "Optional-cost spell"),
                        optionalCosts = window.entries,
                        playerIdToPrompt = context.seatId,
                        baseManaCost = window.baseManaCost,
                        settings = bridge.engineSettings,
                    )
                val messages =
                    listOf(
                        context.message(GREMessageType.GameStateMessage_695e) {
                            it.gameStateMessage =
                                context.gameState
                                    .toBuilder()
                                    .setPendingMessageCount(1)
                                    .build()
                        },
                        context.message(GREMessageType.CastingTimeOptionsReq_695e) {
                            it.castingTimeOptionsReq = request
                            it.prompt = Prompt.newBuilder().setPromptId(PromptIds.CASTING_TIME_OPTIONS).build()
                            it.allowCancel = AllowCancel.Abort
                            it.allowUndo = true
                        },
                    )
                context.prepared(messages, awaitedRequest = messages.last())
            },
            { it.bundle.messages },
        )
    }

    /** Prepare, but do not install, one coordinator-owned ordered-card window. */
    internal fun prepareOrderWindow(
        game: Game,
        counter: LogicalSequencePlanner,
        window: OrderWindowValue,
        routes: List<ViewerRoute>,
    ): PreparedViewerCut<SettledPromptMaterialization> {
        requireChooserPrompted(routes)
        val orderPrompt =
            OrderPromptProjection.of(
                window.candidates.map { it.forgeCardId },
                window.sourceForgeCardId,
                window.move?.let { OrderZoneMoveFact.of(it.seatId, it.forgeCardIds, it.putOnTop) },
            )
        val frame =
            prepareViewerPromptProjection(
                game,
                counter,
                routes,
                intentForViewer = { viewer ->
                    // A staged hand-to-library move is public; its card objects stay with the chooser in the compiler.
                    ViewerProjectionIntent.of(orderPrompt = orderPrompt.takeIf { window.move != null || isChooser(viewer) })
                },
            )
        return finishSettledPrompt(
            frame,
            counter,
            { context -> orderWindows.prepare(context, window) },
            { it.bundle.messages },
        )
    }

    /** Prepare, but do not install, one coordinator-owned divided-allocation window. */
    internal fun prepareDistributionWindow(
        game: Game,
        counter: LogicalSequencePlanner,
        window: DistributionWindowValue,
        routes: List<ViewerRoute>,
    ): PreparedViewerCut<SettledPromptMaterialization> {
        val intent =
            ViewerProjectionIntent.of(
                supplements =
                    listOfNotNull(
                        window.sourceForgeAbilityId
                            .takeIf { !window.sourceIsCard && it != 0 }
                            ?.let { ProjectionSupplement.ReserveTriggeredAbility(it) },
                    ),
            )
        val frame = prepareViewerPromptProjection(game, counter, routes, intent)
        return finishSettledPrompt(
            frame,
            counter,
            { context -> distributionWindows.prepare(context, window) },
            { it.bundle.messages },
        )
    }

    /** Prepare, but do not install, one coordinator-owned Scry or Surveil window. */
    internal fun prepareGroupingWindow(
        game: Game,
        counter: LogicalSequencePlanner,
        window: GroupingWindowValue,
        routes: List<ViewerRoute>,
    ): PreparedViewerCut<SettledPromptMaterialization> {
        requireChooserPrompted(routes)
        val sourceKey =
            window.source
                ?.takeIf { it.abilityOnStack && it.forgeAbilityId != 0 }
                ?.let { StackAbilityKey.FromAbility(it.forgeAbilityId) }
                ?: window.source?.hostCardId
        val intent =
            ViewerProjectionIntent.of(
                supplements =
                    listOfNotNull(
                        leyline.game.annotations.LibraryArrangementKind
                            .of(window.context)
                            ?.let { ProjectionSupplement.LibraryArrangementStarted(SeatId(seatId), it) },
                        window.source
                            ?.takeIf { it.abilityOnStack && it.forgeAbilityId != 0 }
                            ?.let { ProjectionSupplement.ReserveTriggeredAbility(it.forgeAbilityId) },
                    ),
            )
        val privatePrompt = PrivateCardPromptProjection.of(window.candidates.map { it.forgeCardId }, sourceKey)
        val frame =
            prepareViewerPromptProjection(
                game,
                counter,
                routes,
                intentForViewer = { viewer ->
                    ViewerProjectionIntent.of(intent.supplements, privatePrompt.takeIf { isChooser(viewer) })
                },
            )
        return finishSettledPrompt(
            frame,
            counter,
            { context -> groupingWindows.prepare(context, window) },
            { it.bundle.messages },
        )
    }

    /** Private prompt candidates reach only the player this builder prompts. */
    private fun isChooser(viewer: ProjectionViewer): Boolean = viewer.seatId.value == seatId && viewer.role == ProjectionViewerRole.Player

    /** The prompt goes to the first Player route, which must be the chooser [isChooser] projects for; no Player route, no prompt. */
    private fun requireChooserPrompted(routes: List<ViewerRoute>) {
        val prompted =
            routes
                .firstOrNull { it.viewer.role == ProjectionViewerRole.Player }
                ?.viewer
                ?.seatId
                ?.value
                ?: return
        require(prompted == seatId) { "Private prompt for seat $seatId would be sent to seat $prompted" }
    }

    /** Prepare, but do not install, one coordinator-owned card-backed SelectN window. */
    internal fun prepareCardSelectWindow(
        game: Game,
        counter: LogicalSequencePlanner,
        window: CardSelectWindowValue,
        routes: List<ViewerRoute>,
    ): PreparedViewerCut<SettledPromptMaterialization> {
        requireChooserPrompted(routes)
        // The source is reserved for every kind: a copy choosing as it enters is in no zone yet and has no id.
        val shown =
            if (window.kind.hasPrivateCandidates) {
                window.shownForgeCardIds.ifEmpty { window.candidates.map { it.forgeCardId } }
            } else {
                emptyList()
            }
        val privatePrompt = PrivateCardPromptProjection.of(shown, window.sourceForgeCardId)
        val frame =
            prepareViewerPromptProjection(
                game,
                counter,
                routes,
                intentForViewer = { viewer -> ViewerProjectionIntent.of(privateCardPrompt = privatePrompt.takeIf { isChooser(viewer) }) },
            )
        return finishSettledPrompt(
            frame,
            counter,
            { context -> cardSelectWindows.prepare(context, window) },
            { it.bundle.messages },
        )
    }

    /** Prepare, but do not install, one coordinator-owned reveal-backed SelectN window. */
    internal fun prepareRevealChoiceWindow(
        game: Game,
        counter: LogicalSequencePlanner,
        window: RevealChoiceWindowValue,
        routes: List<ViewerRoute>,
    ): PreparedViewerCut<SettledPromptMaterialization> {
        val promptFacts =
            bridge.materializePromptProjectionFacts().withClaimedReveal(PromptFactKey(window.journalSeatId, window.revealVersion))
        val frame = prepareViewerPromptProjection(game, counter, routes, promptFacts = promptFacts)
        return finishSettledPrompt(
            frame,
            counter,
            { context -> revealChoiceWindows.prepare(context, window) },
            { it.bundle.messages },
        )
    }

    /** Options of [window] its request lets the player choose, under the host's label policy. */
    internal fun staticChoiceShownOptions(window: leyline.bridge.handoff.StaticChoiceWindowValue): List<Int> =
        staticChoiceWindows.shownOptions(window, bridge.engineSettings.costChoicePresentation)

    /** Prepare, but do not install, one coordinator-owned static enum SelectN window. */
    internal fun prepareStaticChoiceWindow(
        game: Game,
        counter: LogicalSequencePlanner,
        window: leyline.bridge.handoff.StaticChoiceWindowValue,
        routes: List<ViewerRoute>,
    ): PreparedViewerCut<SettledPromptMaterialization> {
        val parity =
            if (window.kind == StaticChoiceKind.Parity && window.sourceForgeCardId != null) {
                val creatures = game.getCardsIn(ForgeZoneType.Battlefield).filter { it.isCreature }
                listOf(
                    ProjectionSupplement.StaticParityChoice(
                        window.sourceForgeCardId,
                        creatures.filter { it.getCMC() % 2 == 0 }.map { ForgeCardId(it.id) },
                        creatures.filter { it.getCMC() % 2 != 0 }.map { ForgeCardId(it.id) },
                    ),
                )
            } else {
                emptyList()
            }
        val askingTrigger =
            listOfNotNull(
                (window.askingAbility as? AskingAbility.BeingPutOnStack)
                    ?.let { ProjectionSupplement.ReserveTriggeredAbility(it.key.forgeAbilityId) },
            )
        val frame =
            prepareViewerPromptProjection(
                game,
                counter,
                routes,
                ViewerProjectionIntent.of(
                    supplements = parity + askingTrigger,
                    privateCardPrompt = PrivateCardPromptProjection.of(emptyList(), window.sourceForgeCardId),
                ),
            )
        return finishSettledPrompt(
            frame,
            counter,
            { context -> staticChoiceWindows.prepare(context, window, bridge.engineSettings.costChoicePresentation) },
            { it.bundle.messages },
            gameState = { gsm ->
                val playerSnapshot =
                    frame.fold.viewers[frame.playerIndex]
                        .result.projectionSnapshot
                gsm.toBuilder().setTurnInfo(GsmFrame.from(playerSnapshot).turnInfo()).build()
            },
        )
    }

    /** Prepare, but do not install, one coordinator-owned modal choice window. */
    internal fun prepareModalChoiceWindow(
        game: Game,
        counter: LogicalSequencePlanner,
        window: leyline.bridge.handoff.ModalChoiceWindowValue,
        routes: List<ViewerRoute>,
    ): PreparedViewerCut<ModalChoiceWindowMaterializer.Prepared> {
        val intent =
            ViewerProjectionIntent.of(
                // A copy choosing as it enters is in no zone yet, so nothing else has given it an instance id.
                privateCardPrompt = PrivateCardPromptProjection.of(emptyList(), window.sourceForgeCardId),
                supplements =
                    listOfNotNull(
                        window.sourceForgeAbilityId
                            .takeIf { window.triggered && it != 0 }
                            ?.let { ProjectionSupplement.ReserveTriggeredAbility(it) },
                        stagedActivation(window),
                    ),
            )
        val frame = prepareViewerPromptProjection(game, counter, routes, intent)
        return finishSettledPrompt(
            frame,
            counter,
            { context -> modalChoiceWindows.prepare(context, window) },
            { it.materialization.bundle.messages },
        )
    }

    /**
     * An activated ability whose modes are being chosen is staged on the stack as the target
     * request stages it, under the same identity, so its mode request, target request and
     * admitted ability name one instance. It stays held until Forge admits or abandons it.
     */
    private fun stagedActivation(window: leyline.bridge.handoff.ModalChoiceWindowValue): ProjectionSupplement.PreStackAbility? {
        if (!window.activationModeChoice || window.sourceForgeAbilityId == 0) return null
        val card = bridge.findCard(window.sourceForgeCardId) ?: return null
        val ownerSeat = bridge.seatOf(card.owner) ?: return null
        return ProjectionSupplement.PreStackAbility(
            forgeAbilityId = window.sourceForgeAbilityId,
            sourceForgeCardId = window.sourceForgeCardId,
            abilityGrpId = window.parentGrpId,
            sourceCardGrpId = window.sourceCardGrpId,
            ownerSeatId = ownerSeat,
            controllerSeatId = window.activatorSeatId ?: bridge.seatOf(card.controller) ?: ownerSeat,
            holdUntilAdmitted = true,
            targetForgeCardIds = emptyList(),
        )
    }

    /** Prepare, but do not install, one coordinator-owned mana-source payment presentation. */
    internal fun prepareManaSourcePayment(
        game: Game,
        counter: LogicalSequencePlanner,
        window: leyline.bridge.handoff.ManaSourcePaymentWindowValue,
        routes: List<ViewerRoute>,
    ): PreparedViewerCut<ManaSourcePaymentMaterializer.Prepared> {
        val frame =
            prepareViewerPromptProjection(
                game,
                counter,
                routes,
                updateType = { _, _ -> GameStateUpdate.Send },
            )
        return finishViewerPrompt(
            frame,
            { gsm, gameStateId, transition ->
                manaSourcePayments.prepare(
                    gameState = gsm,
                    gameStateId = gameStateId,
                    counter = counter,
                    projection = transition.nextState,
                    transition = transition,
                    window = window,
                )
            },
            { it.bundle.messages },
        )
    }

    /** Prepare, but do not install, one coordinator-owned one-shot PayCosts window. */
    internal fun prepareOneShotPayCosts(
        game: Game,
        counter: LogicalSequencePlanner,
        window: leyline.bridge.handoff.OneShotPayCostsWindowValue,
        routes: List<ViewerRoute>,
    ): PreparedViewerCut<SettledPromptMaterialization> {
        val frame =
            prepareViewerPromptProjection(
                game,
                counter,
                routes,
                intent = ViewerProjectionIntent.of(payCostsSupplements(window.promptSource)),
                updateType = { _, _ -> GameStateUpdate.Send },
            )
        return finishSettledPrompt(
            frame,
            counter,
            { context -> oneShotPayCosts.prepare(context, window) },
            { it.bundle.messages },
        )
    }

    /** Prepare, but do not install, one GatherCounters payment window. */
    internal fun prepareGatherCounters(
        game: Game,
        counter: LogicalSequencePlanner,
        window: leyline.bridge.handoff.GatherCountersWindowValue,
        routes: List<ViewerRoute>,
    ): PreparedViewerCut<SettledPromptMaterialization> {
        val frame =
            prepareViewerPromptProjection(
                game,
                counter,
                routes,
                intent = ViewerProjectionIntent.of(payCostsSupplements(window.promptSource)),
                updateType = { _, _ -> GameStateUpdate.Send },
            )
        return finishSettledPrompt(
            frame,
            counter,
            { context -> gatherCounters.prepare(context, window) },
            { it.bundle.messages },
        )
    }

    private fun payCostsSupplements(source: leyline.bridge.handoff.PayCostsPromptSourceValue?): List<ProjectionSupplement> =
        when (source) {
            is leyline.bridge.handoff.PayCostsPromptSourceValue.StackAbility ->
                listOf(
                    ProjectionSupplement.PreStackAbility(
                        forgeAbilityId = source.forgeAbilityId,
                        sourceForgeCardId = source.sourceForgeCardId,
                        abilityGrpId = source.abilityGrpId,
                        sourceCardGrpId = source.sourceCardGrpId,
                        ownerSeatId = SeatId(source.ownerSeatId),
                        controllerSeatId = SeatId(source.controllerSeatId),
                        targetForgeCardIds = source.targetForgeCardIds,
                    ),
                )
            is leyline.bridge.handoff.PayCostsPromptSourceValue.PlacedAbility,
            is leyline.bridge.handoff.PayCostsPromptSourceValue.StackCard,
            null,
            -> emptyList()
        }

    private fun targetingSupplements(
        window: TargetingWindowValue,
        transientSourceCard: BoundCard?,
        kind: TargetingInteractionKind,
    ): List<ProjectionSupplement> {
        val usesStackAbility = window.isTriggeredAbility || window.isActivatedAbility
        val abilityId = window.forgeAbilityId.takeIf { usesStackAbility && it != 0 }
        val sourceId = window.sourceForgeCardId
        return buildList {
            if (!usesStackAbility && transientSourceCard != null) {
                add(ProjectionSupplement.PreStackSpell(transientSourceCard))
            }
            if (sourceId != null && abilityId == null && window.castAlternateCostGrpId != 0) {
                add(ProjectionSupplement.SelectedCastOption(sourceId, window.castAlternateCostGrpId, window.castAbilityGrpId))
            }
            if (abilityId != null && sourceId != null && transientSourceCard != null) {
                val source = transientSourceCard.snapshot
                val activator = window.activatorSeatId.takeIf { window.isActivatedAbility }
                add(
                    ProjectionSupplement.PreStackAbility(
                        forgeAbilityId = abilityId,
                        sourceForgeCardId = sourceId,
                        abilityGrpId = window.stackAbilityGrpId,
                        sourceCardGrpId = source.grpId,
                        ownerSeatId = source.owner,
                        controllerSeatId = activator ?: source.controller,
                        targetForgeCardIds = emptyList(),
                        isActivatedAbility = window.isActivatedAbility,
                    ),
                )
            }
            when {
                kind != TargetingInteractionKind.Targeting -> Unit
                sourceId != null ->
                    add(
                        ProjectionSupplement.PlayerSelectingTargets(
                            sourceId,
                            SeatId(seatId),
                            abilityId,
                        ),
                    )
                abilityId != null -> add(ProjectionSupplement.ReserveTriggeredAbility(abilityId))
            }
        }
    }

    private fun promptRequestBundle(
        diff: FrameDiff,
        counter: LogicalSequencePlanner,
        gameStateMessage: GameStateMessage,
        requestType: GREMessageType,
        configureRequest: (GREToClientMessage.Builder) -> Unit,
    ): BundleResult {
        val nextGs = diff.gameStateId
        val msg1 =
            makeGRE(GREMessageType.GameStateMessage_695e, nextGs, counter.nextMsgId()) {
                it.gameStateMessage = gameStateMessage
            }
        val msg2 = makeGRE(requestType, nextGs, counter.nextMsgId(), configureRequest)

        return BundleResult(listOf(msg1, msg2))
    }

    /** Prepare the deferred cast-cost CastingTimeOptionsReq cut without installing projection state. */
    internal fun prepareCastingTimeOptions(
        game: Game,
        counter: LogicalSequencePlanner,
        req: CastingTimeOptionsReq,
        routes: List<ViewerRoute>,
    ): PreparedViewerCut<ActionWindowPrepared> {
        val frame =
            prepareViewerPromptProjection(
                game,
                counter,
                routes,
                updateType = { _, _ -> GameStateUpdate.Send },
            )
        val player = frame.fold.viewers[frame.playerIndex].result
        val diff =
            FrameDiff(
                gameStateId = frame.gameStateId,
                snap = player.projectionSnapshot,
                result = player,
                events = frame.playerInput.events,
                previousSnap = frame.playerInput.previousSnapshot,
            )
        val gsBuilder =
            player.gsm
                .toBuilder()
                .setPendingMessageCount(1)

        val gs = gsBuilder.build()
        val bundle =
            promptRequestBundle(diff, counter, gs, GREMessageType.CastingTimeOptionsReq_695e) {
                it.castingTimeOptionsReq = req
                it.setPrompt(Prompt.newBuilder().setPromptId(PromptIds.CASTING_TIME_OPTIONS).build())
                it.allowCancel = AllowCancel.Abort
                it.allowUndo = true
            }.copy(actionGameStateId = diff.gameStateId)
        val prepared =
            ActionWindowPrepared(
                bundle = bundle,
                transition = frame.fold.transition,
                closesPlaybackFrame = frame.closesPlaybackFrame,
            )
        return PreparedViewerCut(
            player = prepared,
            viewers = frame.outputs(prepared.bundle.messages),
            transition = frame.fold.transition,
            closesPlaybackFrame = frame.closesPlaybackFrame,
            gameStateId = frame.gameStateId,
        )
    }

    /**
     * Wrap a GameStateMessage as QueuedGameStateMessage (type 51) for opponent during prompts.
     */
    fun queuedGameState(
        gameState: GameStateMessage,
        counter: LogicalSequencePlanner,
    ): GREToClientMessage =
        makeGRE(GREMessageType.QueuedGameStateMessage, counter.currentGsId(), counter.nextMsgId()) {
            it.gameStateMessage = gameState
        }

    /**
     * Server-forced pass (EdictalMessage). Tells the client "I'm passing priority for seat X".
     * Breaks the client out of autoPassPriority mode so it re-renders action buttons.
     */
    fun edictalPass(counter: LogicalSequencePlanner): BundleResult {
        val edictal =
            EdictalMessage
                .newBuilder()
                .setEdictMessage(
                    ClientToGREMessage
                        .newBuilder()
                        .setType(ClientMessageType.PerformActionResp_097b)
                        .setSystemSeatId(seatId)
                        .setPerformActionResp(
                            PerformActionResp
                                .newBuilder()
                                .addActions(Action.newBuilder().setActionType(ActionType.Pass)),
                        ),
                ).build()
        val msg =
            makeGRE(GREMessageType.EdictalMessage_695e, counter.currentGsId(), counter.nextMsgId()) {
                it.edictalMessage = edictal
            }
        return BundleResult(listOf(msg))
    }

    /**
     * Game-over sequence: 3x GS Diff + IntermissionReq.
     * Pure proto construction — no bridge or game engine access.
     *
     * Protocol pattern:
     * - gs1: GameInfo(stage=GameOver, matchState=GameComplete, 1 result scope=Game),
     *        players with PendingLoss, teams, LossOfGame annotation (if lethal)
     * - gs2: GameInfo(stage=GameOver, matchState=MatchComplete, 2 results Game+Match)
     * - gs3: bare diff with pendingMessageCount=1
     * - IntermissionReq: options, intermissionPrompt(27) with WinningTeamId param
     *
     * @param reason Game_ae0a for natural game end, Concede for concession
     * @param losingPlayerSeatId seat of the losing player (for LossOfGame annotation)
     * @param lossReason wire-level loss reason for the LossOfGame annotation
     */
    fun gameOverBundle(
        winningTeam: Int,
        counter: LogicalSequencePlanner,
        result: ResultType = ResultType.WinLoss,
        reason: ResultReason = ResultReason.Game_ae0a,
        losingPlayerSeatId: Int = 0,
        lossReason: AnnotationLossReason = AnnotationLossReason.LifeTotal,
    ): BundleResult =
        prepareGameOverBundle(
            result = result,
            winningTeam = winningTeam,
            counter = counter,
            routes = listOf(ViewerRoute(ProjectionViewer(SeatId(seatId), ProjectionViewerRole.Player), this)),
            reason = reason,
            losingPlayerSeatId = losingPlayerSeatId,
            lossReason = lossReason,
        ).viewers.single().batches.single().let(::BundleResult)

    /** Prepare the terminal lifecycle bundle without installing projection state. */
    internal fun prepareGameOverBundle(
        result: ResultType = ResultType.WinLoss,
        winningTeam: Int,
        counter: LogicalSequencePlanner,
        routes: List<ViewerRoute>,
        reason: ResultReason = ResultReason.Game_ae0a,
        losingPlayerSeatId: Int = 0,
        lossReason: AnnotationLossReason = AnnotationLossReason.LifeTotal,
        priorProjection: ProjectionState = bridge.projectionStateSnapshot(),
    ): PreparedViewerCut<Unit> {
        val ids = allocateGameOverIds(counter)
        val (outputs, next) =
            bridge.editProjection(priorProjection) { editor ->
                val snapshot = bridge.getGame()?.let { GsmSnapshot.capture(it, bridge, matchId, 0) }
                val persistentLoss =
                    if (losingPlayerSeatId != 0 && lossReason.wireString != null) {
                        AnnotationBuilder
                            .lossOfGame(SeatId(losingPlayerSeatId), lossReason)
                            .toBuilder()
                            .setId(bridge.nextPersistentAnnotationId())
                            .build()
                            .also { loss ->
                                editor.persistentAnnotations =
                                    editor.persistentAnnotations.copy(
                                        activeAnnotations = editor.persistentAnnotations.activeAnnotations + (loss.id to loss),
                                    )
                            }
                    } else {
                        null
                    }
                routes.map { route ->
                    val (viewer, builder) = route
                    ViewerBatches(
                        viewer.seatId,
                        listOf(
                            builder
                                .buildGameOverBundle(
                                    result,
                                    winningTeam,
                                    ids,
                                    snapshot,
                                    reason,
                                    losingPlayerSeatId,
                                    lossReason,
                                    persistentLoss,
                                ).messages,
                        ),
                    )
                }
            }
        return PreparedViewerCut(Unit, outputs, ProjectionTransition(priorProjection.revision, next))
    }

    private data class GameOverIds(
        val firstGsId: Int,
        val secondGsId: Int,
        val thirdGsId: Int,
        val firstMsgId: Int,
        val secondMsgId: Int,
        val thirdMsgId: Int,
        val intermissionMsgId: Int,
    )

    private fun allocateGameOverIds(counter: LogicalSequencePlanner): GameOverIds {
        val firstGsId = counter.nextGsId()
        val secondGsId = counter.nextGsId()
        val thirdGsId = counter.nextGsId()
        return GameOverIds(
            firstGsId,
            secondGsId,
            thirdGsId,
            counter.nextMsgId(),
            counter.nextMsgId(),
            counter.nextMsgId(),
            counter.nextMsgId(),
        )
    }

    @Suppress("LongMethod") // fixed three-message game-over protocol sequence
    private fun buildGameOverBundle(
        result: ResultType,
        winningTeam: Int,
        ids: GameOverIds,
        gameOverSnap: GsmSnapshot?,
        reason: ResultReason,
        losingPlayerSeatId: Int,
        lossReason: AnnotationLossReason,
        persistentLoss: AnnotationInfo?,
    ): BundleResult {
        // Shared GameInfo fields matching initial state projection.
        fun baseGameInfo() =
            GameInfo
                .newBuilder()
                .setMatchID(matchId)
                .setGameNumber(1)
                .setStage(GameStage.GameOver)
                .setType(GameType.Duel)
                .setVariant(GameVariant.Normal)
                .setMatchWinCondition(MatchWinCondition.SingleElimination)
                .setSuperFormat(SuperFormat.Constructed)
                .setMulliganType(MulliganType.London)
                .setDeckConstraintInfo(
                    DeckConstraintInfo
                        .newBuilder()
                        .setMinDeckSize(60)
                        .setMaxDeckSize(250)
                        .setMaxSideboardSize(15),
                ).also { info ->
                    if (bridge.seatIds.size > 2 && bridge.isBrawlOrCommander) {
                        StateZoneProjection.configureCommanderPod(info, bridge.isArchenemyCommander)
                    }
                }

        val gameResult =
            ResultSpec
                .newBuilder()
                .setScope(MatchScope.Game_a146)
                .setResult(result)
                .setWinningTeamId(winningTeam)
                .setReason(reason)

        val matchResult =
            ResultSpec
                .newBuilder()
                .setScope(MatchScope.Match)
                .setResult(result)
                .setWinningTeamId(winningTeam)
                .setReason(reason)

        // gs1: GameComplete with Game result only, PendingLoss players
        val gs1Info =
            baseGameInfo()
                .setMatchState(MatchState.GameComplete)
                .addResults(gameResult)
        val gs1Id = ids.firstGsId
        val gs1 =
            GameStateMessage
                .newBuilder()
                .setType(GameStateType.Diff)
                .setGameStateId(gs1Id)
                .setGameInfo(gs1Info)
                .setUpdate(GameStateUpdate.SendAndRecord)
        // Teams with PendingLoss for losing team
        if (losingPlayerSeatId != 0) {
            val losingTeam =
                gameOverSnap
                    ?.let { PlayerMapper.buildTeams(it.seats) }
                    ?.firstOrNull { losingPlayerSeatId in it.playerIdsList }
                    ?.toBuilder() ?: TeamInfo.newBuilder().setId(losingPlayerSeatId).addPlayerIds(losingPlayerSeatId)
            gs1.addTeams(losingTeam.setStatus(TeamStatus.PendingLoss_a458))
        }
        // Players: loser with full state (lifeTotal, maxHandSize, etc.) + PendingLoss status
        if (gameOverSnap != null && losingPlayerSeatId != 0) {
            val loserInfo =
                PlayerMapper
                    .buildFromSnapshot(gameOverSnap, losingPlayerSeatId)
                    .toBuilder()
                    .setStatus(PlayerStatus.PendingLoss_a1c6)
            gs1.addPlayers(loserInfo)
        }
        // Timers — inactivity timer on gs1
        gs1.addAllTimers(PlayerMapper.buildTimers(bridge.seatIds.map { it.value }))
        // LossOfGame annotation; the result alone tells a loss on time
        if (losingPlayerSeatId != 0 && reason != ResultReason.Timeout_ae0a) {
            if (persistentLoss != null) {
                gs1.addPersistentAnnotations(persistentLoss)
            } else {
                gs1.addAnnotations(AnnotationBuilder.lossOfGame(SeatId(losingPlayerSeatId), lossReason))
            }
        }

        // gs2: MatchComplete with both Game + Match results
        val gs2Info =
            baseGameInfo()
                .setMatchState(MatchState.MatchComplete)
                .addResults(gameResult)
                .addResults(matchResult)
        val gs2Id = ids.secondGsId
        val gs2 =
            GameStateMessage
                .newBuilder()
                .setType(GameStateType.Diff)
                .setGameStateId(gs2Id)
                .setGameInfo(gs2Info)
                .setUpdate(GameStateUpdate.SendAndRecord)

        // gs3: bare diff with pendingMessageCount=1 (IntermissionReq follows)
        val gs3Id = ids.thirdGsId
        val gs3 =
            GameStateMessage
                .newBuilder()
                .setType(GameStateType.Diff)
                .setGameStateId(gs3Id)
                .setPendingMessageCount(1)
                .setUpdate(GameStateUpdate.SendAndRecord)

        val messages =
            mutableListOf(
                makeGRE(GREMessageType.GameStateMessage_695e, gs1Id, ids.firstMsgId) { it.gameStateMessage = gs1.build() },
                makeGRE(GREMessageType.GameStateMessage_695e, gs2Id, ids.secondMsgId) { it.gameStateMessage = gs2.build() },
                makeGRE(GREMessageType.GameStateMessage_695e, gs3Id, ids.thirdMsgId) { it.gameStateMessage = gs3.build() },
            )

        messages.add(
            makeGRE(GREMessageType.IntermissionReq_695e, gs3Id, ids.intermissionMsgId) {
                it.intermissionReq =
                    IntermissionReq
                        .newBuilder()
                        .setResult(
                            ResultSpec
                                .newBuilder()
                                .setScope(MatchScope.Match)
                                .setResult(result)
                                .setWinningTeamId(winningTeam)
                                .setReason(reason),
                        ).addOptions(
                            UserOption
                                .newBuilder()
                                .setOptionPrompt(Prompt.newBuilder().setPromptId(PromptIds.DRAW_CARD))
                                .setResponseType(ClientMessageType.DrawCardResp),
                        ).addOptions(
                            UserOption
                                .newBuilder()
                                .setOptionPrompt(Prompt.newBuilder().setPromptId(PromptIds.REVEAL_HAND))
                                .setResponseType(ClientMessageType.RevealHandResp),
                        ).setIntermissionPrompt(
                            Prompt
                                .newBuilder()
                                .setPromptId(PromptIds.MATCH_RESULT_WIN_LOSS)
                                .addParameters(
                                    PromptParameter
                                        .newBuilder()
                                        .setParameterName("WinningTeamId")
                                        .setType(ParameterType.Number)
                                        .setNumberValue(winningTeam),
                                ),
                        ).build()
            },
        )

        return BundleResult(messages)
    }

    /**
     * Builds the empty diff echo used after content GSMs prepared by
     * [compilePlaybackCut], [optionalInteractionBundle], [prepareSearchWindow],
     * and [preparePhaseTransitionDiff]. Other prompt materializers return their
     * prepared state/request batches without adding an echo here.
     */
    fun buildEchoDiffGsm(
        counter: LogicalSequencePlanner,
        updateType: GameStateUpdate = GameStateUpdate.Send,
    ): GREToClientMessage = buildEchoDiffGsm(counter.nextGsId(), counter.nextMsgId(), updateType)

    private fun buildEchoDiffGsm(
        gameStateId: Int,
        msgId: Int,
        updateType: GameStateUpdate,
    ): GREToClientMessage =
        makeGRE(GREMessageType.GameStateMessage_695e, gameStateId, msgId) {
            it.gameStateMessage =
                GameStateMessage
                    .newBuilder()
                    .setType(GameStateType.Diff)
                    .setGameStateId(gameStateId)
                    .setUpdate(updateType)
                    .build()
        }

    /** Build a single GRE message. */

    private fun makeGRE(
        type: GREMessageType,
        gsId: Int,
        msgId: Int,
        configure: (GREToClientMessage.Builder) -> Unit,
    ): GREToClientMessage {
        val gre =
            GREToClientMessage
                .newBuilder()
                .setType(type)
                .setMsgId(msgId)
                .setGameStateId(gsId)
                .addSystemSeatIds(seatId)
        configure(gre)
        return gre.build()
    }

    internal fun coinFlipPromptMessages(
        events: List<GameEvent>,
        gsId: Int,
        counter: LogicalSequencePlanner,
    ): List<GREToClientMessage> {
        val coinEvents = events.filterIsInstance<GameEvent.CoinFlipped>()
        return coinFlipPromptMessages(coinEvents, gsId, coinEvents.map { counter.nextMsgId() })
    }

    private fun coinFlipPromptMessages(
        events: List<GameEvent>,
        gsId: Int,
        msgIds: List<Int>,
    ): List<GREToClientMessage> =
        events.filterIsInstance<GameEvent.CoinFlipped>().zip(msgIds).map { (event, msgId) ->
            makeGRE(GREMessageType.PromptReq, gsId, msgId) {
                it.setPrompt(
                    Prompt
                        .newBuilder()
                        .setPromptId(PromptIds.COIN_FLIP)
                        .addParameters(
                            PromptParameter
                                .newBuilder()
                                .setParameterName("PlayerId")
                                .setType(ParameterType.Reference_a14a)
                                .setReference(
                                    Reference
                                        .newBuilder()
                                        .setType(ReferenceType.PlayerSeatId)
                                        .setId(event.flipperSeatId.value),
                                ),
                        ).addParameters(
                            PromptParameter
                                .newBuilder()
                                .setParameterName("CoinFlipResult")
                                .setType(ParameterType.Reference_a14a)
                                .setReference(
                                    Reference
                                        .newBuilder()
                                        .setType(ReferenceType.LocalizationId)
                                        .setId(
                                            if (event.result ==
                                                GameEvent.CoinFlipped.WON
                                            ) {
                                                COIN_FLIP_WIN_LOCALIZATION_ID
                                            } else {
                                                COIN_FLIP_LOSS_LOCALIZATION_ID
                                            },
                                        ),
                                ),
                        ).build(),
                )
            }
        }

    companion object {
        private const val COIN_FLIP_WIN_LOCALIZATION_ID = 47
        private const val COIN_FLIP_LOSS_LOCALIZATION_ID = 48

        /**
         * True when the drained [events] describe a turn-boundary or trigger-driven
         * draw — one that should be emitted as [GameStateUpdate.SendHiFi] rather
         * than the default [GameStateUpdate.SendAndRecord].
         *
         * The wire contract marks spell-driven draws in Main1
         * (Divination, Opt, etc.) as `SendAndRecord`, but turn-boundary auto-draws
         * and upkeep-triggered draws as `SendHiFi`. This helper detects the
         * latter by requiring all of:
         *
         * 1. A Library→Hand [GameEvent.ZoneChanged] whose card owner is the
         *    active seat.
         * 2. No [GameEvent.SpellCast] for that seat in the same bundle
         *    (filters out cast-Divination-draw chains).
         * 3. No [GameEvent.SpellResolved] for that seat in the same bundle
         *    (filters out resolve-Divination-draw chains).
         * 4. The snapshot phase is UPKEEP, DRAW, or MAIN1 — the window leyline
         *    bundles the auto-draw into (MAIN1 covers the common case where the
         *    DRAW step's card move lands in the first MAIN1 priority grant's
         *    GSM).
         * 5. A non-null snapshot phase — fall back to the default updateType
         *    when phase is unknown.
         */
        internal fun isTurnOrTriggerDraw(
            events: List<GameEvent>,
            snap: GsmSnapshot,
            activeSeat: SeatId,
        ): Boolean {
            val phase = snap.phase.phase ?: return false
            if (phase != PhaseType.UPKEEP && phase != PhaseType.DRAW && phase != PhaseType.MAIN1) return false

            val hasActiveSeatDraw =
                events.any { ev ->
                    ev is GameEvent.ZoneChanged &&
                        ev.from == Zone.Library &&
                        ev.to == Zone.Hand &&
                        snap.objects[ev.cardId]?.owner == activeSeat
                }
            if (!hasActiveSeatDraw) return false

            val hasActiveSeatSpellCast =
                events.any { ev -> ev is GameEvent.SpellCast && ev.seatId == activeSeat && !ev.isTrigger }
            if (hasActiveSeatSpellCast) return false

            val hasActiveSeatSpellResolved =
                events.any { ev ->
                    ev is GameEvent.SpellResolved && snap.objects[ev.cardId]?.owner == activeSeat
                }
            if (hasActiveSeatSpellResolved) return false

            return true
        }
    }
}
