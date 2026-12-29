package leyline.bridge.coord

import forge.util.ThreadUtil
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import leyline.bridge.handoff.InteractivePromptBridge
import leyline.bridge.handoff.PromptOptionGap
import leyline.bridge.handoff.PromptRequest
import leyline.bridge.handoff.PromptSemantic
import leyline.bridge.handoff.ResolvedPromptRoute
import leyline.bridge.handoff.recordGapAnswer
import leyline.bridge.types.PrioritySignal
import leyline.game.PlaybackTerminalFailure
import leyline.testkit.BoardTest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class GameLoopControllerTest :
    BoardTest({
        test("puzzle teardown does not record coordinator cancellation as a loop failure") {
            val board = startPuzzleAtMain1FromResource("test-puzzles/lands-only.pzl")
            val controller = checkNotNull(board.bridge.gameLoopControllerForTest())

            board.bridge.teardownResources()

            assertSoftly {
                controller.isRunning shouldBe false
                controller.failure.shouldBeNull()
            }
        }

        test("coordinator failure during play remains a loop failure") {
            val board = startPuzzleAtMain1FromResource("test-puzzles/lands-only.pzl")
            val controller = checkNotNull(board.bridge.gameLoopControllerForTest())
            val cause = IllegalStateException("projection delivery failed")

            shouldThrow<PlaybackTerminalFailure> {
                board.bridge.cutCoordinator.failDelivery(cause)
            }

            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (controller.isRunning && System.nanoTime() < deadline) Thread.onSpinWait()
            val failure = controller.failure.shouldBeInstanceOf<PlaybackTerminalFailure>()
            failure.cause shouldBe cause
        }

        test("a crash is told once, and neither a finished game nor a shutdown is one") {
            val board = startPuzzleAtMain1FromResource("test-puzzles/lands-only.pzl")
            board.bridge.teardownResources()
            val crash = StackOverflowError("engine")

            fun toldAfter(
                stop: Boolean = false,
                block: () -> Unit,
            ): List<Throwable> {
                val told = CopyOnWriteArrayList<Throwable>()
                val loop = GameLoopController(board.game, onCrash = told::add)
                loop.launchGameThread("test", block)
                val engine = checkNotNull(loop.getEngineThread())
                if (stop) loop.shutdown()
                engine.join(2_000)
                engine.isAlive shouldBe false
                loop.shutdown()
                return told
            }

            assertSoftly {
                toldAfter { throw crash } shouldBe listOf(crash)
                toldAfter { } shouldBe emptyList()
                toldAfter { throw GameLoopController.EveryPersonEliminated() } shouldBe emptyList()
                toldAfter(stop = true) { CountDownLatch(1).await() } shouldBe emptyList()
            }
        }

        test("a crash is told after the loop stopped and whoever waited for it was woken") {
            val board = startPuzzleAtMain1FromResource("test-puzzles/lands-only.pzl")
            board.bridge.teardownResources()
            val signal = PrioritySignal()
            val seen = CompletableFuture<Pair<Boolean, Boolean>>()
            lateinit var loop: GameLoopController
            loop =
                GameLoopController(
                    board.game,
                    prioritySignal = signal,
                    onCrash = { seen.complete(loop.isRunning to signal.awaitSignal(0)) },
                )

            loop.launchGameThread("test") { error("engine") }

            val (running, woken) = seen.get(5, TimeUnit.SECONDS)
            assertSoftly {
                running shouldBe false
                woken shouldBe true
            }
        }

        test("the engine thread is a Forge game thread, so GameAction.invoke runs inline on it") {
            val board = startPuzzleAtMain1FromResource("test-puzzles/lands-only.pzl")
            board.bridge.teardownResources()
            val loop = GameLoopController(board.game)
            val onLoopThread = CompletableFuture<Pair<Boolean, Thread>>()

            loop.launchGameThread("test") {
                var ranOn: Thread? = null
                board.game.action.invoke { ranOn = Thread.currentThread() }
                onLoopThread.complete(ThreadUtil.isGameThread() to checkNotNull(ranOn))
            }
            val (isGameThread, ranOn) = onLoopThread.get(5, TimeUnit.SECONDS)

            assertSoftly {
                isGameThread shouldBe true
                ranOn shouldBe loop.getEngineThread()
            }
            loop.shutdown()
        }

        test("shutdown ends an engine thread that ignores interrupts and keeps answering through its prompt bridge") {
            val board = startPuzzleAtMain1FromResource("test-puzzles/lands-only.pzl")
            board.bridge.teardownResources()
            val bridge = InteractivePromptBridge(timeoutMs = null)
            val loop = GameLoopController(board.game, promptBridges = listOf(bridge))
            val request =
                PromptRequest(
                    promptType = "choose_cards",
                    message = "Choose cards (Land)",
                    options = listOf("Island"),
                    route = ResolvedPromptRoute.ModalChoice(PromptSemantic.Generic),
                )
            // An effect Forge re-asks forever, answered empty each time; clearing the flag hides the interrupt.
            loop.launchGameThread("test") {
                while (true) {
                    bridge.recordGapAnswer(request, PromptOptionGap.HiddenCandidates, listOf(0), emptyList())
                    Thread.interrupted()
                }
            }
            val engine = checkNotNull(loop.getEngineThread())

            loop.shutdown()
            engine.join(2_000)

            assertSoftly {
                engine.isAlive shouldBe false
                loop.failure.shouldBeNull()
            }
        }
    })
