package leyline.bridge.coord

import leyline.bridge.handoff.MulliganBridge
import leyline.bridge.handoff.PendingActionKind
import leyline.bridge.types.SeatId
import leyline.game.bundle.GsmBuilder
import leyline.game.bundle.GsmFrame
import leyline.game.bundle.LifecycleMessageMaterializer
import leyline.game.bundle.LogicalSequencePlanner
import leyline.game.mapping.ZoneIds
import leyline.game.state.ProjectionState
import leyline.game.state.ProjectionTransition
import wotc.mtgo.gre.external.messaging.Messages.ActionsAvailableReq
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameStateType
import wotc.mtgo.gre.external.messaging.Messages.GameStateUpdate
import wotc.mtgo.gre.external.messaging.Messages.Prompt

internal data class MulliganRedrawFacts(
    val reportedMulliganCount: Int,
    val numCards: Int,
)

/** Owns preparation and ordered publication of match lifecycle output. */
internal class MatchLifecycleRuntime(
    private val owner: MatchCutCoordinator,
) {
    private data class InitialPublication(
        val gameStateId: Int,
        val outputOrdinal: Long,
        val outputs: List<PreparedViewerOutput>,
    )

    private var initialPublication: InitialPublication? = null

    fun hasInitialPublication(): Boolean = synchronized(owner.feedLock) { initialPublication != null }

    private var familiarStartupClaimed = false
    private var currentKeepRequest: GREToClientMessage? = null
    private var currentMulliganBatch: List<GREToClientMessage>? = null
    internal var beforeRedrawInstall: (() -> Unit)? = null
    internal var afterRedrawInstall: (() -> Unit)? = null

    data class PuzzleReplacementPublication(
        val gameStateId: Int,
        val objectCount: Int,
        val zoneCount: Int,
    )

    data class PuzzleInitialPublication(
        val gameStateId: Int,
        val kind: PendingActionKind,
        val deliveryBoundaryMsgId: Int,
    )

    data class FullStatePublication(
        val gameStateId: Int,
        val objectCount: Int,
        val zoneCount: Int,
    )

    private data class PreparedPuzzleInitial(
        val kind: PendingActionKind,
        val messages: LifecycleMessageMaterializer.LifecycleMessages,
        val replaces: List<GREToClientMessage>? = null,
    )

    private data class PreparedPuzzleReplacement(
        val messages: LifecycleMessageMaterializer.LifecycleMessages,
        val replaces: List<GREToClientMessage>? = null,
        val objectCount: Int,
        val zoneCount: Int,
    )

    private val humanMulliganCounts = mutableMapOf<SeatId, Int>()
    private val humanMulliganSequences = mutableMapOf<SeatId, Int>()

    fun publishHumanMulliganPrompt(
        seatId: SeatId,
        prompt: MulliganBridge.PendingPrompt,
    ): Int =
        withPlan(seatId) { prior, planner, gameStateId ->
            val previousCount = humanMulliganCounts[seatId] ?: 0
            val redrawCount = owner.bridge.mulliganBridge(seatId).redrawCount
            val prepared =
                prepare {
                    LifecycleMessageMaterializer.humanMulliganPrompt(
                        owner.bridge,
                        owner.registeredViewers(),
                        seatId,
                        prompt,
                        redraw = redrawCount > previousCount,
                        gameStateId = gameStateId,
                        planner = planner,
                    )
                }
            owner.cutInstaller.install(
                PreparedCut.prepareForViewers(
                    prior,
                    planner,
                    prepared.viewers.map { (seat, messages) -> PreparedViewerOutput(seat, listOf(messages)) },
                    prepared.transition,
                    closesPlaybackFrame = false,
                ),
                onInstalled = {
                    humanMulliganCounts[seatId] = redrawCount
                    humanMulliganSequences[seatId] = prompt.sequence
                },
                onFailure = owner::fail,
            )
            gameStateId
        }

    fun publishInitial(
        seatId: SeatId,
        includeStartingPlayerPrompt: Boolean,
    ): Int {
        owner.requireViewer(seatId)
        return synchronized(owner.feedLock) {
            initialPublication?.let { publication ->
                val isTerminal = owner.gameOver.committed() != null
                val horizon = if (isTerminal) null else owner.actions.reconnectHorizon(seatId)
                val mulliganPrompt =
                    seatId
                        .takeUnless { isTerminal }
                        ?.takeIf { owner.bridge.humanVsHuman || (it == owner.humanSeat && currentKeepRequest != null) }
                        ?.let { owner.bridge.mulliganBridge(it).pendingPrompt() }
                        ?.takeUnless { owner.bridge.humanVsHuman && it.sequence != humanMulliganSequences[seatId] }
                val hasProgressed =
                    owner.bridge
                        .projectionStateSnapshot()
                        .sequence.committedOutputOrdinal > publication.outputOrdinal
                val promptPending = reconnectPrompt(seatId) != null
                if (horizon != null || mulliganPrompt != null || promptPending || hasProgressed) {
                    return@synchronized publishReconnect(seatId, publication, horizon, mulliganPrompt)
                }
                val viewerIndex = publication.outputs.indexOfFirst { it.seatId == seatId }
                check(viewerIndex >= 0) { "Initial output is unavailable for viewer $seatId" }
                val output = publication.outputs[viewerIndex]
                val feed = owner.feed(seatId)
                output.batches.forEachIndexed { batchIndex, messages ->
                    val present = feed.queue.any { it.ordinal == publication.outputOrdinal && it.batchIndex == batchIndex }
                    if (!present) {
                        feed.queue.addFirst(
                            CommittedOutputBatch(
                                ordinal = publication.outputOrdinal,
                                batchIndex = batchIndex,
                                messages = messages,
                                viewerIndex = viewerIndex,
                            ),
                        )
                    }
                }
                owner.signalDelivery()
                return@synchronized publication.gameStateId
            }
            owner.ensureOpen()
            val prior = owner.bridge.projectionStateSnapshot()
            val planner = LogicalSequencePlanner(prior.sequence)
            val gameStateId = planner.nextGsId()
            val prepared =
                prepare {
                    LifecycleMessageMaterializer.initialBundles(
                        viewers = owner.registeredViewers(),
                        matchId = owner.matchId,
                        gameStateId = gameStateId,
                        planner = planner,
                        bridge = owner.bridge,
                        dieRollWinner = owner.bridge.dieRollWinner,
                        includeStartingPlayerPrompt = includeStartingPlayerPrompt,
                    )
                }
            val cut =
                PreparedCut.prepareForViewers(
                    prior,
                    planner,
                    prepared.viewers.map { (viewerSeat, messages) ->
                        PreparedViewerOutput(viewerSeat, listOf(messages))
                    },
                    prepared.transition,
                    closesPlaybackFrame = false,
                )
            owner.cutInstaller.install(
                cut,
                onInstalled = {
                    initialPublication = InitialPublication(gameStateId, cut.outputOrdinal, cut.viewerOutputs)
                },
                onFailure = owner::fail,
            )
            gameStateId
        }
    }

    private fun reconnectPrompt(seatId: SeatId): PromptReconnectHorizon? =
        owner.promptRuntimes(seatId).reconnectHorizonLocked(seatId)
            ?: owner.deferredCast.reconnectHorizonLocked(seatId)

    private fun currentConnectResponse(
        message: GREToClientMessage,
        msgId: Int,
    ): GREToClientMessage =
        message
            .toBuilder()
            .setMsgId(msgId)
            .setConnectResp(
                message.connectResp.toBuilder().setSettings(
                    owner.bridge
                        .priorityPolicy(
                            SeatId(
                                message.systemSeatIdsList.firstOrNull() ?: 1,
                            ),
                        ).currentSettings(),
                ),
            ).build()

    private fun publishReconnect(
        seatId: SeatId,
        initial: InitialPublication,
        actionHorizon: MatchActionWindowRuntime.ReconnectHorizon?,
        mulliganPrompt: MulliganBridge.PendingPrompt?,
    ): Int {
        owner.ensureOpen()
        val prior = owner.bridge.projectionStateSnapshot()
        val planner = LogicalSequencePlanner(prior.sequence)
        val gameStateId = planner.nextGsId()
        val feed = owner.feed(seatId)
        val priorCursor = checkNotNull(prior.viewerCursors[seatId]) { "Reconnect cursor is unavailable for $seatId" }
        val snapshot = checkNotNull(priorCursor.previousSnapshot) { "Reconnect snapshot is unavailable for $seatId" }
        val retainedFull = checkNotNull(priorCursor.fullState) { "Reconnect state is unavailable for $seatId" }
        val rebasedSnapshot = snapshot.withGameStateId(gameStateId)
        val terminal = owner.gameOver.reconnectMessages(seatId)
        val rebasedFull =
            retainedFull
                .toBuilder()
                .setType(GameStateType.Full)
                .setGameStateId(gameStateId)
                .clearPrevGameStateId()
                .clearAnnotations()
                .clearActions()
                .clearDiffDeletedInstanceIds()
                .setPendingMessageCount(0)
                .setUpdate(GameStateUpdate.SendAndRecord)
                .apply {
                    terminal?.let {
                        val result = it.finalState.gameStateMessage.gameInfo
                        setGameInfo(
                            gameInfo
                                .toBuilder()
                                .setStage(
                                    result.stage,
                                ).setMatchState(result.matchState)
                                .clearResults()
                                .addAllResults(result.resultsList),
                        )
                    }
                }.build()
        val handInstanceIds =
            rebasedFull.zonesList
                .firstOrNull { it.zoneId == ZoneIds.handOf(seatId.value) }
                ?.objectInstanceIdsList
                .orEmpty()
        // A pending prompt is the innermost decision: the action window that led to it is no longer open.
        val prompt = reconnectPrompt(seatId).takeIf { mulliganPrompt == null && terminal == null }
        val horizon = actionHorizon.takeIf { prompt == null }
        val horizonMessage =
            mulliganPrompt?.let {
                LifecycleMessageMaterializer.mulliganRequest(
                    bridge = owner.bridge,
                    msgId = planner.currentMsgId(),
                    gameStateId = gameStateId,
                    seatId = seatId,
                    prompt = it,
                    handInstanceIds = handInstanceIds,
                    keepRequest = currentKeepRequest.takeUnless { owner.bridge.humanVsHuman },
                )
            } ?: prompt?.request ?: horizon?.decisionMessage
        val gsm =
            horizonMessage?.takeIf { it.hasActionsAvailableReq() }?.let {
                GsmBuilder.embedActions(rebasedFull, it.actionsAvailableReq, GsmFrame.from(rebasedSnapshot), seatId.value)
            } ?: rebasedFull.toBuilder().setPendingMessageCount(if (horizonMessage == null) 0 else 1).build()
        val editor = prior.editor()
        editor.viewerCursors[seatId] = priorCursor.copy(previousSnapshot = rebasedSnapshot, fullState = rebasedFull)
        val transition = ProjectionTransition(prior.revision, editor.freeze())
        val initialMessages =
            initial.outputs
                .single { it.seatId == seatId }
                .batches
                .flatten()
        val messages =
            buildList {
                initialMessages
                    .singleOrNull { it.hasConnectResp() }
                    ?.let { add(currentConnectResponse(it, planner.nextMsgId())) }
                add(
                    GREToClientMessage
                        .newBuilder()
                        .setType(GREMessageType.GameStateMessage_695e)
                        .setMsgId(planner.nextMsgId())
                        .setGameStateId(gameStateId)
                        .addSystemSeatIds(seatId.value)
                        .setGameStateMessage(gsm)
                        .build(),
                )
                terminal?.let {
                    add(
                        it.intermission
                            .toBuilder()
                            .setMsgId(planner.nextMsgId())
                            .setGameStateId(gameStateId)
                            .build(),
                    )
                }
                horizonMessage?.let {
                    add(
                        it
                            .toBuilder()
                            .setMsgId(planner.nextMsgId())
                            .setGameStateId(gameStateId)
                            .build(),
                    )
                }
            }
        if (owner.bridge.humanVsHuman) feed.queue.clear()
        owner.cutInstaller.install(
            feed,
            PreparedCut.prepare(prior, planner, messages, transition, closesPlaybackFrame = false),
            replaces = undeliveredDecisionBatch(feed, prompt, horizon),
            onInstalled = {
                prompt?.let { pending -> pending.bindLocked(messages.last(), messages) }
                horizon?.let { owner.actions.bindReconnectHorizon(it, gameStateId, messages) }
                if (mulliganPrompt != null && !owner.bridge.humanVsHuman) {
                    currentMulliganBatch = messages
                    messages.singleOrNull { it.hasMulliganReq() }?.let { currentKeepRequest = it }
                }
            },
            onFailure = owner::fail,
        )
        return gameStateId
    }

    /** The still-queued batch carrying the decision a reconnect re-sends, retired in favour of the re-sent copy. */
    private fun undeliveredDecisionBatch(
        feed: MatchCutCoordinator.ViewerFeed,
        prompt: PromptReconnectHorizon?,
        horizon: MatchActionWindowRuntime.ReconnectHorizon?,
    ): List<GREToClientMessage> =
        prompt
            ?.let { pending -> feed.queue.firstOrNull { batch -> batch.messages.any { it.msgId == pending.request.msgId } } }
            ?.messages
            ?: horizon
                ?.publishedBatch
                ?.takeIf { batch -> feed.queue.any { it.messages === batch } }
            ?: currentMulliganBatch
                ?.takeIf { batch -> feed.queue.any { it.messages === batch } }
                .orEmpty()

    /** Claim the automatic Familiar startup transition once both match seats are connected. */
    fun claimFamiliarStartup(): Boolean =
        synchronized(owner.feedLock) {
            if (familiarStartupClaimed) {
                false
            } else {
                familiarStartupClaimed = true
                true
            }
        }

    fun publishDealHand(
        seatId: SeatId,
        deletedInstanceIds: List<Int> = emptyList(),
    ): Int =
        withPlan(seatId) { prior, planner, gameStateId ->
            val prepared =
                prepare {
                    LifecycleMessageMaterializer.dealHand(
                        planner.nextMsgId(),
                        gameStateId,
                        owner.bridge,
                        seatId,
                        deletedInstanceIds,
                    )
                }
            install(seatId, prior, planner, prepared)
            gameStateId
        }

    fun publishDealHandMulligan(seatId: SeatId): Int =
        withPlan(seatId) { prior, planner, gameStateId ->
            val prepared =
                prepare {
                    LifecycleMessageMaterializer.dealHandMulliganSeat2(
                        planner.nextMsgId(),
                        gameStateId,
                        owner.bridge,
                    )
                }
            install(seatId, prior, planner, prepared)
            gameStateId
        }

    fun publishMulliganRequest(
        seatId: SeatId,
        mulliganCount: Int,
        numCards: Int,
    ): Int =
        withPlan(seatId) { prior, planner, gameStateId ->
            val prepared =
                prepare {
                    LifecycleMessageMaterializer.mulliganReqSeat1(
                        planner.nextMsgId(),
                        gameStateId,
                        owner.bridge,
                        mulliganCount,
                        numCards,
                    )
                }
            install(seatId, prior, planner, prepared)
            currentKeepRequest = prepared.messages.single { it.hasMulliganReq() }
            currentMulliganBatch = prepared.messages
            gameStateId
        }

    fun publishMulliganTuck(seatId: SeatId): Int =
        withPlan(seatId) { prior, planner, gameStateId ->
            val prompt = checkNotNull(owner.bridge.mulliganBridge(seatId).pendingPrompt())
            val prepared =
                prepare {
                    LifecycleMessageMaterializer.mulliganTuck(
                        planner.nextMsgId(),
                        gameStateId,
                        owner.bridge,
                        seatId,
                        prompt,
                    )
                }
            install(seatId, prior, planner, prepared)
            currentMulliganBatch = prepared.messages
            gameStateId
        }

    fun publishMulliganRedraw(
        seatId: SeatId,
        facts: MulliganRedrawFacts,
    ): Int =
        withPlan(seatId) { prior, planner, dealGameStateId ->
            val requestGameStateId = planner.nextGsId()
            val prepared =
                prepare {
                    LifecycleMessageMaterializer.mulliganRedraw(
                        planner.nextMsgId(),
                        dealGameStateId,
                        requestGameStateId,
                        owner.bridge,
                        seatId,
                        owner.registeredViewers(),
                        facts.reportedMulliganCount,
                        facts.numCards,
                    )
                }
            install(
                seatId,
                prior,
                planner,
                prepared,
                hooks = CutInstallHooks(beforeInstall = beforeRedrawInstall, afterInstall = afterRedrawInstall),
            )
            currentKeepRequest = prepared.messages.lastOrNull { it.hasMulliganReq() }
            currentMulliganBatch = prepared.messages
            requestGameStateId
        }

    fun publishPuzzleInitial(
        seatId: SeatId,
        actionId: String,
    ): PuzzleInitialPublication =
        withPlan(seatId) { prior, planner, gameStateId ->
            val prepared = prepare { preparePuzzleInitial(seatId, actionId, gameStateId, planner) }
            install(
                seatId,
                prior,
                planner,
                prepared.messages,
                prepared.replaces.orEmpty(),
                actionId.takeIf { prepared.replaces != null },
                initialActionId = actionId.takeIf { prepared.kind == PendingActionKind.PRIORITY },
            )
            if (initialPublication == null) {
                initialPublication =
                    InitialPublication(
                        gameStateId,
                        owner.bridge
                            .projectionStateSnapshot()
                            .sequence.committedOutputOrdinal,
                        listOf(PreparedViewerOutput(seatId, listOf(prepared.messages.messages))),
                    )
            }
            PuzzleInitialPublication(
                gameStateId = gameStateId,
                kind = prepared.kind,
                deliveryBoundaryMsgId = prepared.messages.nextMsgId,
            )
        }

    fun publishPuzzleReplacement(
        seatId: SeatId,
        deletedInstanceIds: List<Int>,
        actionId: String,
    ): PuzzleReplacementPublication =
        withPlan(seatId) { prior, planner, gameStateId ->
            val prepared = prepare { preparePuzzleReplacement(seatId, deletedInstanceIds, actionId, gameStateId, planner) }
            install(
                seatId,
                prior,
                planner,
                prepared.messages,
                prepared.replaces.orEmpty(),
                actionId.takeIf { prepared.replaces != null },
            )
            PuzzleReplacementPublication(
                gameStateId = gameStateId,
                objectCount = prepared.objectCount,
                zoneCount = prepared.zoneCount,
            )
        }

    fun publishFullState(seatId: SeatId): FullStatePublication =
        withPlan(seatId) { prior, planner, gameStateId ->
            val full = owner.feed(seatId).builder.prepareFullState(checkNotNull(owner.bridge.getGame()), gameStateId)
            val messages =
                listOf(
                    GREToClientMessage
                        .newBuilder()
                        .setType(GREMessageType.GameStateMessage_695e)
                        .setMsgId(planner.nextMsgId())
                        .setGameStateId(gameStateId)
                        .addSystemSeatIds(seatId.value)
                        .setGameStateMessage(full.result.gsm)
                        .build(),
                    GREToClientMessage
                        .newBuilder()
                        .setType(GREMessageType.ActionsAvailableReq_695e)
                        .setMsgId(planner.nextMsgId())
                        .setGameStateId(gameStateId)
                        .addSystemSeatIds(seatId.value)
                        .setActionsAvailableReq(full.result.actions)
                        .setPrompt(Prompt.newBuilder().setPromptId(leyline.game.mapping.PromptIds.PASS_PRIORITY).build())
                        .build(),
                )
            owner.cutInstaller.install(
                owner.feed(seatId),
                PreparedCut.prepare(prior, planner, messages, full.transition, closesPlaybackFrame = false),
                onFailure = owner::fail,
            )
            FullStatePublication(gameStateId, full.result.gsm.gameObjectsCount, full.result.gsm.zonesCount)
        }

    private inline fun <T> withPlan(
        seatId: SeatId,
        block: (ProjectionState, LogicalSequencePlanner, Int) -> T,
    ): T {
        owner.registerViewer(seatId)
        return synchronized(owner.feedLock) {
            owner.ensureOpen()
            val prior = owner.bridge.projectionStateSnapshot()
            val planner = LogicalSequencePlanner(prior.sequence)
            block(prior, planner, planner.nextGsId())
        }
    }

    private fun install(
        seatId: SeatId,
        prior: ProjectionState,
        planner: LogicalSequencePlanner,
        prepared: LifecycleMessageMaterializer.LifecycleMessages,
        replaces: List<GREToClientMessage> = emptyList(),
        synchronizationActionId: String? = null,
        hooks: CutInstallHooks = CutInstallHooks(),
        initialActionId: String? = null,
    ) {
        planner.setMsgId(prepared.nextMsgId)
        owner.cutInstaller.install(
            feed = owner.feed(seatId),
            cut = PreparedCut.prepare(prior, planner, prepared.messages, prepared.transition, closesPlaybackFrame = false),
            hooks = hooks,
            replaces = replaces,
            onInstalled = {
                synchronizationActionId?.let { owner.actions.markSynchronizationPublished(seatId, it, prepared.messages) }
                initialActionId?.let { owner.actions.bindInitialPublication(it, prepared.messages) }
            },
            onFailure = owner::fail,
        )
    }

    private inline fun <T> prepare(block: () -> T): T =
        try {
            block()
        } catch (ex: Exception) {
            owner.fail(ex)
        }

    private fun preparePuzzleInitial(
        seatId: SeatId,
        actionId: String,
        gameStateId: Int,
        planner: LogicalSequencePlanner,
    ): PreparedPuzzleInitial {
        val pending = checkNotNull(owner.bridge.actionBridge(seatId).exactPending(actionId))
        val initial =
            LifecycleMessageMaterializer.puzzleInitialBundle(
                seatId,
                owner.matchId,
                planner.nextMsgId(),
                gameStateId,
                owner.bridge,
                includePriorityPrompt = pending.state.kind != PendingActionKind.SYNC_ONLY,
            )
        if (pending.state.kind != PendingActionKind.SYNC_ONLY) {
            val actions = checkNotNull(owner.bridge.bindInitialPuzzleHorizon(actionId, gameStateId))
            val request = LifecycleMessageMaterializer.puzzleActionsReq(initial.nextMsgId, gameStateId, seatId, actions)
            return PreparedPuzzleInitial(
                pending.state.kind,
                LifecycleMessageMaterializer.lifecycleMessages(
                    initial.messages + request.messages,
                    request.nextMsgId,
                    initial.transition,
                ),
            )
        }
        planner.setMsgId(initial.nextMsgId)
        val synchronization = prepareSynchronization(seatId, actionId, checkNotNull(initial.transition), planner)
        return PreparedPuzzleInitial(
            pending.state.kind,
            LifecycleMessageMaterializer.lifecycleMessages(
                initial.messages + synchronization.messages,
                planner.currentMsgId() + 1,
                synchronization.transition,
            ),
            synchronization.replaces,
        )
    }

    private fun preparePuzzleReplacement(
        seatId: SeatId,
        deletedInstanceIds: List<Int>,
        actionId: String,
        gameStateId: Int,
        planner: LogicalSequencePlanner,
    ): PreparedPuzzleReplacement {
        val pending = checkNotNull(owner.bridge.actionBridge(seatId).exactPending(actionId))
        val full = owner.feed(seatId).builder.prepareFullState(checkNotNull(owner.bridge.getGame()), gameStateId)
        val gsm =
            full.result.gsm
                .toBuilder()
                .addAllDiffDeletedInstanceIds(deletedInstanceIds)
                .build()
        val state =
            GREToClientMessage
                .newBuilder()
                .setType(GREMessageType.GameStateMessage_695e)
                .setMsgId(planner.nextMsgId())
                .setGameStateId(gameStateId)
                .addSystemSeatIds(seatId.value)
                .setGameStateMessage(gsm)
                .build()
        if (pending.state.kind == PendingActionKind.SYNC_ONLY) {
            val synchronization = prepareSynchronization(seatId, actionId, full.transition, planner)
            return PreparedPuzzleReplacement(
                LifecycleMessageMaterializer.lifecycleMessages(
                    listOf(state) + synchronization.messages,
                    planner.currentMsgId() + 1,
                    synchronization.transition,
                ),
                synchronization.replaces,
                full.result.gsm.gameObjectsCount,
                full.result.gsm.zonesCount,
            )
        }
        val actions = checkNotNull(owner.bridge.bindInitialPuzzleHorizon(actionId, gameStateId))
        val request =
            GREToClientMessage
                .newBuilder()
                .setType(GREMessageType.ActionsAvailableReq_695e)
                .setMsgId(planner.nextMsgId())
                .setGameStateId(gameStateId)
                .addSystemSeatIds(seatId.value)
                .setActionsAvailableReq(actions)
                .setPrompt(Prompt.newBuilder().setPromptId(leyline.game.mapping.PromptIds.PASS_PRIORITY).build())
                .build()
        return PreparedPuzzleReplacement(
            LifecycleMessageMaterializer.lifecycleMessages(
                listOf(state, request),
                planner.currentMsgId() + 1,
                full.transition,
            ),
            objectCount = full.result.gsm.gameObjectsCount,
            zoneCount = full.result.gsm.zonesCount,
        )
    }

    private data class PreparedSynchronization(
        val messages: List<GREToClientMessage>,
        val transition: ProjectionTransition,
        val replaces: List<GREToClientMessage>,
    )

    private fun prepareSynchronization(
        seatId: SeatId,
        actionId: String,
        lifecycleTransition: ProjectionTransition,
        planner: LogicalSequencePlanner,
    ): PreparedSynchronization {
        val phase =
            owner
                .feed(seatId)
                .builder
                .preparePhaseTransitionDiff(
                    checkNotNull(owner.bridge.getGame()),
                    planner,
                    priorityActions = ActionsAvailableReq.getDefaultInstance(),
                    includePriorityPrompt = false,
                    priorProjection = lifecycleTransition.nextState,
                )
        val phaseTransition = checkNotNull(phase.transition)
        return PreparedSynchronization(
            phase.bundle.messages,
            lifecycleTransition.copy(
                nextState = phaseTransition.nextState.copy(revision = lifecycleTransition.expectedRevision + 1),
            ),
            owner.actions.synchronizationBatch(actionId),
        )
    }
}
