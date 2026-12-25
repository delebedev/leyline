package leyline.game.timer

import wotc.mtgo.gre.external.messaging.Messages.TimerBehavior
import wotc.mtgo.gre.external.messaging.Messages.TimerInfo
import wotc.mtgo.gre.external.messaging.Messages.TimerType

/** One timer of one seat. Two equal values are the same clock at every moment, also while it runs. */
data class SeatTimer(
    val id: Int,
    val type: TimerType,
    val behavior: TimerBehavior,
    val durationSec: Int,
    val warningThresholdSec: Int,
    /** Time used up to the last start. */
    val usedMs: Long = 0,
    val runningSinceMs: Long? = null,
) {
    fun elapsedMs(nowMs: Long): Long = (usedMs + (runningSinceMs?.let { nowMs - it } ?: 0)).coerceIn(0, durationSec * 1000L)

    /** When it runs out if nothing stops it. */
    fun endsAtMs(): Long? = runningSinceMs?.let { it + durationSec * 1000L - usedMs }

    fun start(nowMs: Long): SeatTimer = if (runningSinceMs == null) copy(runningSinceMs = nowMs) else this

    fun stop(nowMs: Long): SeatTimer = copy(usedMs = elapsedMs(nowMs), runningSinceMs = null)

    fun reset(): SeatTimer = copy(usedMs = 0, runningSinceMs = null)

    fun info(nowMs: Long): TimerInfo {
        val elapsed = elapsedMs(nowMs)
        return TimerInfo
            .newBuilder()
            .setTimerId(id)
            .setType(type)
            .setDurationSec(durationSec)
            .setElapsedSec((elapsed / 1000).toInt())
            .setElapsedMs(elapsed.toInt())
            .setRunning(runningSinceMs != null)
            .setBehavior(behavior)
            .setWarningThresholdSec(warningThresholdSec)
            .build()
    }
}

/**
 * The clocks of one seat (protocol: stream/Timers). A value without a time source: every event names
 * the moment it happened and gives the clocks that follow.
 */
data class SeatClock(
    val timers: List<SeatTimer>,
) {
    /** The seat has an open request. A request that replaces another one goes on with the same time. */
    fun requested(nowMs: Long): SeatClock = each { it.start(nowMs) }

    /** The player answered: the next request starts from zero. */
    fun answered(): SeatClock = each(SeatTimer::reset)

    /** The request is gone and the player did not answer it. */
    fun withdrawn(nowMs: Long): SeatClock = each { it.stop(nowMs) }

    /** The moment the seat loses if its request stays open. */
    fun losesAtMs(): Long? = timers.mapNotNull { it.endsAtMs() }.minOrNull()

    private fun each(change: (SeatTimer) -> SeatTimer) = copy(timers = timers.map(change))

    companion object {
        /** The inactivity-only set. The timer has the ID of its seat. */
        fun inactivityOnly(seat: Int): SeatClock =
            SeatClock(
                listOf(
                    SeatTimer(
                        id = seat,
                        type = TimerType.Inactivity_a5e2,
                        behavior = TimerBehavior.Timeout_a3cd,
                        durationSec = 1020,
                        warningThresholdSec = 990,
                    ),
                ),
            )
    }
}
