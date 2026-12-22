package leyline.bridge.handoff

import forge.game.card.Card
import forge.game.card.CardCollection
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.bridge.coord.PublishedBlockingInteraction
import leyline.bridge.forge.PlayerController
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.SeatId
import leyline.testkit.Board
import leyline.testkit.BoardTest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Optional, numeric and damage prompts follow the host's prompt failsafe: without one they
 * wait for the player however short the priority timeout is; with one, the deadline fires.
 */
class BlockingPromptFailsafeTest :
    BoardTest({
        val puzzle =
            """
            [metadata]
            Name:blocking prompt failsafe
            Goal:Win
            Turns:1

            [state]
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=Forest;Grizzly Bears
            humanlibrary=Forest
            aibattlefield=Runeclaw Bear
            ailibrary=Forest
            """.trimIndent()

        /** A priority timeout that would have answered each prompt long before the player does. */
        val shortClockMs = 50L
        val playerDelayMs = 400L

        fun Board.bears(): Card =
            human
                .getZone(ZoneType.Battlefield)
                .cards
                .first { it.name == "Grizzly Bears" }

        fun Board.awaitPublished(engine: Thread): PublishedBlockingInteraction {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (System.nanoTime() < deadline) {
                bridge.cutCoordinator.currentBlockingInteraction()?.let { return it }
                check(engine.isAlive) { "the engine returned before publishing the prompt" }
                Thread.onSpinWait()
            }
            error("no prompt was published")
        }

        test("without a prompt failsafe an optional prompt waits past the priority timeout for the player") {
            val board = startPuzzleAtMain1(puzzle)
            board.bridge.cutCoordinator.drain(SeatId(1))
            val gate = OptionalActionGate(GameActionBridge(timeoutMs = shortClockMs), board.bridge.cutCoordinator, promptDeadlines = false)
            val result = AtomicReference<Boolean>()
            val engine = Thread { result.set(gate.await(board.bears(), defaultOnTimeout = false, logContext = "test")) }.also { it.start() }
            val published = board.awaitPublished(engine)
            // The engine thread outlives a priority timeout several times over: nothing answers for the player.
            engine.join(playerDelayMs)

            engine.isAlive shouldBe true
            board.bridge.cutCoordinator.submitOptionalAnswer(published.interactionId, published.gameStateId, true) shouldBe true
            engine.join(3_000)
            result.get() shouldBe true
        }

        test("without a prompt failsafe a numeric prompt waits past the priority timeout for the player") {
            val board = startPuzzleAtMain1(puzzle)
            board.bridge.cutCoordinator.drain(SeatId(1))
            val gate = NumericInputGate(GameActionBridge(timeoutMs = shortClockMs), board.bridge.cutCoordinator, promptDeadlines = false)
            val result = AtomicReference<Int>()
            val engine =
                Thread {
                    result.set(
                        gate.await(board.bears().firstSpellAbility, min = 0, max = 3, defaultOnTimeout = 0, logContext = "test"),
                    )
                }.also { it.start() }
            val published = board.awaitPublished(engine)
            // The engine thread outlives a priority timeout several times over: nothing answers for the player.
            engine.join(playerDelayMs)

            engine.isAlive shouldBe true
            board.bridge.cutCoordinator.submitNumericAnswer(published.interactionId, published.gameStateId, 2) shouldBe true
            engine.join(3_000)
            result.get() shouldBe 2
        }

        test("without a prompt failsafe a damage assignment waits past the priority timeout for the player") {
            val board = startPuzzleAtMain1(puzzle)
            board.bridge.cutCoordinator.drain(SeatId(1))
            val attacker = board.bears()
            val blocker =
                board.ai
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .first { it.name == "Runeclaw Bear" }
            val gate =
                DamageAssignmentGate(GameActionBridge(timeoutMs = shortClockMs), board.bridge.cutCoordinator, promptDeadlines = false)
            val result = AtomicReference<MutableMap<Card?, Int>?>()
            val engine =
                Thread {
                    result.set(gate.await(attacker, CardCollection(listOf(blocker)), 2, board.ai, fallback = { mutableMapOf() }))
                }.also { it.start() }
            val published = board.awaitPublished(engine)
            // The engine thread outlives a priority timeout several times over: nothing answers for the player.
            engine.join(playerDelayMs)

            engine.isAlive shouldBe true
            val attackerInstanceId = board.bridge.getOrAllocInstanceId(ForgeCardId(attacker.id)).value
            val blockerInstanceId = board.bridge.getOrAllocInstanceId(ForgeCardId(blocker.id)).value
            board.bridge.cutCoordinator.submitDamageCommand(
                published.interactionId,
                published.gameStateId,
                listOf(DamageAssignmentCommand(attackerInstanceId, listOf(DamageAssignmentRow(blockerInstanceId, 2)), 2)),
            ) shouldBe true
            engine.join(3_000)
            result.get().shouldNotBeNull()[blocker] shouldBe 2
        }

        test("with a prompt failsafe the deadline still answers an unanswered optional prompt with its default") {
            val board = startPuzzleAtMain1(puzzle)
            board.bridge.cutCoordinator.drain(SeatId(1))
            val gate =
                OptionalActionGate(
                    GameActionBridge(timeoutMs = shortClockMs),
                    board.bridge.cutCoordinator,
                    promptDeadlines = true,
                )
            val result = AtomicReference<Boolean>()
            val engine = Thread { result.set(gate.await(board.bears(), defaultOnTimeout = false, logContext = "test")) }.also { it.start() }
            engine.join(3_000)

            assertSoftly {
                engine.isAlive shouldBe false
                result.get() shouldBe false
                board.bridge.cutCoordinator.currentBlockingInteraction() shouldBe null
            }
        }

        test("an opening-hand actions request takes the puts and declines the reveals at the deadline") {
            val board = startPuzzleAtMain1(puzzle)
            board.bridge.cutCoordinator.drain(SeatId(1))
            val card = ForgeCardId(board.bears().id)
            val reveal = BlockingInteraction.OpeningHandActions.Offer(card, takenByDefault = false)
            val put = BlockingInteraction.OpeningHandActions.Offer(card, takenByDefault = true)
            // The first request, and the re-request left after a taken put when the player deselected the reveal.
            listOf(listOf(reveal, put) to listOf(1), listOf(reveal) to emptyList()).forEach { (offers, taken) ->
                val result = AtomicReference<OpeningHandAnswer>()
                val engine =
                    Thread {
                        result.set(
                            board.bridge.cutCoordinator.awaitOpeningHandActions(
                                BlockingInteraction.OpeningHandActions(offers),
                                shortClockMs,
                            ),
                        )
                    }.also { it.start() }
                engine.join(3_000)

                assertSoftly {
                    engine.isAlive shouldBe false
                    result.get() shouldBe OpeningHandAnswer(taken, final = true)
                    board.bridge.cutCoordinator.currentBlockingInteraction() shouldBe null
                }
            }
        }

        /** A controller for the human seat whose prompt failsafe is [promptFailsafeMs], with a priority timeout that would fire first. */
        fun Board.controller(promptFailsafeMs: Long?): PlayerController {
            val prompt =
                InteractivePromptBridge(timeoutMs = promptFailsafeMs, strict = false).also {
                    it.runtimeBindings = bridge.cutCoordinator.prompts.bindings(SeatId(1))
                    it.setDiagnosticContext(game, Thread.currentThread())
                }
            return PlayerController(
                game,
                human,
                human.lobbyPlayer,
                prompt,
                bridge.seating,
                actionBridge = GameActionBridge(timeoutMs = shortClockMs),
                interactionRuntime = bridge.cutCoordinator,
            )
        }

        test("a controller on a seat without a prompt failsafe gives its number choice no deadline") {
            val board = startPuzzleAtMain1(puzzle)
            board.bridge.cutCoordinator.drain(SeatId(1))
            val controller = board.controller(promptFailsafeMs = null)
            val ability = board.bears().firstSpellAbility
            val result = AtomicReference<Int>()
            val engine = Thread { result.set(controller.chooseNumber(ability, "Choose", 0, 3)) }.also { it.start() }
            val published = board.awaitPublished(engine)
            // The engine thread outlives a priority timeout several times over: nothing answers for the player.
            engine.join(playerDelayMs)

            engine.isAlive shouldBe true
            board.bridge.cutCoordinator.submitNumericAnswer(published.interactionId, published.gameStateId, 2) shouldBe true
            engine.join(3_000)
            result.get() shouldBe 2
        }

        test("a controller on a seat with a prompt failsafe still defaults its number choice at the deadline") {
            val board = startPuzzleAtMain1(puzzle)
            board.bridge.cutCoordinator.drain(SeatId(1))
            val controller = board.controller(promptFailsafeMs = BLOCKING_PROMPT_FALLBACK_TIMEOUT_MS)
            val result = AtomicReference<Int>()
            val engine = Thread { result.set(controller.chooseNumber(board.bears().firstSpellAbility, "Choose", 0, 3)) }.also { it.start() }
            engine.join(3_000)

            assertSoftly {
                engine.isAlive shouldBe false
                result.get() shouldBe 0
            }
        }

        test("match shutdown wakes an optional prompt that has no deadline, without a default answer") {
            val board = startPuzzleAtMain1(puzzle)
            val owner = board.bridge.cutCoordinator
            owner.drain(SeatId(1))
            val gate = OptionalActionGate(GameActionBridge(timeoutMs = shortClockMs), owner, promptDeadlines = false)
            val result = AtomicReference<Boolean>()
            val failure = AtomicReference<Throwable>()
            val engine =
                Thread {
                    runCatching { gate.await(board.bears(), defaultOnTimeout = true, logContext = "test") }
                        .onSuccess(result::set)
                        .onFailure(failure::set)
                }.also { it.start() }
            val published = board.awaitPublished(engine)
            owner.shutdown()
            engine.join(3_000)

            assertSoftly {
                engine.isAlive shouldBe false
                result.get() shouldBe null
                failure.get() shouldNotBe null
                owner.currentBlockingInteraction() shouldBe null
                owner.submitOptionalAnswer(published.interactionId, published.gameStateId, true) shouldBe false
            }
        }
    })
