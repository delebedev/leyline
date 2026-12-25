package leyline.bridge.coord

import leyline.bridge.types.SeatId
import leyline.config.MatchTimers
import leyline.game.bundle.PROMPT_GRE_TYPES
import leyline.game.timer.SeatClock
import leyline.game.timer.SeatTimer
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.ResultReason
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Every seat's timers as they stood when one cut was committed. */
internal data class ClockReading(
    val atMs: Long,
    val timers: List<SeatTimer>,
)

/**
 * Runs the seats' clocks. A person's clock runs while a request to that seat is open, so the time the
 * engine takes is nobody's. The computer has no requests: its clocks run while no person has one.
 *
 * Every state is read and changed under the coordinator feed lock, in the order the output is committed.
 */
internal class MatchClocks(
    private val owner: MatchCutCoordinator,
) {
    /** Milliseconds from any fixed start. */
    internal var now: () -> Long = { System.nanoTime() / 1_000_000 }

    private var clocks = emptyMap<SeatId, SeatClock>()
    private val asked = mutableSetOf<SeatId>()

    /** What to go back to if the answer being handled settles nothing. */
    private data class BeforeAnswer(
        /** Stopped at the moment the answer arrived. */
        val clock: SeatClock,
        /** The mulligan question answered, because Forge can ask the next one while this answer is handled. */
        val mulliganPrompt: Int?,
    )

    private val beforeAnswer = mutableMapOf<SeatId, BeforeAnswer>()

    private var deadline: CompletableFuture<Unit>? = null

    val enabled: Boolean
        get() = owner.bridge.engineSettings.timer != MatchTimers.Off

    fun reading(): ClockReading? {
        if (!ready()) return null
        return ClockReading(now(), clocks.values.flatMap { it.timers })
    }

    /** Starts the clock of each viewer whose output in this cut asks that viewer something. */
    fun outputCommitted(outputs: List<PreparedViewerOutput>) {
        if (!ready() || owner.gameOver.committed() != null) return
        outputs.forEach { output ->
            if (owner.bridge.isInteractiveSeat(output.seatId) && output.batches.any { it.asks(output.seatId) }) {
                beforeAnswer -= output.seatId
                requested(output.seatId)
            }
        }
    }

    /**
     * Runs [handle] on an answer from [seatId]. The clock stops when the answer arrives. An answer that
     * leaves the request open is no answer, and the clock goes on as if it had not come. An answer that
     * arrives after a loss on time, or from a player who has left the table, is dropped.
     */
    fun answering(
        seatId: SeatId,
        handle: () -> Unit,
    ) {
        synchronized(owner.feedLock) {
            if (owner.gameOver.committed()?.reason == ResultReason.Timeout_ae0a) return
            if (enabled && owner.bridge.departure(seatId).left) return
            if (ready() && seatId in asked) {
                val clock = clocks.getValue(seatId)
                beforeAnswer[seatId] = BeforeAnswer(clock.withdrawn(now()), openMulliganPrompt(seatId))
                settled(seatId, clock.answered())
            }
        }
        try {
            handle()
        } finally {
            synchronized(owner.feedLock) {
                goOnIfStillAsked(seatId)
            }
        }
    }

    /**
     * What the player sent was refused, so the clock goes on as if it had not come.
     * Asking again, now or in a moment, does not give new time.
     */
    fun notAnswered(seatId: SeatId) {
        check(Thread.holdsLock(owner.feedLock)) { "Clock change requires coordinator feed ownership" }
        val before = beforeAnswer[seatId] ?: return
        goOnIfStillAsked(seatId)
        if (seatId !in asked) update(seatId) { before.clock }
    }

    /** What the player sent was a concession: their clock runs until the game's last states stop it. */
    fun conceded(seatId: SeatId) {
        synchronized(owner.feedLock) {
            val before = beforeAnswer.remove(seatId) ?: return
            update(seatId) { before.clock }
            requested(seatId)
        }
    }

    /** The player is out while the others play on. Their clock keeps the time it shows. */
    fun left(seatId: SeatId) {
        synchronized(owner.feedLock) {
            notAnswered(seatId)
            withdrawn(seatId)
        }
    }

    /** The open request to [seatId] is gone without an answer. */
    fun withdrawn(seatId: SeatId) {
        synchronized(owner.feedLock) {
            clocks[seatId]?.takeIf { seatId in asked }?.let { settled(seatId, it.withdrawn(now())) }
        }
    }

    /**
     * Ends the game for a player whose time is used up. The computer never loses on time: its thinking
     * has its own limit, and Forge cannot be stopped in the middle of it.
     */
    fun checkDeadline() {
        val playsOn = owner.bridge.playsOnAfterForfeit
        val loser =
            synchronized(owner.feedLock) {
                if (owner.failure() != null || owner.gameOver.committed() != null) return
                val late =
                    asked.firstOrNull { seat ->
                        losesAt(seat).let { it != null && it <= now() } &&
                            isAsked(seat, openMulliganPrompt(seat))
                    }
                if (late == null) {
                    watchDeadline()
                    return
                }
                // Decided under the lock, so an answer that comes now is too late.
                if (playsOn) owner.bridge.departure(late).leaveOutOfTime() else owner.gameOver.publishTimeout(late)
                late
            }
        if (playsOn) owner.bridge.leaveTable(loser) else owner.bridge.stopAfterForfeit()
    }

    /** Nobody waits for the result of the wake-up, so a failure must end the match itself. */
    private fun checkDeadlineOrFail() {
        try {
            checkDeadline()
        } catch (ex: Exception) {
            log.error("A player's time ran out and the game could not go on", ex)
            owner.fail(ex)
        }
    }

    private fun losesAt(seatId: SeatId) = clocks.getValue(seatId).losesAtMs()

    private fun watchDeadline() {
        deadline?.cancel(false)
        val next = asked.mapNotNull(::losesAt).minOrNull()
        deadline =
            next?.let { at ->
                CompletableFuture<Unit>()
                    .completeOnTimeout(Unit, (at - now()).coerceAtLeast(MIN_WAIT_MS), TimeUnit.MILLISECONDS)
                    .also { it.thenRunAsync(::checkDeadlineOrFail) }
            }
    }

    fun reset() {
        check(Thread.holdsLock(owner.feedLock)) { "Clock reset requires coordinator feed ownership" }
        clocks = emptyMap()
        stop()
    }

    /** Nothing runs out any more. */
    fun stop() {
        asked.clear()
        beforeAnswer.clear()
        watchDeadline()
    }

    /**
     * The game is about to end for [reason]. A decided game ends with the computer's move, if its clock
     * was running. A concession leaves the clocks running in the first final state.
     */
    fun ending(reason: ResultReason) {
        stop()
        if (reason == ResultReason.Concede) return
        if (reason == ResultReason.Game_ae0a) computers().forEach { seat -> update(seat) { it.answered() } }
        ended()
    }

    /** The last states are committed: every clock stands still. */
    fun ended() {
        val end = now()
        clocks = clocks.mapValues { (_, clock) -> clock.withdrawn(end) }
    }

    private fun goOnIfStillAsked(seatId: SeatId) {
        val before = beforeAnswer.remove(seatId) ?: return
        if (!isAsked(seatId, before.mulliganPrompt)) return
        update(seatId) { before.clock }
        requested(seatId)
    }

    private fun requested(seatId: SeatId) {
        asked += seatId
        update(seatId) { it.requested(now()) }
        computers().forEach { seat -> update(seat) { it.answered() } }
        watchDeadline()
    }

    private fun settled(
        seatId: SeatId,
        clock: SeatClock,
    ) {
        asked -= seatId
        update(seatId) { clock }
        if (asked.isEmpty()) computers().forEach { seat -> update(seat) { it.requested(now()) } }
        watchDeadline()
    }

    private fun computers() = clocks.keys.filterNot(owner.bridge::isInteractiveSeat)

    private fun update(
        seatId: SeatId,
        change: (SeatClock) -> SeatClock,
    ) {
        clocks = clocks + (seatId to change(clocks.getValue(seatId)))
    }

    private fun ready(): Boolean {
        if (!enabled) return false
        if (clocks.isEmpty()) clocks = owner.bridge.seatIds.associateWith { SeatClock.inactivityOnly(it.value) }
        return clocks.isNotEmpty()
    }

    private fun isAsked(
        seatId: SeatId,
        mulliganPrompt: Int?,
    ): Boolean =
        owner.gameOver.committed() == null &&
            !owner.bridge.departure(seatId).left &&
            (
                owner.actions.reconnectHorizon(seatId) != null ||
                    owner.lifecycle.pendingPrompt(seatId) != null ||
                    (mulliganPrompt != null && mulliganPrompt == openMulliganPrompt(seatId))
            )

    private fun openMulliganPrompt(seatId: SeatId) = owner.bridge.mulliganBridge(seatId).unansweredPrompt()

    /**
     * The server chooses the starting player itself, so that request waits for nobody. A `PromptReq` only
     * tells something, such as the result of a coin flip.
     */
    private fun List<GREToClientMessage>.asks(seatId: SeatId) =
        any {
            it.type in PROMPT_GRE_TYPES &&
                it.type !in ASKS_NOTHING &&
                seatId.value in it.systemSeatIdsList
        }

    private companion object {
        val log: Logger = LoggerFactory.getLogger(MatchClocks::class.java)
        val ASKS_NOTHING = setOf(GREMessageType.ChooseStartingPlayerReq_695e, GREMessageType.PromptReq)
        const val MIN_WAIT_MS = 10L
    }
}
