package leyline.tooling.simclient

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.slf4j.Logger
import org.slf4j.LoggerFactory

/**
 * Records WARN+ERROR log events during a single simclient game so the batch
 * runner can attribute leyline warnings / exceptions back to the (deck × seed)
 * that produced them.
 *
 * Logback's root logger is global. Simclient rows run serially, so attaching
 * the appender for the duration of one game is safe.
 *
 * [stopAndDrain] is safe while the game still logs: `ListAppender.list` is a
 * plain `ArrayList`, so it is copied under the lock Logback's
 * `AppenderBase.doAppend` appends with. A caller that wants every event of the
 * game drains in-flight engine-thread work first (the simclient driver's
 * `runOneGame` already concedes and drains on exit).
 *
 * Usage from `runOne`:
 *   val tap = GameLogCollector().apply { start() }
 *   ...
 *   val driver = SimClientDriver(...)
 *   val stats = driver.runOneGame()      // already drains the bridge
 *   val (warns, errors) = tap.stopAndDrain()
 */
data class CollectedLogs(
    val warnsByLogger: Map<String, Int>,
    val errorsByType: Map<String, Int>,
    val errorSamples: List<String>,
)

class GameLogCollector {
    private val ctx = LoggerFactory.getILoggerFactory() as LoggerContext
    private val rootLogger = ctx.getLogger(Logger.ROOT_LOGGER_NAME)
    private val appender =
        ListAppender<ILoggingEvent>().apply {
            context = ctx
            name = "simclient-game-tap"
            start()
        }

    fun start() {
        appender.list.clear()
        rootLogger.addAppender(appender)
    }

    /**
     * Detach the appender and return WARN/ERROR counts plus a small sample of
     * formatted ERROR messages for repro triage.
     */
    fun stopAndDrain(): CollectedLogs {
        rootLogger.detachAppender(appender)
        val events = synchronized(appender) { appender.list.toList().also { appender.list.clear() } }

        val warns =
            events
                .filter { it.level == Level.WARN }
                .groupingBy { it.loggerName }
                .eachCount()

        val errors =
            events
                .flatMap { ev ->
                    val tp = ev.throwableProxy
                    when {
                        tp != null -> generateSequence(tp) { it.cause }.map { it.className }.toList()
                        ev.level == Level.ERROR -> listOf(ev.loggerName)
                        else -> emptyList()
                    }
                }.groupingBy { it }
                .eachCount()

        val errorSamples =
            events
                .filter { it.level == Level.ERROR }
                .take(10)
                .map { ev ->
                    val chain =
                        generateSequence(ev.throwableProxy) { it.cause }
                            .joinToString(" <- ") { tp ->
                                val top =
                                    tp.stackTraceElementProxyArray
                                        ?.firstOrNull()
                                        ?.steAsString
                                        .orEmpty()
                                "${tp.className}: ${tp.message} @ $top"
                            }
                    buildString {
                        append(ev.loggerName).append(": ").append(ev.formattedMessage)
                        if (chain.isNotEmpty()) append(" | ").append(chain)
                    }
                }

        return CollectedLogs(warns, errors, errorSamples)
    }
}
