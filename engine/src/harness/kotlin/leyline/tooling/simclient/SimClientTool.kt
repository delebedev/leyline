package leyline.tooling.simclient

import kotlinx.serialization.json.Json
import leyline.bridge.OfferDiffDiagnostics
import leyline.bridge.bootstrap.GameBootstrap
import leyline.bridge.handoff.droppedOptionGapCount
import leyline.bridge.handoff.optionGaps
import leyline.bridge.types.SeatId
import leyline.config.EngineSettings
import leyline.copilot.ForgeAiPolicy
import leyline.game.bundle.InvariantSelection
import leyline.game.data.CardRepository
import leyline.game.data.ClientCardDatabase
import leyline.game.data.ForgeCardRepository
import leyline.tooling.artifact.SyntheticArtifactIdentity
import leyline.tooling.artifact.SyntheticArtifactQuarantine
import leyline.tooling.artifact.SyntheticArtifactQuarantineSide
import leyline.tooling.artifact.SyntheticArtifactRun
import leyline.tooling.artifact.SyntheticArtifactSink
import leyline.tooling.artifact.ingestSyntheticArtifacts
import leyline.tooling.artifact.openSyntheticArtifactRun
import leyline.tooling.headless.HeadlessResponseMode
import leyline.tooling.headless.MatchFlowHarness
import leyline.tooling.knowngaps.KnownGapList
import leyline.tooling.knowngaps.KnownGapReport
import java.io.File
import java.nio.file.Path
import java.time.LocalDateTime
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    val exitCode = SimClientMain.run(args)
    if (exitCode != 0) exitProcess(exitCode)
}

object SimClientMain {
    fun run(args: Array<String>): Int = run(args.toList(), System.getenv()) { config -> SimClientRunner(config) }

    internal fun run(
        args: List<String>,
        env: Map<String, String>,
        runnerFactory: (SimClientConfig) -> SimClientRunner,
    ): Int {
        val config = SimClientConfig.parse(args, env) ?: return 0
        SimClientLogging.configure(config.verbose)
        val result = runnerFactory(config).run()
        // A known-gaps list judges every strict finding on its own.
        val failed = result.knownGaps?.failed ?: (config.strict && result.hasStrictFailures)
        return if (failed) 1 else 0
    }
}

