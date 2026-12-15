package leyline.tooling.simclient

import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.Appender
import ch.qos.logback.core.ConsoleAppender
import org.slf4j.LoggerFactory
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.PrintStream
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeoutException

internal object SimClientLogging {
    private val stdioLock = Any()

    fun configure(verbose: Boolean) {
        if (verbose) return
        withSuppressedStderr {
            val context = LoggerFactory.getILoggerFactory() as? LoggerContext ?: return@withSuppressedStderr
            context.loggerList.forEach { logger ->
                logger.iteratorForAppenders().asSequence().toList().forEach { appender ->
                    if (appender is ConsoleAppender<*>) logger.detachAppender(appender as Appender<ILoggingEvent>)
                }
            }
        }
    }

    private fun <T> withSuppressedStderr(block: () -> T): T =
        synchronized(stdioLock) {
            val original = System.err
            System.setErr(PrintStream(OutputStream.nullOutputStream()))
            try {
                block()
            } finally {
                System.setErr(original)
            }
        }

    fun <T> withRowStdio(
        file: File?,
        errors: RowConsoleErrors,
        block: () -> T,
    ): T =
        synchronized(stdioLock) {
            file?.parentFile?.mkdirs()
            val output = file?.let { FileOutputStream(it, false) }
            output.use {
                val originalOut = System.out
                val originalErr = System.err
                val stdout = errors.tap(output ?: originalOut)
                val stderr = if (output == null) errors.tap(originalErr) else stdout
                System.setOut(stdout)
                System.setErr(stderr)
                try {
                    block()
                } finally {
                    System.setOut(originalOut)
                    System.setErr(originalErr)
                    stdout.flush()
                    stderr.flush()
                }
            }
        }
}

/** Forge's asynchronous AI can print a failed evaluation and return a fallback move. */
internal class RowConsoleErrors {
    @Volatile
    var runnerThread: Thread? = null

    @Volatile
    var gameThread: () -> Thread? = { null }

    private val counts = mutableMapOf<String, Int>()
    private val samples = mutableListOf<String>()

    fun tap(output: OutputStream): PrintStream =
        object : PrintStream(output, true) {
            override fun println(value: Any?) {
                // Throwable.printStackTrace(PrintStream) prints the Throwable itself before its frames.
                // Forge reports AI evaluation failures on the thread waiting for the result.
                if (value is Throwable && owns(Thread.currentThread())) {
                    record(value)
                }
                super.println(value)
            }
        }

    private fun owns(thread: Thread): Boolean = thread === runnerThread || thread === gameThread()

    @Synchronized
    private fun record(printed: Throwable) {
        val failure =
            when (printed) {
                is ExecutionException -> printed.cause
                is Error -> printed
                else -> null
            } ?: return
        when (failure) {
            is CancellationException, is InterruptedException, is TimeoutException -> return
        }
        val type = failure.javaClass.name
        counts.merge(type, 1, Int::plus)
        if (samples.size < MAX_SAMPLES) {
            val frame = failure.stackTrace.firstOrNull()
            samples += if (frame == null) type else "$type @ $frame"
        }
    }

    @Synchronized
    fun addTo(stats: GameStats): GameStats {
        if (counts.isEmpty()) return stats
        val merged = stats.errorsByType.toMutableMap()
        counts.forEach { (type, count) -> merged.merge(type, count, Int::plus) }
        return stats.copy(errorsByType = merged.toSortedMap(), logErrorSamples = (samples + stats.logErrorSamples).take(MAX_SAMPLES))
    }

    private companion object {
        const val MAX_SAMPLES = 10
    }
}
