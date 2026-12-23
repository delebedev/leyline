package leyline.tooling.simclient

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import leyline.SimClientTag
import leyline.game.data.CardData
import leyline.game.data.CardRepository
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException

/** Whole Commander games with a synthetic person in several seats, on the shipping match runtime. */
class PeopleGameRunTest :
    FunSpec({
        tags(SimClientTag)

        test("two people drop, rejoin and finish, and the same line plays the same game again") {
            val game = "seed=4 drop=2@6 decks=commander/ghalta-stompy; commander/etali-burn"
            val outDir = Files.createTempDirectory("simclient-people").toFile()
            val args = listOf("--card-catalog", "forge", "--out-dir", outDir.path, "--people-game", game, "--people-game", game)

            val rows = SimClientRunner(SimClientConfig.parse(args, emptyMap()).shouldNotBeNull()).run().rows

            withClue(rows.map { it.stats.validationViolations + it.stats.logErrorSamples + it.stats.stalledPrompt }) {
                assertSoftly {
                    rows.flatMap { strictFindings(it.stats) }.shouldBeEmpty()
                    rows.map { it.stats.table?.ending }.toSet() shouldBe setOf("winner")
                    rows.map { it.stats.people?.eventsDone }.toSet() shouldBe setOf(listOf("drop=2@6", "rejoined=2@6"))
                    rows.map { it.stats.people?.digest }.toSet().size shouldBe 1
                    outDir.listFiles { file -> isSimClientGameLogFile(file) }.orEmpty().size shouldBe 2
                }
            }
        }

        test("an AI failure printed while a person is advised is a finding, also when the game stops early") {
            val outDir = Files.createTempDirectory("simclient-people").toFile()
            val game = "seed=4 decks=commander/ghalta-stompy; commander/etali-burn"
            val args = listOf("--card-catalog", "forge", "--out-dir", outDir.path, "--people-game", game, "--max-turns", "1")
            val real = openSimClientCardRepository(SimClientCardCatalog.Forge, null)
            val failing =
                object : CardRepository by real {
                    override fun findByGrpId(grpId: Int): CardData? {
                        if (Thread.currentThread().name.startsWith(
                                "simclient-",
                            )
                        ) {
                            ExecutionException(IllegalStateException("boom")).printStackTrace()
                        }
                        return real.findByGrpId(grpId)
                    }
                }

            // Engine threads of matches that timed out earlier in the run.
            val over = CountDownLatch(1)
            repeat(8) { Thread({ over.await() }, "Game loop earlier match").apply { isDaemon = true }.start() }

            val row =
                try {
                    SimClientRunner(SimClientConfig.parse(args, emptyMap()).shouldNotBeNull(), failing).run().rows.single()
                } finally {
                    over.countDown()
                }

            assertSoftly {
                strictFindings(row.stats, "row") shouldBe
                    listOf("UnfinishedTable | table-unfinished | row", "LogError | java.lang.IllegalStateException")
                row.stats.stalledPrompt.orEmpty() shouldContain "engine Game loop"
                row.stats.stalledPrompt.orEmpty() shouldNotContain "earlier match"
            }
        }
    })
