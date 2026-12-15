package leyline.tooling.simclient

import forge.util.AITimeoutTracker
import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import leyline.SimClientTag
import leyline.bridge.OfferDiffBucket
import leyline.bridge.OfferDiffDiagnostics
import leyline.tooling.headless.TestCardRegistry
import java.nio.file.Files
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeoutException

class SimClientRunnerTest :
    FunSpec({
        tags(SimClientTag)

        test("runner executes one tracked deck row and writes its artifacts") {
            registerRunnerCards()
            val outDir = Files.createTempDirectory("simclient-runner-deck").toFile()
            val result =
                SimClientRunner(
                    SimClientConfig(
                        deckSpec = "forest-only",
                        seedSpec = "42",
                        maxTurns = 1,
                        outDir = outDir,
                        excludeCardsFile = null,
                    ),
                    TestCardRegistry.repo,
                ).run()

            result.rows shouldHaveSize 1
            val row = result.rows.single().row
            row shouldBe
                DeckSimClientRow(
                    name = "forest-only",
                    deckList = "60 Forest\n",
                    opponentName = null,
                    opponentDeckList = null,
                    seed = 42,
                )
            assertSoftly {
                Files.exists(outDir.resolve("${row.tag}.log").toPath()) shouldBe true
                val meta = outDir.resolve("${row.tag}.meta.json").toPath()
                Files.exists(meta) shouldBe true
                Files.readString(meta) shouldContain "\"source\": \"simclient\""
                Files.readString(meta) shouldContain "\"deck:forest-only\""
                Files.exists(outDir.resolve("${row.tag}.stats.json").toPath()) shouldBe true
            }
        }

        test("runner executes one tracked puzzle row through the same runner") {
            registerRunnerCards()
            val outDir = Files.createTempDirectory("simclient-runner-puzzle").toFile()
            val result =
                SimClientRunner(
                    SimClientConfig(
                        puzzleSpec = "bolt-face.pzl",
                        seedSpec = "42",
                        maxTurns = 2,
                        outDir = outDir,
                        excludeCardsFile = null,
                    ),
                    TestCardRegistry.repo,
                ).run()

            result.rows shouldHaveSize 1
            val row = result.rows.single().row
            assertSoftly {
                row.runKind shouldBe "puzzle"
                row.runLabel shouldBe "bolt-face"
                Files.readString(outDir.resolve("${row.tag}.meta.json").toPath()) shouldContain "\"puzzle:bolt-face\""
                Files.exists(outDir.resolve("${row.tag}.stats.json").toPath()) shouldBe true
            }
        }

        test("a row that throws keeps the AI timeouts recorded before the failure") {
            registerRunnerCards()
            val outDir = Files.createTempDirectory("simclient-runner-ai-timeout").toFile()
            val result =
                SimClientRunner(
                    SimClientConfig(
                        deckSpec = "forest-only",
                        seedSpec = "42",
                        maxTurns = 1,
                        outDir = outDir,
                        excludeCardsFile = null,
                        continueOnException = true,
                    ),
                    TestCardRegistry.repo,
                    gameOverride = {
                        // a zero limit expires as soon as the session ends
                        val key = AITimeoutTracker.key(9101, 2)
                        AITimeoutTracker.begin(key, 0L, AITimeoutTracker.Decision.BLOCK)
                        AITimeoutTracker.end(key)
                        error("row failure after an AI timeout")
                    },
                ).run()

            val stats = result.rows.single().stats
            assertSoftly {
                stats.completionReason shouldBe "exception"
                stats.aiTimeoutsByDecision shouldBe mapOf("block" to 1)
            }
        }

        listOf(false, true).forEach { verbose ->
            test("a printed Forge evaluation failure makes its row fail strict mode (verbose=$verbose)") {
                registerRunnerCards()
                val outDir = Files.createTempDirectory("simclient-runner-console-failure").toFile()
                val otherThreads = Thread.currentThread().threadGroup
                var firstRow = true
                val result =
                    SimClientRunner(
                        SimClientConfig(
                            deckSpec = "forest-only",
                            seedSpec = "1..2",
                            outDir = outDir,
                            verbose = verbose,
                            strict = true,
                            excludeCardsFile = null,
                        ),
                        TestCardRegistry.repo,
                        gameOverride = {
                            if (firstRow) {
                                firstRow = false
                                Thread {
                                    val cause = StackOverflowError().apply { stackTrace = emptyArray() }
                                    ExecutionException(cause).printStackTrace()
                                }.apply { start() }.join()
                            } else {
                                val timeout = TimeoutException().apply { stackTrace = emptyArray() }
                                ExecutionException(timeout).apply { stackTrace = emptyArray() }.printStackTrace()
                                System.out.println("Caused by: java.lang.StackOverflowError")
                                Thread(otherThreads, {
                                    StackOverflowError().apply { stackTrace = emptyArray() }.printStackTrace(System.out)
                                }).apply { start() }.join()
                            }
                            failureStats().copy(gameOver = true, errorsByType = emptyMap(), completionReason = "natural")
                        },
                    ).run()

                result.rows shouldHaveSize 2
                val failed = result.strictFailures.single()
                assertSoftly {
                    failed.row.seed shouldBe 1L
                    failed.stats.gameOver shouldBe true
                    failed.stats.completionReason shouldBe "natural"
                    failed.stats.errorsByType shouldBe mapOf("java.lang.StackOverflowError" to 1)
                    failed.stats.logErrorSamples shouldBe listOf("java.lang.StackOverflowError")
                    failureClass(failed.stats) shouldBe "log-error"
                    failureClass(result.rows.last().stats) shouldBe "natural"
                    outDir.resolve("forest-only-s1.stats.json").readText() shouldContain
                        "\"errorsByType\":{\"java.lang.StackOverflowError\":1}"
                    if (!verbose) {
                        outDir.resolve("forest-only-s1.console.log").readText() shouldContain "Caused by: java.lang.StackOverflowError"
                    }
                }
            }
        }

        test("strict runner failures change the command exit status") {
            val stats = failureStats()
            val outDir = Files.createTempDirectory("simclient-runner-strict").toFile()

            fun run(strict: Boolean): Int =
                SimClientMain.run(
                    buildList {
                        addAll(listOf("--decks", "forest-only", "--seeds", "1", "--out-dir", outDir.path))
                        if (strict) add("--strict")
                    },
                    emptyMap(),
                ) { config ->
                    SimClientRunner(config, TestCardRegistry.repo) { stats }
                }

            run(strict = true) shouldBe 1
            run(strict = false) shouldBe 0

            val summary = outDir.resolve("summary.json").readText()
            assertSoftly {
                summary shouldContain "\"schemaVersion\":$STATS_SCHEMA_VERSION"
                summary shouldContain "\"rowsRun\":1"
                summary shouldContain "\"strictFailures\":1"
                summary shouldNotContain "promptHistogram"
            }
        }

        test("known-gaps lists judge every strict finding by key, and never accept evicted gaps") {
            val key = "UnmappedValue | ChooseTypeEffect#resolve | choose_type | StaticSubtypeChoice"
            val offer = "Shivan Dragon | Hand | ProjectionDrop | PermanentCreature | Spell 4 R R"
            val prompts = Files.createTempFile("known-prompt-gaps", ".txt").toFile().apply { writeText("$key #1\n") }
            val others = Files.createTempFile("known-gaps", ".txt").toFile().apply { writeText("LogError | test.failure #2\n$offer #3\n") }
            val outDir = Files.createTempDirectory("simclient-runner-known-gaps").toFile()
            val drop =
                OfferDiffDiagnostics.Finding(
                    OfferDiffDiagnostics.Key(
                        OfferDiffBucket.ProjectionDrop,
                        "Shivan Dragon",
                        "Hand",
                        "PermanentCreature",
                        "Spell 4 R R",
                        null,
                    ),
                    1,
                )

            fun run(
                vararg keys: String,
                offers: List<OfferDiffDiagnostics.Finding> = listOf(drop),
                lists: List<java.io.File> = listOf(prompts, others),
            ): Int =
                SimClientMain.run(
                    listOf("--decks", "forest-only", "--seeds", "1", "--out-dir", outDir.path) +
                        lists.flatMap { listOf("--known-gaps", it.path) },
                    emptyMap(),
                ) { config ->
                    val gaps = keys.map { PromptOptionGapEntry(it, 1, "Choose a creature type", emptyList()) }
                    val stats =
                        failureStats().copy(
                            completionReason = "max-turns",
                            promptOptionGaps = gaps,
                            offerDiff = OfferDiffDiagnostics.Snapshot(1, offers, emptyMap()),
                        )
                    SimClientRunner(config, TestCardRegistry.repo) { stats }
                }

            assertSoftly {
                run(key) shouldBe 0
                // Every finding is listed, so no row counts as a strict failure.
                outDir.resolve("summary.json").readText() shouldContain "\"strictFailures\":0,"
                run(key, lists = listOf(prompts)) shouldBe 1
                outDir.resolve("summary.json").readText() shouldContain "\"strictFailures\":1,"
                run() shouldBe 1
                run(key, offers = emptyList()) shouldBe 1
                run(key, lists = listOf(prompts)) shouldBe 1
                run(key, lists = listOf(prompts, prompts)) shouldBe 1
                run(key, "FamilyMisfit | X#resolve | choose_cards | RevealChoose") shouldBe 1
                run(key, PromptRouteAuditor.DROPPED_GAPS) shouldBe 1
                outDir.resolve("gaps.txt").readText() shouldBe
                    "${PromptRouteAuditor.DROPPED_GAPS} #?\nLogError | test.failure #?\n$offer #?\n$key #?\n"
            }
        }

        test("a strict finding's key names its cause, not the line it threw from") {
            val thrown =
                failureStats().copy(
                    exceptionMessage = "java.lang.IllegalStateException: no card 42",
                    exceptionStackTop = "leyline.bridge.Foo.bar:120",
                    validationViolationsByCheck = mapOf("MonotonicGsId" to 2),
                )
            assertSoftly {
                strictFindings(thrown) shouldBe
                    listOf("Exception | java.lang.IllegalStateException | leyline.bridge.Foo.bar", "Validation | MonotonicGsId")
                strictFindings(failureStats().copy(completionReason = "wall-timeout"), "bears") shouldBe listOf("Timeout | bears")
                strictFindings(failureStats().copy(completionReason = "natural", errorsByType = emptyMap())) shouldBe emptyList()
                strictFindings(
                    failureStats().copy(
                        completionReason = "natural",
                        errorsByType = emptyMap(),
                        knownAnnotationDetailKeys = setOf("AnnotationDetailKey | AddAbility | extra"),
                    ),
                ) shouldBe listOf("AnnotationDetailKey | AddAbility | extra")
                strictFindings(thrown.copy(exceptionStackTop = "leyline.bridge.Foo\$bar\$1.lambda\$invoke\$3:7")).first() shouldBe
                    "Exception | java.lang.IllegalStateException | leyline.bridge.Foo\$bar.lambda\$invoke"
                strictFindings(
                    failureStats().copy(
                        completionReason = "natural",
                        errorsByType = emptyMap(),
                        aiTimeoutsByDecision =
                            mapOf(
                                "block" to 2,
                            ),
                    ),
                ) shouldBe
                    listOf("AiTimeout | block")
            }
        }

        test("puzzle rows can follow the deck rows") {
            val config =
                SimClientConfig.parse(
                    listOf("--decks", "forest-only", "--seeds", "1..2", "--also-puzzles", "patchwork-banner-static-choice"),
                    emptyMap(),
                )!!
            expandSimClientRows(config).map { it.runKind to it.name } shouldBe
                listOf(
                    "deck" to "forest-only",
                    "deck" to "forest-only",
                    "puzzle" to "patchwork-banner-static-choice",
                    "puzzle" to "patchwork-banner-static-choice",
                )
        }

        test("summary sums affordability diagnostics by card across rows") {
            val stats =
                failureStats().copy(
                    errorsByType = emptyMap(),
                    completionReason = "max-turns",
                    offeredWhileUnsureByCard = mapOf("Chord of Calling" to 3),
                    offeredThenPaymentFailedByCard = mapOf("Savannah Lions (unsure)" to 1),
                )
            val outDir = Files.createTempDirectory("simclient-runner-affordability").toFile()
            SimClientMain.run(listOf("--decks", "forest-only", "--seeds", "1..2", "--out-dir", outDir.path), emptyMap()) { config ->
                SimClientRunner(config, TestCardRegistry.repo) { stats }
            }

            val summary = outDir.resolve("summary.json").readText()
            val row =
                statsToJson(
                    DeckSimClientRow(
                        name = "forest-only",
                        deckList = "60 Forest\n",
                        opponentName = null,
                        opponentDeckList = null,
                        seed = 1,
                    ),
                    stats,
                    SimClientPolicyMode.ForgeAi,
                )
            val affordability = Json.parseToJsonElement(summary).jsonObject.getValue("affordability")
            val rowJson = Json.parseToJsonElement(row).jsonObject
            assertSoftly {
                affordability shouldBe
                    Json.parseToJsonElement(
                        "{\"offeredWhileUnsure\":6,\"offeredThenPaymentFailed\":2," +
                            "\"offeredWhileUnsureByCard\":{\"Chord of Calling\":6}," +
                            "\"offeredThenPaymentFailedByCard\":{\"Savannah Lions (unsure)\":2}}",
                    )
                rowJson.getValue("offeredWhileUnsureByCard") shouldBe Json.parseToJsonElement("{\"Chord of Calling\":3}")
                rowJson.getValue("offeredThenPaymentFailedByCard") shouldBe
                    Json.parseToJsonElement("{\"Savannah Lions (unsure)\":1}")
            }
        }
    })

private fun registerRunnerCards() {
    TestCardRegistry.ensureDeckRegistered(
        """
        60 Forest
        4 Grizzly Bears
        4 Lightning Bolt
        4 Mountain
        """.trimIndent(),
    )
}

private fun failureStats() =
    GameStats(
        turn = 0,
        gameOver = false,
        iterations = 0,
        totalMessages = 0,
        promptHistogram = emptyMap(),
        hitIterCap = false,
        errorsByType = mapOf("test.failure" to 1),
        completionReason = "exception",
    )
