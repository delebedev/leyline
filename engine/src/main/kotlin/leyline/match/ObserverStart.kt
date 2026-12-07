package leyline.match

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Holds an AI-vs-AI game on its game thread before Forge starts it (before any
 * shuffle or draw) until an observer connection has sent its initial bundle.
 * The bundle then shows the same state on every run, and the random values it
 * draws from Forge's shared generator come before the game's own, so a seeded
 * game plays the same however fast the machine is, and as it did when the
 * observer usually won that race. A connection that
 * arrives before the game reaches the hold waits for it; one that arrives later
 * joins the running game. Each wait is bounded so a failed start or connect
 * never hangs.
 */
internal class ObserverStart {
    private val held = CountDownLatch(1)
    private val released = CountDownLatch(1)

    /** Game thread: wait for an observer's initial bundle. */
    fun holdGame() {
        held.countDown()
        released.await(WAIT_SECONDS, TimeUnit.SECONDS)
    }

    /** Connect thread: run [send] once the game is held (or the wait ran out), then let it go on. */
    fun whileGameHeld(send: () -> Unit) {
        held.await(WAIT_SECONDS, TimeUnit.SECONDS)
        try {
            send()
        } finally {
            released.countDown()
        }
    }

    private companion object {
        const val WAIT_SECONDS = 30L
    }
}
