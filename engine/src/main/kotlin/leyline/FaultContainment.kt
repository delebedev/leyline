package leyline

import org.slf4j.LoggerFactory

/**
 * Keeps one object's fault in a projection that is rebuilt at every pass from ending the game
 * (ADR 0023). A contained fault drops that object's share for the pass and is logged at ERROR,
 * which the server writes to its log and the browser engine to the console. A desktop input that
 * Forge opens and nobody can answer is reported the same way.
 *
 * A host that wants to count contained faults sets [reporter]; it hears each one after it is
 * logged. The server leaves it unset.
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

    /** Hears every contained fault after it is logged; null (the default) reports nothing more. */
    @Volatile
    var reporter: ((ContainedFault) -> Unit)? = null

    /**
     * [block], or [fallback] after reporting a [RuntimeException] it threw while listing the
     * [listing] of the card named [card].
     */
    inline fun <T> contain(
        listing: String,
        card: () -> String,
        fallback: () -> T,
        block: () -> T,
    ): T =
        try {
            block()
        } catch (error: RuntimeException) {
            report(listing, card(), error)
            fallback()
        }

    /** Rethrows [error], or logs it with [outcome], what the game does instead, and tells the [reporter]. */
    fun report(
        listing: String,
        card: String,
        error: RuntimeException,
        outcome: String = "it is left out of this pass",
    ) {
        if (rethrows) throw error
        log.error("Contained a fault in the {} of {}; {}", listing, card, outcome, error)
        val fault = ContainedFault(card, listing, error.javaClass.name, error.message)
        try {
            reporter?.invoke(fault)
        } catch (failure: RuntimeException) {
            log.warn("Contained fault reporter failed for {}", card, failure)
        }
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

/**
 * One contained fault as a host may report it: the card's name, what was being listed or asked, and the
 * exception's class and message. It carries no player or game data.
 */
data class ContainedFault(
    val card: String,
    val listing: String,
    val exceptionClass: String,
    val message: String?,
)
