package leyline.match

import leyline.bridge.coord.MulliganRedrawFacts
import leyline.bridge.types.MulliganPhase
import leyline.bridge.types.SeatId
import leyline.config.EngineSettings
import leyline.game.state.GameBridge
import org.slf4j.LoggerFactory
import wotc.mtgo.gre.external.messaging.Messages.*

/**
 * Mulligan flow delegate for [MatchHandler]. Owns the per-seat mulligan state
 * (hand grpIds, mull count, London tuck) and is testable without a live Netty
 * channel.
 *
 * Uses provider lambdas for session/matchId/seatId to avoid holding
 * [MatchConnection] references directly. Cross-seat lookups (e.g. sending the
 * opponent's DealHand) go through [MatchRegistry.getConnection] → peer's
 * [MulliganHandler], which requires both seat handlers to be registered first.
 */
class MulliganHandler(
    private val engineSettings: EngineSettings,
    private val registry: MatchRegistry,
    private val sessionProvider: () -> GameOps?,
    private val matchIdProvider: () -> String,
    private val seatIdProvider: () -> SeatId,
) {
    private val log = LoggerFactory.getLogger(MulliganHandler::class.java)

    val mulliganCount: Int
        get() {
            val bridge = session?.gameBridge ?: return 0
            return if (seatId == bridge.seating.humanSeat) bridge.mulliganBridge(seatId).redrawCount else 0
        }

    var seat1Hand: List<Int> = emptyList()
    var seat2Hand: List<Int> = emptyList()

    private val session get() = sessionProvider()
    private val matchId get() = matchIdProvider()
    private val seatId: SeatId get() = seatIdProvider()

    /** Release the engine only after both independent player sessions have initial state. */
    fun startPlayersIfReady() {
        val bridge = registry.getMatch(matchId)?.bridge ?: return
        if (!bridge.humanVsHuman) return
        val bothAttached = listOf(SeatId(1), SeatId(2)).all { registry.getConnection(matchId, it)?.session is MatchSession }
        if (!bothAttached) return
        bridge.releaseHumanStartup()
    }

    /** Progress the automatic Familiar startup once both seats have live sessions. */
    fun startFamiliarIfReady() {
        val match = registry.getMatch(matchId)
        if (match?.bridge?.isPuzzle == true) {
            return
        }

        val bridge = match?.bridge ?: return
        val playerConnection = registry.getConnection(matchId, bridge.seating.humanSeat) ?: return
        val familiarConnection = registry.getConnection(matchId, bridge.seating.familiarSeat) ?: return
        if (playerConnection.session !is MatchSession || familiarConnection.session !is FamiliarSession) return
        if (!bridge.cutCoordinator.lifecycle.claimFamiliarStartup()) return

        familiarConnection.mulliganHandler.publishFamiliarStartup(playerConnection, bridge)
    }

    private fun publishFamiliarStartup(
        playerConnection: MatchConnection,
        bridge: GameBridge,
    ) {
        if (engineSettings.skipMulligan) {
            log.info("Match Door GRE: skipMulligan — bypassing mulligan phase")
            sendDealHandViaConnection(session, bridge)
            playerConnection.mulliganHandler.sendDealHandPublic()
            playerConnection.session?.onMulliganKeep()
        } else {
            log.info("Match Door GRE: seat {} chose starting player", seatId.value)
            sendDealHandAndMulligan()
            playerConnection.mulliganHandler.sendDealHandPublic()
            playerConnection.mulliganHandler.sendMulliganReq()
            playerConnection.armRuntimeDeliveryObserver()
        }
    }

    /** Handle MulliganResp — keep or mulligan decision. */
    fun onMulliganResp(greMsg: ClientToGREMessage) = completeHandoff { handleMulliganResp(it, greMsg) }

    private fun handleMulliganResp(
        s: GameOps,
        greMsg: ClientToGREMessage,
    ) {
        val bridge = s.gameBridge
        if (bridge.isPuzzle) {
            log.info("Match Door GRE: ignoring MulliganResp for puzzle")
            return
        }
        if (!bridge.isInteractiveSeat(seatId)) return // Familiar — no action

        val decision = greMsg.mulliganResp.decision
        if (bridge.humanVsHuman) {
            when (decision) {
                MulliganOption.AcceptHand -> bridge.submitKeep(seatId)
                MulliganOption.Mulligan -> bridge.submitMull(seatId)
                else -> Unit
            }
            return
        }
        log.info("Match Door GRE: seat {} mulligan decision={}", seatId.value, decision)

        when (decision) {
            MulliganOption.AcceptHand -> {
                val cardsToTuck = bridge.mulliganBridge(seatId).pendingPrompt()?.mulliganCount ?: return
                if (!bridge.submitKeep(seatId)) return
                if (cardsToTuck > 0) {
                    bridge.awaitTuckReady()
                    publishAndDeliver(s, bridge, "mulligan_tuck") { bridge.cutCoordinator.lifecycle.publishMulliganTuck(seatId) }
                    return
                }
                s.onMulliganKeep()
            }
            MulliganOption.Mulligan,
            MulliganOption.None_a2b7,
            MulliganOption.UNRECOGNIZED,
            -> {
                if (!bridge.submitMull(seatId)) return
                seat1Hand = bridge.getHandGrpIds(SeatId(1))
                sendMulliganRedraw(
                    MulliganRedrawFacts(
                        reportedMulliganCount = bridge.mulliganBridge(seatId).redrawCount,
                        numCards = seat1Hand.size,
                    ),
                )
            }
        }
    }

    /** Handle GroupResp — London tuck. */
    fun onGroupResp(greMsg: ClientToGREMessage) = completeHandoff { handleGroupResp(it, greMsg) }

    private fun handleGroupResp(
        s: GameOps,
        greMsg: ClientToGREMessage,
    ) {
        val bridge = s.gameBridge
        if (!bridge.isInteractiveSeat(seatId)) return

        val groups = greMsg.groupResp.groupsList
        val prompt = bridge.mulliganBridge(seatId).pendingPrompt() ?: return
        if (prompt.phase != MulliganPhase.WaitingTuck || groups.size != 2) return
        val handCards = bridge.getHandCards(seatId)
        val eligible = handCards.associateBy { bridge.instance(it).value }
        val keptIds = groups[0].idsList
        val tuckIds = groups[1].idsList
        val allIds = keptIds + tuckIds
        if (tuckIds.size != prompt.cardsToTuck ||
            keptIds.size != handCards.size - prompt.cardsToTuck ||
            allIds.size != allIds.toSet().size ||
            allIds.toSet() != eligible.keys
        ) {
            return
        }
        val tuckCards = tuckIds.map { eligible.getValue(it) }
        if (!bridge.submitTuck(seatId, tuckCards)) return
        if (!bridge.humanVsHuman) s.onMulliganKeep()
    }

    /** Failed pre-game completion releases the existing match owner, outside sessionLock. */
    private inline fun completeHandoff(block: (GameOps) -> Unit) {
        val original = session ?: return
        val bridge = original.gameBridge
        val originalMatchId = original.matchId
        val originalSeatId = original.seatId
        try {
            block(original)
        } catch (failure: InterruptedException) {
            Thread.interrupted()
            failHandoff(bridge, originalMatchId, originalSeatId, failure, interrupted = true)
        } catch (failure: Throwable) {
            failHandoff(bridge, originalMatchId, originalSeatId, failure, interrupted = Thread.interrupted())
        }
    }

    private fun failHandoff(
        bridge: GameBridge,
        matchId: String,
        seatId: SeatId,
        failure: Throwable,
        interrupted: Boolean,
    ): Nothing {
        try {
            bridge.cutCoordinator.shutdown(failure)
            registry.teardownMatch(matchId, MatchTeardownReason.Exception, seatId, fallbackBridge = bridge, expectedBridge = bridge)
        } catch (cleanupFailure: Throwable) {
            if (cleanupFailure !== failure) failure.addSuppressed(cleanupFailure)
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
        throw failure
    }

    // --- Senders ---

    /**
     * DealHand via any SessionOps (works for both MatchSession and FamiliarSession).
     * Used when ChooseStartingPlayerResp arrives on the Familiar channel with skipMulligan.
     */
    private fun sendDealHandViaConnection(
        s: SessionOps?,
        bridge: GameBridge?,
    ) {
        if (s == null || bridge == null) return
        bridge.cutCoordinator.lifecycle.publishDealHand(seatId)
        deliverTemplate(s, bridge, "deal_hand")
    }

    /** DealHand only — public for cross-connection calls. */
    fun sendDealHandPublic() {
        sendDealHand()
    }

    /** DealHand only (no MulliganReq) for this handler's seat. */
    private fun sendDealHand(diffDeletedInstanceIds: List<Int> = emptyList()) {
        val s = session ?: return
        val bridge = s.gameBridge
        bridge.cutCoordinator.lifecycle.publishDealHand(seatId, diffDeletedInstanceIds)
        deliverTemplate(s, bridge, "deal_hand")
    }

    /**
     * MulliganReq sequence for seat 1.
     *
     * @param reportedMulliganCount mulliganCount for the proto (default: internal counter).
     * @param numCards NumberOfCards prompt value (default: 7 for London).
     */
    fun sendMulliganReq(
        reportedMulliganCount: Int = mulliganCount,
        numCards: Int = 7,
    ) {
        val s = session ?: return
        val bridge = s.gameBridge
        bridge.cutCoordinator.lifecycle.publishMulliganRequest(seatId, reportedMulliganCount, numCards)
        deliverTemplate(s, bridge, "mulligan_request")
    }

    private fun sendMulliganRedraw(facts: MulliganRedrawFacts) {
        val s = session ?: return
        val bridge = s.gameBridge
        publishAndDeliver(s, bridge, "mulligan_redraw") { bridge.cutCoordinator.lifecycle.publishMulliganRedraw(seatId, facts) }
    }

    /** DealHand + MulliganReq bundled (for seat 2). */
    private fun sendDealHandAndMulligan() {
        val s = session ?: return
        val bridge = s.gameBridge
        bridge.cutCoordinator.lifecycle.publishDealHandMulligan(seatId)
        deliverTemplate(s, bridge, "deal_hand_and_mulligan_request")
    }

    /**
     * Publish a lifecycle cut answering this connection's response and deliver it
     * before the response returns.
     *
     * A player connection's runtime delivery observer stays armed during
     * mulligans so an engine auto-keep reaches the client. It drains under
     * `sessionLock`; holding that lock from publication through delivery keeps the
     * observer from taking this response's batch. Engine readiness waits stay
     * outside the lock. Sessions without a player connection have no observer.
     */
    private inline fun publishAndDeliver(
        s: SessionOps,
        bridge: GameBridge,
        template: String,
        publish: () -> Unit,
    ) {
        val lock = (s as? MatchSession)?.connection?.sessionLock
        if (lock == null) {
            publish()
            deliverTemplate(s, bridge, template)
            return
        }
        synchronized(lock) {
            publish()
            deliverTemplate(s, bridge, template)
        }
    }

    private fun deliverTemplate(
        s: SessionOps,
        bridge: GameBridge,
        template: String,
    ) {
        s.deliverLifecycle(bridge)
        Tap.outboundTemplate(template, matchId = matchId, seat = seatId.value)
    }
}
