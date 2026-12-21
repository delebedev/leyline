package leyline

import org.slf4j.LoggerFactory

/**
 * Keeps one object's fault in a projection that is rebuilt at every pass from ending the game
 * (ADR 0023). A contained fault drops that object's share for the pass and is logged at ERROR,
 * which the server writes to its log and the browser engine to the console.
 *
 * Tests and harness runs set the JVM property [PROPERTY] to `throw` (the build does it for every
 * test and harness task), and server strict mode ([DevCheck.strict]) does the same: there a
 * contained fault is rethrown, so containment never hides a regression.
 *
 * Lives in the root `leyline` package so every tier can use it, like [DevCheck].
 */
object FaultContainment {
    const val PROPERTY = "leyline.faults"

    private val log = LoggerFactory.getLogger(FaultContainment::class.java)

    private val override = ThreadLocal<Boolean?>()

    /** Whether a contained fault is rethrown instead of dropped. */
    val rethrows: Boolean
        get() = override.get() ?: (DevCheck.strict || System.getProperty(PROPERTY) == "throw")

    /** [block], or [fallback] after reporting a [RuntimeException] it threw while working on [subject]. */
    inline fun <T> contain(
        subject: () -> String,
        fallback: () -> T,
        block: () -> T,
    ): T =
        try {
            block()
        } catch (error: RuntimeException) {
            report(subject(), error)
            fallback()
        }

    fun report(
        subject: String,
        error: RuntimeException,
    ) {
        if (rethrows) throw error
        log.error("Contained a fault in {}; it is left out of this pass", subject, error)
    }

    /** Runs [block] on this thread with [rethrow] in place of the configured policy. */
    internal fun <T> withPolicy(
        rethrow: Boolean,
        block: () -> T,
    ): T {
        val previous = override.get()
        override.set(rethrow)
        try {
            return block()
        } finally {
            override.set(previous)
        }
    }
}
