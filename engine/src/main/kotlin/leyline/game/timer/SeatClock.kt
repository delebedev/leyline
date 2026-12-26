package leyline.game.timer

import wotc.mtgo.gre.external.messaging.Messages.TimerBehavior
import wotc.mtgo.gre.external.messaging.Messages.TimerInfo
import wotc.mtgo.gre.external.messaging.Messages.TimerType

/** One timer of one seat. Two equal values are the same clock at every moment, also while it runs. */
data class SeatTimer(
    val seat: Int,
    val id: Int,
    val type: TimerType,
    val behavior: TimerBehavior,
    /** The duration without added time. */
    val baseSec: Int,
    val warningThresholdSec: Int = 0,
    val durationSec: Int = baseSec,
    /** Time used up to the last start. */
    val usedMs: Long = 0,
    val runningSinceMs: Long? = null,
) {
    fun elapsedMs(nowMs: Long): Long = (usedMs + (runningSinceMs?.let { nowMs - it } ?: 0)).coerceIn(0, durationSec * 1000L)

    /** When it runs out if nothing stops it. */
    fun endsAtMs(): Long? = runningSinceMs?.let { it + durationSec * 1000L - usedMs }

    fun start(nowMs: Long): SeatTimer = if (runningSinceMs == null) copy(runningSinceMs = nowMs) else this

    fun stop(nowMs: Long): SeatTimer = copy(usedMs = elapsedMs(nowMs), runningSinceMs = null)

    fun reset(): SeatTimer = copy(durationSec = baseSec, usedMs = 0, runningSinceMs = null)

    fun extend(seconds: Int): SeatTimer = copy(durationSec = durationSec + seconds)

    /** Adds up to [seconds], but never lifts the remaining time above the base duration. */
    fun refill(
        seconds: Int,
        nowMs: Long,
    ): SeatTimer {
        val missing = (elapsedMs(nowMs) / 1000).toInt() - (durationSec - baseSec)
        return extend(missing.coerceIn(0, seconds))
    }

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
 *
 * In the inactivity-only set the one timer runs while a request is open. In the turn-clock set the first
 * request of a stretch starts `Delay`; when that runs out, the turn clock and `Inactivity` start.
 */
data class SeatClock(
    val timers: List<SeatTimer>,
    /** What runs while the seat keeps being asked. Null until the next first request. */
    private val stretch: Stretch? = null,
) {
    data class Stretch(
        val clock: TimerType,
        /** `Delay` has not run out yet. */
        val delayed: Boolean,
    )

    val seat: Int get() = timers.first().seat

    private val hasTurnClocks get() = timers.size > 1

    /** The seat has an open request, whose time [clock] measures. A request that replaces another one goes on with the same time. */
    fun requested(
        nowMs: Long,
        clock: TimerType = TimerType.Inactivity_a5e2,
    ): SeatClock {
        if (timers.any { it.runningSinceMs != null }) return this
        if (!hasTurnClocks) return each { it.start(nowMs) }
        val current = stretch ?: Stretch(clock, delayed = clock != TimerType.Prologue)
        return copy(stretch = current).running(nowMs)
    }

    private fun running(nowMs: Long): SeatClock {
        val current = checkNotNull(stretch)
        val runs = if (current.delayed) setOf(TimerType.Delay_a5e2) else setOf(current.clock, TimerType.Inactivity_a5e2)
        return each { if (it.type in runs) it.start(nowMs) else it }
    }

    /** The moment the seat's delay ends if its request stays open. */
    fun delayEndsAtMs(): Long? = timers.firstOrNull { it.type == TimerType.Delay_a5e2 }?.endsAtMs()

    /** The clocks at [nowMs], with the turn clock started if the delay has ended by then. */
    fun at(nowMs: Long): SeatClock {
        val end = delayEndsAtMs()?.takeIf { it <= nowMs } ?: return this
        return copy(stretch = stretch?.copy(delayed = false)).change(TimerType.Delay_a5e2) { it.reset() }.running(end)
    }

    /** The player answered: `Inactivity` starts from zero at the next request, and a turn clock goes on. */
    fun answered(nowMs: Long): SeatClock = withdrawn(nowMs).change(TimerType.Inactivity_a5e2, SeatTimer::reset)

    /** The request is gone and the player did not answer it. */
    fun withdrawn(nowMs: Long): SeatClock = at(nowMs).each { it.stop(nowMs) }

    /** Another seat has priority, so the next request to this one gets a new delay. */
    fun priorityLeft(): SeatClock {
        if (stretch == null || timers.any { it.runningSinceMs != null }) return this
        return copy(stretch = null).change(TimerType.Delay_a5e2) { it.reset() }
    }

    fun turnBegan(): SeatClock = copy(stretch = null).each { if (it.type == TimerType.Inactivity_a5e2) it else it.reset() }

    /** The game is over. */
    fun ended(nowMs: Long): SeatClock = withdrawn(nowMs).turnBegan()

    fun extended(
        type: TimerType,
        seconds: Int,
    ): SeatClock = change(type) { it.extend(seconds) }

    fun refilled(
        type: TimerType,
        seconds: Int,
        nowMs: Long,
    ): SeatClock = change(type) { it.refill(seconds, nowMs) }

    /** The moment the seat loses if its request stays open. */
    fun losesAtMs(): Long? = if (hasTurnClocks) null else timers.single().endsAtMs()

    private fun each(change: (SeatTimer) -> SeatTimer) = copy(timers = timers.map(change))

    private fun change(
        type: TimerType,
        change: (SeatTimer) -> SeatTimer,
    ) = each { if (it.type == type) change(it) else it }

    companion object {
        const val MAX_TIMEOUTS = 4
        const val MAX_PIPS = 3
        const val TIMEOUT_SEC = 30

        private const val LOW_SEC = 30

        /** The inactivity-only set. The timer has the ID of its seat. */
        fun inactivityOnly(seat: Int): SeatClock =
            SeatClock(
                listOf(
                    SeatTimer(seat, seat, TimerType.Inactivity_a5e2, TimerBehavior.Timeout_a3cd, baseSec = 1020, warningThresholdSec = 990),
                ),
            )

        /** The turn-clock set. Seat 1 has the timers 1 to 6, seat 2 the timers 7 to 12, and so on. */
        fun turnClocks(seat: Int): SeatClock {
            val first = (seat - 1) * 6 + 1

            fun timer(
                index: Int,
                type: TimerType,
                seconds: Int,
                behavior: TimerBehavior = TimerBehavior.TakeControl,
                low: Int = LOW_SEC,
            ) = SeatTimer(seat, first + index, type, behavior, seconds, low)
            return SeatClock(
                listOf(
                    timer(0, TimerType.Prologue, 120),
                    timer(1, TimerType.Epilogue, 145),
                    timer(2, TimerType.ActivePlayer, 61),
                    timer(3, TimerType.NonActivePlayer, 45),
                    timer(4, TimerType.Delay_a5e2, 2, TimerBehavior.StartDelayedTimer, low = 0),
                    timer(5, TimerType.Inactivity_a5e2, 150, TimerBehavior.Timeout_a3cd),
                ),
            )
        }
    }
}
