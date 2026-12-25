package leyline.bridge.coord

import leyline.bridge.types.SeatId
import leyline.config.MatchTimers
import leyline.game.bundle.PROMPT_GRE_TYPES
import leyline.game.timer.SeatClock
import leyline.game.timer.SeatTimer
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage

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
     * leaves the request open is no answer, and the clock goes on as if it had not come.
     */
    fun <T> answering(
        seatId: SeatId,
        handle: () -> T,
    ): T {
        synchronized(owner.feedLock) {
            if (ready() && seatId in asked) {
                val clock = clocks.getValue(seatId)
                beforeAnswer[seatId] = BeforeAnswer(clock.withdrawn(now()), openMulliganPrompt(seatId))
                settled(seatId, clock.answered())
            }
        }
        try {
            return handle()
        } finally {
            synchronized(owner.feedLock) {
                goOnIfStillAsked(seatId)
            }
        }
    }

    /** The answer being handled was refused. Asking again, now or in a moment, does not give new time. */
    fun refused(seatId: SeatId) {
        check(Thread.holdsLock(owner.feedLock)) { "Clock change requires coordinator feed ownership" }
        val before = beforeAnswer[seatId] ?: return
        goOnIfStillAsked(seatId)
        if (seatId !in asked) update(seatId) { before.clock }
    }

    /** The clock of the request that the answer being handled belongs to, for [undone]. */
    fun answeredClock(seatId: SeatId): SeatClock? = synchronized(owner.feedLock) { beforeAnswer[seatId]?.clock }

    /** An answer that was accepted could not be carried out, so its request comes back with the time it had used. */
    fun undone(
        seatId: SeatId,
        clock: SeatClock,
    ) {
        synchronized(owner.feedLock) {
            if (seatId !in asked) update(seatId) { clock }
        }
    }

    /** The open request to [seatId] is gone without an answer. */
    fun withdrawn(seatId: SeatId) {
        synchronized(owner.feedLock) {
            clocks[seatId]?.takeIf { seatId in asked }?.let { settled(seatId, it.withdrawn(now())) }
        }
    }

    fun reset() {
        check(Thread.holdsLock(owner.feedLock)) { "Clock reset requires coordinator feed ownership" }
        clocks = emptyMap()
        asked.clear()
        beforeAnswer.clear()
    }

    /** The game is over: every clock returns to its start value. */
    fun finish() {
        asked.clear()
        beforeAnswer.clear()
        clocks = clocks.mapValues { (_, clock) -> clock.answered() }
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
    }

    private fun settled(
        seatId: SeatId,
        clock: SeatClock,
    ) {
        asked -= seatId
        update(seatId) { clock }
        if (asked.isEmpty()) computers().forEach { seat -> update(seat) { it.requested(now()) } }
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
        val ASKS_NOTHING = setOf(GREMessageType.ChooseStartingPlayerReq_695e, GREMessageType.PromptReq)
    }
}