class SimClientRunner internal constructor(
    private val config: SimClientConfig,
    /** Test-only seam; production runs resolve the selected catalog. */
    private val cardRepositoryOverride: CardRepository? = null,
    private val rowRunnerOverride: ((SimClientRow) -> GameStats)? = null,
    /** Test-only seam: wraps the log a driver writes to, so a test can hold or fail a game midway. */
    private val gameLogOverride: ((SyntheticArtifactSink) -> SyntheticArtifactSink)? = null,
    /** Test-only seam: replaces the driver inside the row's timeout and failure handling. */
    private val gameOverride: ((MatchFlowHarness, MutableList<SnapshotDifference>) -> GameStats)? = null,
) {
    /** Read before any row runs, so an unreadable list fails before the matrix rather than after it. */
    private val knownGapList: KnownGapList? = config.knownGapsFiles.map(KnownGapList::read).reduceOrNull(KnownGapList::plus)

    /** One shared card repository for every row in this run. */
    private val cardRepo: CardRepository by lazy {
        cardRepositoryOverride
            ?: openSimClientCardRepository(config.cardCatalog, System.getenv("LEYLINE_CARD_DB"))
    }

    fun run(): SimClientRunResult {
        config.outDir.mkdirs()
        knownGapList?.malformed?.forEach { println("malformed known-gaps file: $it") }
        val rows = expandSimClientRows(config)
        // Resolve the selected catalog before any game starts.
        if (rows.isNotEmpty()) cardRepo
        val runLine =
            "=== simclient: ${rows.size} row(s) policy=${config.policy.name} catalog=${config.cardCatalog.name} " +
                "out=${config.outDir} strict=${config.strict} resume=${config.resume} ==="
        println(runLine)
        val results = mutableListOf<SimClientRowResult>()
        var skipped = 0
        for (row in rows) {
            val statsFile = File(config.outDir, "${row.tag}.stats.json")
            if (config.resume && statsFile.exists()) {
                skipped += 1
                println("[${row.runLabel} s=${row.seed}] skipped existing ${statsFile.name}")
                continue
            }
            val rowWithResolvedOverlay = resolveRowOverlay(row)
            if (rowWithResolvedOverlay == null) {
                skipped += 1
                println("[${row.runLabel} s=${row.seed}] skipped by quarantine")
                continue
            }
            val stats = rowRunnerOverride?.invoke(rowWithResolvedOverlay) ?: runRow(rowWithResolvedOverlay)
            results += SimClientRowResult(rowWithResolvedOverlay, stats)
            printRowSummary(rowWithResolvedOverlay, stats)
            if (!config.continueOnException && (stats.completionReason == "wall-timeout" || stats.completionReason == "exception")) {
                error("simclient row failed: ${row.tag} reason=${stats.completionReason}")
            }
        }
        val result = SimClientRunResult(results, skipped, knownGapReport(results))
        printAggregate(result)
        writeSummary(result)
        if (config.ingestScry) ingestScry()
        return result
    }

    /**
     * Strict findings of the run against [SimClientConfig.knownGapsFiles]. A partial run
     * (a shard or a resumed run) cannot tell a fixed gap from one it did not reach, so it
     * reports no stale entries.
     */
    private fun knownGapReport(results: List<SimClientRowResult>): KnownGapReport? {
        val partial = config.shardCount != null || config.resume
        val observed = results.flatMap { strictFindings(it.stats, it.row.runLabel) }
        val draft = File(config.outDir, "gaps.txt")
        // A partial run keeps the gaps earlier runs into the same directory wrote.
        val earlier =
            if (partial &&
                draft.isFile
            ) {
                draft.readLines().map { it.removeSuffix(" #?") }.filter { it.isNotBlank() }
            } else {
                emptyList()
            }
        draft.writeText(KnownGapList.draft(observed + earlier))
        val report = knownGapList?.reconcile(observed) ?: return null
        // Evicted gaps were never judged, so the list cannot accept them.
        val overflow = listOf(PromptRouteAuditor.DROPPED_GAPS).filter { it in observed && it !in report.unlisted }
        val judged = report.copy(unlisted = report.unlisted + overflow)
        return if (partial) judged.copy(stale = emptyList()) else judged
    }

    private fun runRow(row: SimClientRow): GameStats {
        if (row is PeopleSimClientRow) return PeopleGameRunner(config, cardRepo, engineSettings()).run(row)
        val consoleFile = if (config.verbose) null else File(config.outDir, "${row.tag}.console.log")
        val consoleErrors = RowConsoleErrors()
        val table = AtomicReference<TableRecorder?>()
        val driver = AtomicReference<SimClientDriver?>()
        val stats =
            SimClientLogging.withRowStdio(consoleFile, consoleErrors) {
                val result =
                    runWithTimeout(
                        run =
                            TimedRunContext(
                                tag = row.tag,
                                logFile = File(config.outDir, "${row.tag}.log"),
                                runLabel = row.runLabel,
                                opponentRunLabel = row.opponentRunLabel,
                                seed = row.seed,
                                runKind = row.runKind,
                                deckOverlay = (row as? DeckSimClientRow)?.overlay,
                                opponentDeckOverlay = (row as? DeckSimClientRow)?.opponentOverlay,
                                moreDeckOverlays = (row as? DeckSimClientRow)?.moreOverlays.orEmpty(),
                                table = table,
                                driver = driver,
                            ),
                        consoleErrors = consoleErrors,
                        createHarness = { createHarness(row, table) },
                        runGame = { harness, playerLog, aiTimeouts, differences ->
                            gameOverride?.invoke(harness, differences)
                                ?: createDriver(
                                    row,
                                    harness,
                                    gameLogOverride?.invoke(playerLog) ?: playerLog,
                                    aiTimeouts,
                                    differences,
                                    table,
                                ).also(driver::set).runOneGame()
                        },
                    )
                consoleErrors.addTo(result)
            }
        File(config.outDir, "${row.tag}.stats.json").writeText(statsToJson(row, stats, config.policy))
        return stats
    }

    private fun engineSettings(): EngineSettings =
        MatchFlowHarness.headlessEngineSettings().let {
            it.copy(
                dev = it.dev.copy(offerDiff = config.offerDiff),
                publishForgeCounters = config.policy == SimClientPolicyMode.SnapshotShadow || config.policy == SimClientPolicyMode.Snapshot,
            )
        }

    private fun createHarness(
        row: SimClientRow,
        table: AtomicReference<TableRecorder?>,
    ): MatchFlowHarness =
        when (row) {
            is PeopleSimClientRow -> error("a people game runs in PeopleGameRunner")
            is DeckSimClientRow ->
                MatchFlowHarness(
                    seed = row.seed,
                    deckList = row.deckList,
                    opponentDeckList = row.opponentDeckList,
                    variant = config.variant,
                    moreAiDecks = row.moreDecks.map { it.second },
                    onGameBound = { game, bridge ->
                        if (row.moreDecks.isNotEmpty()) {
                            val decks = listOf(row.name, row.opponentName.orEmpty()) + row.moreDecks.map { it.first }
                            table.set(TableRecorder(game, bridge, decks))
                        }
                    },
                    validation = InvariantSelection.protocolFacts(),
                    validationStrict = false,
                    cardRepositoryOverride = cardRepo,
                    responseMode = HeadlessResponseMode.PolicyVisible,
                    engineSettings = engineSettings(),
                )
            is PuzzleSimClientRow ->
                MatchFlowHarness(
                    seed = row.seed,
                    deckList = null,
                    validation = InvariantSelection.protocolFacts(),
                    validationStrict = false,
                    cardRepositoryOverride = cardRepo,
                    responseMode = HeadlessResponseMode.PolicyVisible,
                    engineSettings = engineSettings(),
                )
        }

    private fun createDriver(
        row: SimClientRow,
        harness: MatchFlowHarness,
        playerLog: SyntheticArtifactSink,
        aiTimeouts: AiTimeoutCounter,
        differences: MutableList<SnapshotDifference>,
        table: AtomicReference<TableRecorder?>,
    ): SimClientDriver {
        val forgeAi =
            if (config.policy == SimClientPolicyMode.ForgeAi || config.policy == SimClientPolicyMode.ShadowAi) {
                ForgeAiPolicy({ harness.bridge }, leyline.bridge.types.SeatId(1))
            } else {
                null
            }
        return when (row) {
            is PeopleSimClientRow -> error("a people game runs in PeopleGameRunner")
            is DeckSimClientRow ->
                SimClientDriver(
                    harness,
                    playerLog,
                    maxTurns = config.maxTurns,
                    maxIterations = 3_000,
                    forgeAi = forgeAi,
                    shadowAdvisor = config.policy == SimClientPolicyMode.ShadowAi,
                    snapshotShadow = config.policy == SimClientPolicyMode.SnapshotShadow,
                    snapshotConsult = config.policy == SimClientPolicyMode.Snapshot,
                    aiTimeouts = aiTimeouts,
                    snapshotDifferences = differences,
                    table = table::get,
                )
            is PuzzleSimClientRow ->
                SimClientDriver(
                    harness,
                    playerLog,
                    maxTurns = config.maxTurns,
                    maxIterations = 3_000,
                    connect = { harness.connectAndKeepPuzzleText(row.puzzleText) },
                    forgeAi = forgeAi,
                    shadowAdvisor = config.policy == SimClientPolicyMode.ShadowAi,
                    snapshotShadow = config.policy == SimClientPolicyMode.SnapshotShadow,
                    snapshotConsult = config.policy == SimClientPolicyMode.Snapshot,
                    aiTimeouts = aiTimeouts,
                    snapshotDifferences = differences,
                )
        }
    }

    private fun runWithTimeout(
        run: TimedRunContext,
        consoleErrors: RowConsoleErrors,
        createHarness: () -> MatchFlowHarness,
        runGame: (MatchFlowHarness, SyntheticArtifactSink, AiTimeoutCounter, MutableList<SnapshotDifference>) -> GameStats,
    ): GameStats {
        val matchId = "simclient-${run.tag}"
        val identity =
            SyntheticArtifactIdentity(
                matchId = matchId,
                runLabel = run.runLabel,
                opponentRunLabel = run.opponentRunLabel,
                seed = run.seed,
                generatedAt = LocalDateTime.now(),
                runKind = run.runKind,
                quarantine =
                    SyntheticArtifactQuarantine(
                        deck = run.deckOverlay?.toSyntheticArtifactSide(),
                        opponentDeck = run.opponentDeckOverlay?.toSyntheticArtifactSide(),
                        moreDecks = run.moreDeckOverlays.map { it?.toSyntheticArtifactSide() }.takeIf { it.any { side -> side != null } },
                    ).takeUnless { it.deck == null && it.opponentDeck == null && it.moreDecks == null },
            )
        // owned here so failed and timed-out rows keep what their game recorded
        val aiTimeouts = AiTimeoutCounter().apply { start() }
        val differences = CopyOnWriteArrayList<SnapshotDifference>()
        val harnessRef = AtomicReference<MatchFlowHarness?>()
        val timeoutMs = config.gameTimeoutSeconds * 1_000
        val interruptionLock = Any()
        var interruptionStats: GameStats? = null

        // An exception and the watchdog can coincide. Only the first snapshot drains the driver's logs.
        fun interruptedStats(snapshot: () -> GameStats): GameStats =
            synchronized(interruptionLock) {
                interruptionStats ?: snapshot()
                    .copy(aiTimeoutsByDecision = aiTimeouts.counts(), snapshotDifferences = differences.toList())
                    .withDriverState(run.driver.get())
                    .also { interruptionStats = it }
            }

        val executor =
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "simclient-${run.tag}").apply {
                    isDaemon = true
                    consoleErrors.runnerThread = this
                }
            }
        val t0 = System.nanoTime()
        val future =
            executor.submit<GameStats> {
                var artifactRun: SyntheticArtifactRun? = null
                try {
                    val harness = createHarness()
                    harnessRef.set(harness)
                    consoleErrors.gameThread = harness::engineThread
                    var fakeNow = LocalDateTime.of(2026, 5, 1, 12, 0, 0)
                    artifactRun =
                        openSyntheticArtifactRun(
                            logFile = run.logFile,
                            identity = identity,
                            clock = {
                                fakeNow = fakeNow.plusSeconds(1)
                                fakeNow
                            },
                        )
                    runGame(harness, artifactRun, aiTimeouts, differences)
                } catch (failure: Throwable) {
                    if (!config.continueOnException) throw failure
                    // Closing the harness can mark a still-running Forge game over.
                    interruptedStats {
                        exceptionStats(harnessRef.get(), run.table.get(), (System.nanoTime() - t0) / 1_000_000, failure)
                    }
                } finally {
                    runCatching {
                        artifactRun?.finish(
                            ingestTo =
                                if (config.ingestScry) {
                                    Path.of(System.getProperty("user.home"), ".scry", "games")
                                } else {
                                    null
                                },
                        )
                    }
                    runCatching { harnessRef.get()?.shutdown() }
                }
            }
        val stats =
            try {
                future.get(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                val statsAtTimeout =
                    interruptedStats { timeoutStats(harnessRef.get(), run.table.get(), timeoutMs) }
                future.cancel(true)
                runCatching { harnessRef.get()?.shutdown() }
                statsAtTimeout
            } finally {
                aiTimeouts.stop()
                executor.shutdownNow()
            }
        return stats
    }

    private fun resolveRowOverlay(row: SimClientRow): SimClientRow? {
        if (row !is DeckSimClientRow) return row
        val quarantine = quarantineSpec(config)
        if (quarantine.isEmpty) return row
        val overlay = overlayDeck(row.deckList, quarantine, config.excludePolicy, cardRepo)
        val opponentOverlay = row.opponentDeckList?.let { overlayDeck(it, quarantine, config.excludePolicy, cardRepo) }
        val moreOverlays = row.moreDecks.map { overlayDeck(it.second, quarantine, config.excludePolicy, cardRepo) }
        if (overlay.skipped || opponentOverlay?.skipped == true || moreOverlays.any { it.skipped }) return null
        return row.copy(
            deckList = overlay.deckList,
            opponentDeckList = opponentOverlay?.deckList ?: row.opponentDeckList,
            overlay = overlay.report ?: row.overlay,
            opponentOverlay = opponentOverlay?.report ?: row.opponentOverlay,
            moreDecks = row.moreDecks.zip(moreOverlays) { deck, result -> deck.first to result.deckList },
            moreOverlays = moreOverlays.map { it.report },
        )
    }

    private fun timeoutStats(
        harness: MatchFlowHarness?,
        table: TableRecorder?,
        timeoutMs: Long,
    ): GameStats {
        val messages = runCatching { harness?.allMessages?.toList().orEmpty() }.getOrDefault(emptyList())
        val histogram = messages.filter { isSimPrompt(it) }.groupingBy { it.type }.eachCount()
        val affordability = runCatching { harness?.bridge?.affordabilityDiagnostics?.snapshot() }.getOrNull()
        return GameStats(
            turn = runCatching { harness?.turn() ?: 0 }.getOrDefault(0),
            gameOver = runCatching { harness?.isGameOver() ?: false }.getOrDefault(false),
            iterations = 0,
            totalMessages = messages.size,
            promptHistogram = histogram,
            hitIterCap = false,
            durationMs = timeoutMs,
            errorsByType = mapOf(TimeoutException::class.qualifiedName.orEmpty() to 1),
            completionReason = "wall-timeout",
            table = runCatching { table?.result("wall-timeout") }.getOrNull(),
            offeredWhileUnsureByCard = affordability?.offeredWhileUnsureByCard.orEmpty(),
            offeredThenPaymentFailedByCard = affordability?.offeredThenPaymentFailedByCard.orEmpty(),
            offerDiff = offerDiffSnapshot(harness),
        ).withIdentityLedger(harness)
    }

    private fun exceptionStats(
        harness: MatchFlowHarness?,
        table: TableRecorder?,
        elapsedMs: Long,
        throwable: Throwable,
    ): GameStats {
        val cause = throwable.rootCause()
        val messages = runCatching { harness?.allMessages?.toList().orEmpty() }.getOrDefault(emptyList())
        val histogram = messages.filter { isSimPrompt(it) }.groupingBy { it.type }.eachCount()
        val affordability = runCatching { harness?.bridge?.affordabilityDiagnostics?.snapshot() }.getOrNull()
        val stackTop = cause.stackTrace.firstOrNull()?.let { "${it.className}.${it.methodName}:${it.lineNumber}" }
        return GameStats(
            turn = runCatching { harness?.turn() ?: 0 }.getOrDefault(0),
            gameOver = runCatching { harness?.isGameOver() ?: false }.getOrDefault(false),
            iterations = 0,
            totalMessages = messages.size,
            promptHistogram = histogram,
            hitIterCap = false,
            durationMs = elapsedMs,
            errorsByType = mapOf(cause::class.qualifiedName.orEmpty() to 1),
            exceptionMessage = "${cause::class.qualifiedName}: ${cause.message}",
            exceptionStackTop = stackTop,
            completionReason = "exception",
            table = runCatching { table?.result("exception") }.getOrNull(),
            offeredWhileUnsureByCard = affordability?.offeredWhileUnsureByCard.orEmpty(),
            offeredThenPaymentFailedByCard = affordability?.offeredThenPaymentFailedByCard.orEmpty(),
            offerDiff = offerDiffSnapshot(harness),
        ).withIdentityLedger(harness)
    }

    /** What the driver recorded before the game failed; [driver] is null when it failed earlier than that. */
    private fun GameStats.withDriverState(driver: SimClientDriver?): GameStats = driver?.addRecordedState(this) ?: this

    /** A failed row still reports the identity outcomes and prompt option gaps its game reached, so strict runs see them. */
    private fun GameStats.withIdentityLedger(harness: MatchFlowHarness?): GameStats {
        val promptBridge = runCatching { harness?.bridge?.promptBridge(SeatId(1)) }.getOrNull()
        val withGaps =
            promptBridge?.let {
                copy(
                    promptOptionGaps =
                        PromptRouteAuditor.promptOptionGaps(it.optionGaps) +
                            listOfNotNull(PromptRouteAuditor.droppedGapsEntry(it.droppedOptionGapCount)),
                )
            } ?: this
        val ledger = runCatching { harness?.bridge?.abilityIdentities?.ledger }.getOrNull() ?: return withGaps
        return withGaps.copy(
            abilityLookupsBySource = ledger.resolvedBySource(),
            abilityLookupMisses = ledger.missedByReason(),
            abilityLookupAbsences = ledger.absentByReason(),
            abilityRowMismatches = ledger.rowMismatches(),
            ambiguousActionCatalogs = ledger.ambiguousCatalogs(),
        )
    }

    private fun printRowSummary(
        row: SimClientRow,
        stats: GameStats,
    ) {
        val warnTotal = stats.warnsByLogger.values.sum()
        val errTotal = stats.errorsByType.values.sum()
        val validationTotal = stats.validationViolationsByCheck.values.sum()
        val aiSummary = if (stats.aiConsulted > 0) "ai=${stats.aiChose}/${stats.aiConsulted} aiMs=${stats.aiTotalMs} " else ""
        val aiTimeoutTotal = stats.aiTimeoutsByDecision.values.sum()
        val aiTimeoutSummary = if (aiTimeoutTotal > 0) "aiTimeouts=$aiTimeoutTotal " else ""
        println(
            "[${row.runLabel} s=${row.seed}] ${stats.durationMs}ms turn=${stats.turn} " +
                "gameOver=${stats.gameOver} reason=${stats.completionReason} failure=${failureClass(stats)} " +
                "iter=${stats.iterations} msgs=${stats.totalMessages} hitCap=${stats.hitIterCap} " +
                "prompts=${stats.promptHistogram.size} ${aiSummary}$aiTimeoutSummary" +
                "warns=$warnTotal errs=$errTotal validation=$validationTotal",
        )
        stats.people?.let { people ->
            val options = (row as PeopleSimClientRow).replayOptions
            println("  replay: just simclient --card-catalog ${config.cardCatalog.name.lowercase()} $options")
            println("  digest=${people.digest} answers=${people.answersBySeat} events=${people.eventsDone}")
            people.stall?.let { println("  stall: $it") }
            stats.exceptionMessage?.let { println("  exception: $it at ${stats.exceptionStackTop}") }
            stats.validationViolations.forEach { println("  finding: $it") }
        }
        stats.table?.let { table ->
            val seats =
                table.seats.joinToString {
                    "${it.seat} ${it.deck} ${it.outOnTurn?.let { turn ->
                        listOfNotNull("out turn $turn", it.lossReason).joinToString(" ")
                    } ?: "life ${it.life}"}"
                }
            println("  table: ${table.ending}${table.winnerSeat?.let { " seat $it" }.orEmpty()} turn=${table.turn} [$seats]")
        }
    }

    private fun printAggregate(result: SimClientRunResult) {
        val rows = result.rows
        println("\n=== simclient summary ===")
        println("rows run: ${rows.size}")
        println("rows skipped: ${result.skipped}")
        println("gameOver: ${rows.count { it.stats.gameOver }}")
        println("strictFailures: ${result.strictFailures.size}")
        rows
            .groupingBy { failureClass(it.stats) }
            .eachCount()
            .entries
            .sortedByDescending { it.value }
            .forEach { (klass, count) ->
                println("  $klass = $count")
            }
        val affordability = AffordabilityTotals.of(rows.map { it.stats })
        println("offeredWhileUnsure: ${affordability.offeredWhileUnsure.values.sum()}")
        println("offeredThenPaymentFailed: ${affordability.offeredThenPaymentFailed.values.sum()}")
        affordability.offeredThenPaymentFailed.forEach { (card, count) -> println("  $card = $count") }
        val unnamed = unnamedDefaultTotals(rows)
        println(
            "unnamedDefaultAnswers: ${unnamed.sumOf { it.count }} in ${rows.count { it.stats.unnamedDefaultAnswers.isNotEmpty() }} row(s)",
        )
        unnamed.forEach { answer ->
            println("  ${answer.count} ${answer.askedBy} ${answer.promptType}/${answer.semantic} \"${answer.sampleMessage}\"")
        }
        automaticAnswerTotals(rows).forEach { (rule, count) -> println("automatic $rule = $count") }
        val gaps = promptOptionGapTotals(rows)
        println("promptOptionGaps: ${gaps.sumOf { it.count }} in ${rows.count { it.stats.promptOptionGaps.isNotEmpty() }} row(s)")
        gaps.forEach { gap -> println("  ${gap.count} ${gap.key} \"${gap.sampleMessage}\" ${gap.sampleOptions}") }
        result.knownGaps?.let { report ->
            println("knownGaps: unlisted=${report.unlisted.size} stale=${report.stale.size} malformed=${report.malformed.size}")
            report.malformed.forEach { println("  malformed known-gaps file: $it") }
            report.unlisted.forEach { println("  new gap, add it with its issue or fix it: $it #<issue>") }
            report.stale.forEach { println("  fixed gap, delete its line: $it") }
        }
        val lookups = AbilityLookupTotals.of(rows.map { it.stats })
        println("abilityLookups: ${lookups.bySource.values.sum()} resolved, ${lookups.misses.values.sum()} missed")
        lookups.bySource.forEach { (key, count) -> println("  resolved $key = $count") }
        lookups.misses.forEach { (key, count) -> println("  missed $key = $count") }
        lookups.absences.forEach { (key, count) -> println("  absent $key = $count") }
        println(
            "abilityRowMismatches: ${lookups.rowMismatches.values.sum()} in ${rows.count {
                it.stats.abilityRowMismatches.isNotEmpty()
            }} row(s)",
        )
        lookups.rowMismatches.forEach { (key, count) -> println("  $key = $count") }
        println(
            "ambiguousActionCatalogs: ${lookups.ambiguousCatalogs.values.sum()} in ${rows.count {
                it.stats.ambiguousActionCatalogs
                    .isNotEmpty()
            }} row(s)",
        )
        lookups.ambiguousCatalogs.forEach { (key, count) -> println("  $key = $count") }
        val differences = snapshotDifferenceTotals(rows)
        if (config.policy == SimClientPolicyMode.SnapshotShadow) {
            println(
                "snapshotDifferences: ${differences.sumOf {
                    it.count
                }} in ${rows.count { it.stats.snapshotDifferences.isNotEmpty() }} row(s)",
            )
        }
        differences.forEach { (count, rowCount, sample) ->
            println("  $count in $rowCount row(s) ${sample.prompt}: ${sample.cause}")
            println("    e.g. live ${sample.live} snapshot ${sample.snapshot}")
        }
        if (config.offerDiff) OfferDiffReport.printSummary(OfferDiffReport.totals(rows.map { it.stats }))
    }

    private fun offerDiffSnapshot(harness: MatchFlowHarness?): OfferDiffDiagnostics.Snapshot? =
        runCatching {
            harness
                ?.bridge
                ?.takeIf { it.engineSettings.dev.offerDiff }
                ?.offerDiffDiagnostics
                ?.snapshot()
        }.getOrNull()

    private fun automaticAnswerTotals(rows: List<SimClientRowResult>): Map<String, Int> =
        rows
            .flatMap { it.stats.automaticAnswersByRule.entries }
            .groupingBy { it.key }
            .fold(0) { total, entry -> total + entry.value }
            .toSortedMap()

    /** Run-wide snapshot-shadow differences per prompt type and cause; the sample is the first one met. */
    private fun snapshotDifferenceTotals(rows: List<SimClientRowResult>): List<SnapshotDifferenceTotal> =
        rows
            .flatMapIndexed { row, result -> result.stats.snapshotDifferences.map { row to it } }
            .groupBy { (_, difference) -> difference.prompt to difference.cause }
            .map { (_, entries) -> SnapshotDifferenceTotal(entries.size, entries.distinctBy { it.first }.size, entries.first().second) }
            .sortedByDescending { it.count }

    /** Run-wide prompt option gaps per key; samples come from the first row that hit each key. */
    private fun promptOptionGapTotals(rows: List<SimClientRowResult>): List<PromptOptionGapEntry> =
        rows
            .flatMap { it.stats.promptOptionGaps }
            .groupBy { it.key }
            .map { (_, entries) -> entries.first().copy(count = entries.sumOf { it.count }) }
            .sortedWith(compareByDescending<PromptOptionGapEntry> { it.count }.thenBy { it.key })

    /** Run-wide unnamed defaults per asking site; samples come from the first row that hit each site. */
    private fun unnamedDefaultTotals(rows: List<SimClientRowResult>): List<UnnamedDefaultAnswer> =
        rows
            .flatMap { it.stats.unnamedDefaultAnswers }
            .groupBy { Triple(it.askedBy, it.promptType, it.semantic) }
            .map { (_, answers) -> answers.first().copy(count = answers.sumOf { it.count }) }
            .sortedWith(compareByDescending<UnnamedDefaultAnswer> { it.count }.thenBy { it.askedBy })

    private fun writeSummary(result: SimClientRunResult) {
        val path = config.summaryJson ?: File(config.outDir, "summary.json")
        path.parentFile?.mkdirs()
        val failures = result.rows.groupingBy { failureClass(it.stats) }.eachCount()
        val json =
            buildString {
                append('{')
                append("\"schemaVersion\":$STATS_SCHEMA_VERSION,")
                append("\"rowsRun\":${result.rows.size},")
                append("\"rowsSkipped\":${result.skipped},")
                append("\"strictFailures\":${result.strictFailures.size},")
                append("\"failureClasses\":${mapToJson(failures)},")
                append("\"affordability\":${AffordabilityTotals.of(result.rows.map { it.stats }).toJson()},")
                append("\"unnamedDefaultAnswers\":${unnamedDefaultAnswersToJson(unnamedDefaultTotals(result.rows))},")
                append("\"automaticAnswersByRule\":${mapToJson(automaticAnswerTotals(result.rows))},")
                append("\"promptOptionGaps\":${promptOptionGapsToJson(promptOptionGapTotals(result.rows))},")
                result.knownGaps?.let { report ->
                    append(
                        "\"knownGaps\":{\"unlisted\":${stringsToJson(report.unlisted)},\"stale\":${stringsToJson(report.stale)}," +
                            "\"malformed\":${stringsToJson(report.malformed)}},",
                    )
                }
                append("\"abilityLookups\":${AbilityLookupTotals.of(result.rows.map { it.stats }).toJson()},")
                append("\"snapshotDifferences\":${Json.encodeToString(snapshotDifferenceTotals(result.rows))},")
                if (config.offerDiff) {
                    append("\"offerDiff\":${OfferDiffReport.toJson(OfferDiffReport.totals(result.rows.map { it.stats }))},")
                }
                append("\"outDir\":${simJsonString(config.outDir.path)}")
                append('}')
            }
        path.writeText(json)
    }

    private fun ingestScry() {
        val out = Path.of(System.getProperty("user.home"), ".scry", "games")
        var count = 0
        config.outDir.listFiles { file -> isSimClientGameLogFile(file) }.orEmpty().forEach { log ->
            ingestSyntheticArtifacts(log, out)
            count += 1
        }
        println("Sim-client: $count game(s) ingested into $out")
    }

    private fun Throwable.rootCause(): Throwable {
        var current = this
        while (current.cause != null && current.cause !== current) current = current.cause ?: current
        return current
    }
}

