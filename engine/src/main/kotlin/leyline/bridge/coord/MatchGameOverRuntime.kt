package leyline.bridge.coord

import forge.game.player.GameLossReason
import forge.game.player.Player
import leyline.bridge.types.SeatId
import leyline.bridge.types.opponent
import leyline.game.annotations.AnnotationLossReason
import leyline.game.bundle.LogicalSequencePlanner
import leyline.game.state.ProjectionTransition
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.ResultReason
import wotc.mtgo.gre.external.messaging.Messages.ResultType

/** Immutable terminal semantics committed with the game-over cut. */
internal data class GameOverOutcome(
    val result: ResultType,
    val winningTeam: Int,
    val reason: ResultReason,
    val losingPlayerSeatId: Int,
    val lossReason: AnnotationLossReason,
)

/** Owns materialization and publication of the terminal lifecycle cut. */
internal class MatchGameOverRuntime(
    private val owner: MatchCutCoordinator,
) {
    internal var beforeMaterialization: (() -> Unit)? = null
    internal var beforeInstall: (() -> Unit)? = null
    private var committedOutcome: GameOverOutcome? = null
    private var terminalReconnect = emptyMap<SeatId, TerminalReconnect>()

    internal data class TerminalReconnect(
        val finalState: GREToClientMessage,
        val intermission: GREToClientMessage,
    )

    fun reconnectMessages(seatId: SeatId): TerminalReconnect? = synchronized(owner.feedLock) { terminalReconnect[seatId] }

    fun committed(): GameOverOutcome? = synchronized(owner.feedLock) { committedOutcome }

    /** Materialize terminal semantics while the engine still owns the live Forge graph. */
    fun publishFromEngine(seatId: SeatId) {
        val game = owner.bridge.getGame() ?: owner.fail(IllegalStateException("Game unavailable"))
        check(game.isGameOver) { "Engine terminal outcome requires a completed game" }
        val players =
            owner.bridge.seatIds.map { it to owner.bridge.getPlayer(it) }
        val winner = players.firstOrNull { (_, player) -> player?.getOutcome()?.hasWon() == true }
        val winningTeam = winner?.let { (seat, player) -> if (game.rules.hasSharedTeamTurns()) checkNotNull(player).team else seat.value }
        val lastLoss = game.lostPlayers.lastOrNull()
        val losingPlayer =
            players.lastOut(lastLoss).takeIf { winner != null }
                ?: players.firstOrNull { (_, player) -> player?.hasLost() == true && winner != null }
        publish(
            seatId,
            GameOverOutcome(
                result = if (winner == null) ResultType.Draw_a544 else ResultType.WinLoss,
                winningTeam = winningTeam ?: 0,
                reason = resultReasonFor(losingPlayer?.first, losingPlayer?.second),
                losingPlayerSeatId = losingPlayer?.first?.value ?: 0,
                lossReason = lossReasonFor(losingPlayer?.first, losingPlayer?.second),
            ),
        )
    }

    /** The match ends when its last person is out, even if AIs play on. The result names that person. */
    fun publishEveryPersonOut(seatId: SeatId) {
        val people = owner.bridge.people.map { it to owner.bridge.getPlayer(it) }
        val lastLoss =
            owner.bridge
                .getGame()
                ?.lostPlayers
                ?.lastOrNull { lost -> people.any { (_, player) -> player === lost } }
        val (lastSeat, last) = checkNotNull(people.lastOut(lastLoss)) { "Nobody has lost" }
        publish(
            seatId,
            GameOverOutcome(
                result = ResultType.WinLoss,
                winningTeam = 0,
                reason = resultReasonFor(lastSeat, last),
                losingPlayerSeatId = lastSeat.value,
                lossReason = lossReasonFor(lastSeat, last),
            ),
        )
    }

    /** The player whose loss came last. Forge removes several players who left together in seat order, so those go by when they left. */
    private fun List<Pair<SeatId, Player?>>.lastOut(lastLoss: Player?): Pair<SeatId, Player?>? =
        if (lastLoss?.conceded() == true) {
            filter { (_, player) -> player?.conceded() == true }.maxByOrNull { (seat, _) ->
                owner.bridge.departure(seat).leftAtNanos
                    ?: Long.MIN_VALUE
            }
        } else {
            firstOrNull { (_, player) -> player != null && player === lastLoss }
        }

    private fun resultReasonFor(
        seatId: SeatId?,
        loser: Player?,
    ): ResultReason =
        when {
            lostOnTime(seatId, loser) -> ResultReason.Timeout_ae0a
            loser?.conceded() == true -> ResultReason.Concede
            else -> ResultReason.Game_ae0a
        }

    private fun lossReasonFor(
        seatId: SeatId?,
        loser: Player?,
    ): AnnotationLossReason =
        if (lostOnTime(seatId, loser)) AnnotationLossReason.Unspecified else annotationLossReasonFor(loser?.outcome?.lossState)

    /** Forge takes a player out of a game the others play on by a concession, whatever the reason. */
    private fun lostOnTime(
        seatId: SeatId?,
        loser: Player?,
    ) = loser?.conceded() == true && seatId != null && owner.bridge.departure(seatId).outOfTime

    fun publishConcession(seatId: SeatId) {
        owner.clocks.conceded(seatId)
        publishLoss(seatId, ResultReason.Concede, AnnotationLossReason.Concede)
    }

    fun publishTimeout(seatId: SeatId) = publishLoss(seatId, ResultReason.Timeout_ae0a, AnnotationLossReason.Unspecified)

    /** A loss the rules of the game do not decide needs no live Forge observation. */
    private fun publishLoss(
        seatId: SeatId,
        reason: ResultReason,
        lossReason: AnnotationLossReason,
    ) = publish(
        seatId,
        GameOverOutcome(
            result = ResultType.WinLoss,
            winningTeam =
                if (owner.bridge
                        .getGame()
                        ?.rules
                        ?.hasSharedTeamTurns() == true
                ) {
                    owner.bridge
                        .getPlayer(seatId)
                        ?.opponents
                        ?.firstOrNull()
                        ?.team ?: 0
                } else if (owner.bridge.seatIds.size <= 2) {
                    seatId.opponent.value
                } else {
                    owner.bridge.seatIds
                        .singleOrNull { it != seatId && owner.bridge.getPlayer(it)?.hasLost() == false }
                        ?.value ?: 0
                },
            reason = reason,
            losingPlayerSeatId = seatId.value,
            lossReason = lossReason,
        ),
    )

    /** Publish pending resolution facts before the terminal game-over sequence. */
    fun publish(
        seatId: SeatId,
        outcome: GameOverOutcome,
    ) {
        owner.beforePublicationLock?.invoke()
        synchronized(owner.feedLock) {
            owner.ensureOpen()
            committedOutcome?.let { committed ->
                if (committed != outcome && !owner.bridge.sharedTable && committed.reason != ResultReason.Timeout_ae0a) {
                    owner.fail(IllegalStateException("Terminal outcome is already committed"))
                }
                return
            }
            val game = owner.bridge.getGame() ?: owner.fail(IllegalStateException("Game unavailable"))
            owner.requireViewer(seatId)
            val routes = owner.viewerRoutes()
            val initialProjection = owner.bridge.projectionStateSnapshot()
            val planner = LogicalSequencePlanner(initialProjection.sequence)
            val pending =
                try {
                    beforeMaterialization?.invoke()
                    if (owner.bridge.hasPendingEvents()) {
                        owner.feed(seatId).builder.prepareStateOnlyDiff(game, planner, routes)
                    } else {
                        null
                    }
                } catch (ex: Exception) {
                    owner.fail(ex)
                }
            val priorProjection = pending?.transition?.nextState ?: initialProjection
            val terminal =
                try {
                    owner.feed(seatId).builder.prepareGameOverBundle(
                        result = outcome.result,
                        winningTeam = outcome.winningTeam,
                        counter = planner,
                        routes = routes,
                        reason = outcome.reason,
                        losingPlayerSeatId = outcome.losingPlayerSeatId,
                        lossReason = outcome.lossReason,
                        priorProjection = priorProjection,
                    )
                } catch (ex: Exception) {
                    owner.fail(ex)
                }

            val outputs =
                routes.map { route ->
                    val viewer = route.viewer
                    val pendingMessages =
                        pending
                            ?.viewers
                            ?.single { it.seatId == viewer.seatId }
                            ?.batches
                            ?.flatten()
                            .orEmpty()
                    val terminalMessages =
                        terminal.viewers
                            .single { it.seatId == viewer.seatId }
                            .batches
                            .flatten()
                    PreparedViewerOutput(viewer.seatId, listOf(pendingMessages + terminalMessages))
                }
            val transition =
                ProjectionTransition(
                    expectedRevision = initialProjection.revision,
                    nextState = terminal.transition.nextState.copy(revision = initialProjection.revision + 1),
                    acknowledgements = pending?.transition?.acknowledgements ?: terminal.transition.acknowledgements,
                )
            owner.clocks.ending(outcome.reason)
            owner.cutInstaller.install(
                cut =
                    PreparedCut.prepareForViewers(
                        initialProjection,
                        planner,
                        outputs,
                        transition,
                        closesPlaybackFrame = pending != null,
                        playbackOwnerSeatId = seatId.takeIf { pending != null },
                    ),
                hooks = CutInstallHooks(beforeInstall = beforeInstall),
                onInstalled = {
                    committedOutcome = outcome
                    owner.clocks.ended()
                    owner.bridge.prioritySignal.signal()
                    if (owner.bridge.sharedTable) {
                        terminalReconnect =
                            terminal.viewers.associate { viewer ->
                                val messages = viewer.batches.flatten()
                                viewer.seatId to
                                    TerminalReconnect(
                                        messages.last { it.hasGameStateMessage() && it.gameStateMessage.hasGameInfo() },
                                        messages.single { it.hasIntermissionReq() },
                                    )
                            }
                    }
                    owner.feed(seatId).requestedCut = null
                },
            ) { ex -> owner.fail(ex) }
        }
    }

    fun reset() {
        check(Thread.holdsLock(owner.feedLock)) { "Game-over reset requires coordinator feed ownership" }
        committedOutcome = null
        terminalReconnect = emptyMap()
    }
}

internal fun annotationLossReasonFor(lossState: GameLossReason?): AnnotationLossReason =
    when (lossState) {
        GameLossReason.Poisoned -> AnnotationLossReason.Poison
        GameLossReason.Milled -> AnnotationLossReason.DrawFromEmptyLibrary
        GameLossReason.Conceded -> AnnotationLossReason.Concede
        GameLossReason.LifeReachedZero -> AnnotationLossReason.LifeTotal

        GameLossReason.CommanderDamage,
        GameLossReason.IntentionalDraw,
        GameLossReason.OpponentWon,
        GameLossReason.SpellEffect,
        null,
        -> AnnotationLossReason.Unspecified
    }
