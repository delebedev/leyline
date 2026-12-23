package leyline.tooling.simclient

import leyline.config.EngineSettings
import leyline.game.data.CardRepository
import leyline.tooling.artifact.SyntheticArtifactIdentity
import leyline.tooling.artifact.openSyntheticArtifactRun
import java.io.File
import java.nio.file.Path
import java.time.LocalDateTime
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Runs one people row under the wall-clock watchdog and writes a message log for each person's seat. */
internal class PeopleGameRunner(
    private val config: SimClientConfig,
    private val cardRepository: CardRepository,
    private val engineSettings: EngineSettings,
) {
    fun run(row: PeopleSimClientRow): GameStats {
        val console = if (config.verbose) null else File(config.outDir, "${row.tag}.console.log")
        val consoleErrors = RowConsoleErrors()
        val stats = SimClientLogging.withRowStdio(console, consoleErrors) { consoleErrors.addTo(play(row, consoleErrors)) }
        File(config.outDir, "${row.tag}.stats.json").writeText(statsToJson(row, stats, SimClientPolicyMode.ForgeAi))
        return stats
    }

    private fun play(
        row: PeopleSimClientRow,
        consoleErrors: RowConsoleErrors,
    ): GameStats {
        val collector = GameLogCollector().apply { start() }
        val aiTimeouts = AiTimeoutCounter().apply { start() }
        val started = System.nanoTime()
        val played =
            try {
                PeopleTableRuntime(
                    "simclient-${row.tag}",
                    row.decks.map { it.second },
                    row.spec.people,
                    row.seed,
                    engineSettings,
                    cardRepository,
                ).use { table -> playAt(table, row, consoleErrors) }
            } catch (failure: IllegalArgumentException) {
                if (!config.continueOnException) throw failure
                val none = PeopleResult(row.spec, "", emptyMap(), emptyList(), emptyMap(), stall = null)
                GameStats(0, false, iterations = 0, totalMessages = 0, promptHistogram = emptyMap(), hitIterCap = false, people = none)
                    .failedBy(failure)
            } finally {
                aiTimeouts.stop()
            }
        val collected = collector.stopAndDrain()
        // Forge AI in a seat of its own thinks against the clock, so running out of time is no finding there.
        val everyoneIsAPerson = row.spec.people.size == row.decks.size
        return played.copy(
            durationMs = (System.nanoTime() - started) / 1_000_000,
            warnsByLogger = collected.warnsByLogger,
            errorsByType = collected.errorsByType,
            logErrorSamples = collected.errorSamples,
            aiTimeoutsByDecision = if (everyoneIsAPerson) aiTimeouts.counts() else emptyMap(),
        )
    }

    private fun playAt(
        table: PeopleTable,
        row: PeopleSimClientRow,
        consoleErrors: RowConsoleErrors,
    ): GameStats {
        val logs = row.spec.people.associateWith { seat -> openLog(row, seat) }
        val views = row.spec.people.associateWith { PersonView(it, cardRepository) }
        val game = PeopleGame(row.spec, row.decks.map { it.first }, table, views, logs, config.maxTurns, row.seedIsListed)
        val executor =
            Executors.newSingleThreadExecutor {
                Thread(it, "simclient-${row.tag}").apply {
                    isDaemon = true
                    consoleErrors.runnerThread = this
                }
            }
        consoleErrors.gameThread = table::engineThread
        return try {
            executor.submit(game::play).get(config.gameTimeoutSeconds, TimeUnit.SECONDS)
        } catch (_: TimeoutException) {
            val position = game.position()
            game.stats("wall-timeout").let { it.copy(stalledPrompt = position, people = it.people?.copy(stall = position)) }
        } catch (failure: ExecutionException) {
            if (!config.continueOnException) throw failure
            game.stats("exception").failedBy(failure)
        } finally {
            executor.shutdownNow()
            val ingestTo = Path.of(System.getProperty("user.home"), ".scry", "games").takeIf { config.ingestScry }
            logs.values.forEach { it.finish(ingestTo) }
        }
    }

    private fun openLog(
        row: PeopleSimClientRow,
        seat: Int,
    ) = openSyntheticArtifactRun(
        logFile = File(config.outDir, "${row.tag}.seat$seat.log"),
        identity = SyntheticArtifactIdentity("simclient-${row.tag}-seat$seat", row.runLabel, row.seed, LocalDateTime.now(), row.runKind),
    ).also { it.emitGameStart(seat) }

    private fun GameStats.failedBy(failure: Throwable): GameStats {
        val cause = generateSequence(failure) { it.cause }.last()
        return copy(
            completionReason = "exception",
            exceptionMessage = "${cause.javaClass.name}: ${cause.message}",
            exceptionStackTop = cause.stackTrace.firstOrNull()?.let { "${it.className}.${it.methodName}:${it.lineNumber}" },
        )
    }
}
