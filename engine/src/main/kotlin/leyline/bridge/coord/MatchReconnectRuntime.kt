package leyline.bridge.coord

import leyline.bridge.handoff.MulliganBridge
import leyline.bridge.types.SeatId
import leyline.game.bundle.GsmBuilder
import leyline.game.bundle.GsmFrame
import leyline.game.bundle.LifecycleMessageMaterializer
import leyline.game.bundle.LogicalSequencePlanner
import leyline.game.mapping.ZoneIds
import leyline.game.state.ProjectionTransition
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameInfo
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.GameStateType
import wotc.mtgo.gre.external.messaging.Messages.GameStateUpdate

/** Rebases one seat's committed state and rebinds the decision waiting for that seat. */
internal class MatchReconnectRuntime(
    private val owner: MatchCutCoordinator,
) {
    fun pendingPrompt(seatId: SeatId): PromptReconnectHorizon? =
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

    fun publish(
        seatId: SeatId,
        initialConnectResponse: GREToClientMessage?,
        actionHorizon: MatchActionWindowRuntime.ReconnectHorizon?,
        mulliganPrompt: MulliganBridge.PendingPrompt?,
        currentKeepRequest: GREToClientMessage?,
        currentMulliganBatch: List<GREToClientMessage>?,
        onSoloMulliganReissued: (List<GREToClientMessage>) -> Unit,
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
        val rebasedFull = rebase(retainedFull, gameStateId, terminal?.finalState?.gameStateMessage?.gameInfo)
        val handInstanceIds =
            rebasedFull.zonesList
                .firstOrNull { it.zoneId == ZoneIds.handOf(seatId.value) }
                ?.objectInstanceIdsList
                .orEmpty()
        // A pending prompt is the innermost decision: the action window that led to it is no longer open.
        val prompt = pendingPrompt(seatId).takeIf { mulliganPrompt == null && terminal == null }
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
        val messages =
            buildList {
                initialConnectResponse?.let { add(currentConnectResponse(it, planner.nextMsgId())) }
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
            replaces = undeliveredDecisionBatch(feed, prompt, horizon, currentMulliganBatch),
            onInstalled = {
                prompt?.let { pending -> pending.bindLocked(messages.last(), messages) }
                horizon?.let { owner.actions.bindReconnectHorizon(it, gameStateId, messages) }
                if (mulliganPrompt != null && !owner.bridge.humanVsHuman) {
                    onSoloMulliganReissued(messages)
                }
            },
            onFailure = owner::fail,
        )
        return gameStateId
    }

    private fun rebase(
        retainedFull: GameStateMessage,
        gameStateId: Int,
        terminal: GameInfo?,
    ): GameStateMessage =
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
                    setGameInfo(
                        gameInfo
                            .toBuilder()
                            .setStage(it.stage)
                            .setMatchState(it.matchState)
                            .clearResults()
                            .addAllResults(it.resultsList),
                    )
                }
            }.build()

    /** The still-queued batch carrying the decision a reconnect re-sends, retired in favour of the re-sent copy. */
    private fun undeliveredDecisionBatch(
        feed: MatchCutCoordinator.ViewerFeed,
        prompt: PromptReconnectHorizon?,
        horizon: MatchActionWindowRuntime.ReconnectHorizon?,
        currentMulliganBatch: List<GREToClientMessage>?,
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
}
