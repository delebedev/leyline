package leyline.bridge.handoff

import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Whether one player has left a game the others play on.
 *
 * Forge removes the player at its next state-based check, on the engine thread. Until then the
 * engine may be waiting for that player or ask them more: leaving ends the open wait as its
 * timeout would, and later questions take their unprompted default.
 */
class SeatDeparture {
    private var wake: CompletableFuture<Unit>? = null

    @Volatile
    var left: Boolean = false
        private set

    /** Orders players who left before Forge removed any of them. Null while the player is at the table. */
    @Volatile
    var leftAtNanos: Long? = null
        private set

    /** The player left because their time ran out. Only the first reason to leave counts. */
    @Volatile
    var outOfTime: Boolean = false
        private set

    fun leaveOutOfTime() {
        synchronized(this) { if (!left) outOfTime = true }
        leave()
    }

    fun leave() {
        val waiting =
            synchronized(this) {
                if (!left) leftAtNanos = System.nanoTime()
                left = true
                wake
            }
        waiting?.complete(Unit)
    }

    /**
     * Waits for [answer] on the engine thread. Throws [TimeoutException] after [timeoutMs], where
     * null has no deadline, or as soon as the player has left. [answer] itself stays open, so its
     * owner still decides between a late answer and the timeout.
     */
    fun <T> await(
        answer: CompletableFuture<T>,
        timeoutMs: Long?,
    ): T {
        val woken = CompletableFuture<Unit>()
        synchronized(this) {
            wake = woken
            if (left) woken.complete(Unit)
        }
        answer.whenComplete { _, _ -> woken.complete(Unit) }
        if (timeoutMs == null) woken.get() else woken.get(timeoutMs, TimeUnit.MILLISECONDS)
        if (!answer.isDone) throw TimeoutException("The player left the game")
        return answer.get()
    }
}