internal fun openSimClientCardRepository(
    catalog: SimClientCardCatalog,
    clientDatabasePath: String?,
): CardRepository =
    when (catalog) {
        SimClientCardCatalog.Client -> ClientCardDatabase.open(overridePath = clientDatabasePath).cardRepository()
        SimClientCardCatalog.Forge -> {
            GameBootstrap.initializeCardDatabase(quiet = true)
            ForgeCardRepository.open()
        }
    }

private data class TimedRunContext(
    val tag: String,
    val logFile: File,
    val runLabel: String,
    val opponentRunLabel: String?,
    val seed: Long,
    val runKind: String,
    val deckOverlay: DeckOverlayReport?,
    val opponentDeckOverlay: DeckOverlayReport?,
    val moreDeckOverlays: List<DeckOverlayReport?>,
    val table: AtomicReference<TableRecorder?>,
    val driver: AtomicReference<SimClientDriver?>,
)

internal fun isSimClientGameLogFile(file: File): Boolean = file.extension == "log" && !file.name.endsWith(".console.log")

private fun DeckOverlayReport.toSyntheticArtifactSide(): SyntheticArtifactQuarantineSide =
    SyntheticArtifactQuarantineSide(
        policy = if (policy == SimClientExcludePolicy.ReplaceBasic) "replace-basic" else "skip-deck",
        removedCount = removedCount,
        removedCards = removedCards,
        replacement = replacement,
    )
