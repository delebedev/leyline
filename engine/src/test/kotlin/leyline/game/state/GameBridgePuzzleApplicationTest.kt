package leyline.game.state

import forge.ai.LobbyPlayerAi
import forge.game.Game
import forge.gamemodes.puzzle.Puzzle
import forge.util.MyRandom
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import leyline.bridge.types.SeatId
import leyline.config.EngineSettings
import leyline.testkit.BoardTest
import leyline.testkit.TestCardRegistry
import java.util.Random
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Forge settles an imported puzzle position right after the state import. Work the import
 * hands to `GameAction.invoke`, such as the starting mana pool, must have finished by then.
 */
private class ImportProbePuzzle :
    Puzzle(
        mapOf(
            "metadata" to listOf("Name:Starting Mana Pool", "Goal:Win", "Turns:1"),
            "state" to
                listOf(
                    "ActivePlayer=Human",
                    "ActivePhase=Main1",
                    "humanmanapool=4 W",
                    "humanlibrary=Plains",
                    "ailibrary=Plains",
                ),
        ),
    ) {
    val invokeThread = CompletableFuture<Thread>()
    var importThread: Thread? = null
    var manaAtImport: Int? = null
    var duringImport: () -> Unit = {}

    override fun beforeStateEffects(game: Game) {
        importThread = Thread.currentThread()
        game.action.invoke { invokeThread.complete(Thread.currentThread()) }
        manaAtImport =
            game.players
                .first { it.lobbyPlayer !is LobbyPlayerAi }
                .manaPool
                .totalMana()
        duringImport()
    }
}

class GameBridgePuzzleApplicationTest :
    BoardTest({
        fun <T> withPuzzleBridge(block: (GameBridge) -> T): T {
            val bridge = GameBridge(engineSettings = EngineSettings(bridgeTimeoutMs = 5_000), cardRepository = TestCardRegistry.repo)
            return try {
                block(bridge)
            } finally {
                bridge.shutdown()
            }
        }

        test("work the puzzle import hands to Forge completes inline") {
            val puzzle = ImportProbePuzzle()
            withPuzzleBridge { it.startStaticPuzzle(puzzle, SeatId(1)) {} }

            assertSoftly {
                puzzle.invokeThread.get(5, TimeUnit.SECONDS) shouldBe puzzle.importThread
                puzzle.manaAtImport shouldBe 5
            }
        }

        test("every puzzle import draws from its own match's random stream") {
            repeat(2) {
                val puzzle = ImportProbePuzzle()
                var importStream: Random? = null
                puzzle.duringImport = { importStream = MyRandom.getRandom() }
                withPuzzleBridge { it.startStaticPuzzle(puzzle, SeatId(1)) {} }

                assertSoftly {
                    importStream shouldBeSameInstanceAs MyRandom.getRandom()
                    MyRandom.lastSet() shouldBeSameInstanceAs MyRandom.getRandom()
                }
            }
        }

        test("a permanent that names a card as it enters takes the puzzle's named card") {
            TestCardRegistry.ensureCardRegistered("Skyseer's Chariot")
            val puzzle =
                Puzzle(
                    mapOf(
                        "metadata" to listOf("Name:Named On Entry", "Goal:Win", "Turns:1"),
                        "state" to
                            listOf(
                                "ActivePlayer=Human",
                                "ActivePhase=Main1",
                                "humanbattlefield=Skyseer's Chariot|NamedCard:Grizzly Bears",
                                "humanlibrary=Plains",
                                "ailibrary=Plains",
                            ),
                    ),
                )
            val namedCard =
                withPuzzleBridge { bridge ->
                    bridge.startStaticPuzzle(puzzle, SeatId(1)) {}
                    bridge
                        .getGame()!!
                        .getCardsIn(forge.game.zone.ZoneType.Battlefield)
                        .single { it.name == "Skyseer's Chariot" }
                        .namedCard
                }

            namedCard shouldBe "Grizzly Bears"
        }

        test("an interrupted puzzle start waits for application before it throws") {
            val puzzle = ImportProbePuzzle()
            val caller = Thread.currentThread()
            val importFinished = AtomicBoolean(false)
            puzzle.duringImport = {
                caller.interrupt()
                // The caller must take the interrupt and go back to waiting before the import ends.
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (caller.state != Thread.State.WAITING && System.nanoTime() < deadline) Thread.onSpinWait()
                importFinished.set(true)
            }
            var finishedWhenThrown = false
            val failure =
                withPuzzleBridge { bridge ->
                    try {
                        bridge.startStaticPuzzle(puzzle, SeatId(1)) {}
                        null
                    } catch (e: InterruptedException) {
                        finishedWhenThrown = importFinished.get()
                        e
                    }
                }
            val stillInterrupted = Thread.interrupted()

            assertSoftly {
                (failure is InterruptedException) shouldBe true
                finishedWhenThrown shouldBe true
                stillInterrupted shouldBe true
            }
        }
    })
