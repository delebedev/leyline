package leyline.bridge.coord

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import leyline.bridge.handoff.BlockingInteraction
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.SeatId
import leyline.testkit.BoardTest
import java.util.concurrent.atomic.AtomicReference

class OptionalAnswerPrioritySignalTest :
    BoardTest({
        val puzzle =
            """
            [metadata]
            Name:optional answer priority signal
            Goal:Win
            Turns:1

            [state]
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=Forest
            humanlibrary=Forest
            ailibrary=Forest
            """.trimIndent()

        test("an answered optional is marked resolved before the engine thread resumes; a timed-out one is not") {
            val board = startPuzzleAtMain1(puzzle)
            board.bridge.cutCoordinator.drain(SeatId(1))
            board.bridge.prioritySignal.consumePromptResolved()
            val source =
                board.human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .first()
            val interaction = BlockingInteraction.Optional(ForgeCardId(source.id), false, null, null)
            val seenOnResume = AtomicReference<Boolean>()
            val engine =
                Thread {
                    board.bridge.cutCoordinator.awaitOptional(interaction, timeoutMs = 30_000, defaultOnTimeout = false)
                    // The engine thread's next priority check reads the flag at once.
                    seenOnResume.set(board.bridge.prioritySignal.consumePromptResolved())
                }.also { it.start() }
            while (board.bridge.cutCoordinator.currentBlockingInteraction() == null) Thread.onSpinWait()
            val exact = checkNotNull(board.bridge.cutCoordinator.currentBlockingInteraction())
            board.bridge.cutCoordinator.submitOptionalAnswer(exact.interactionId, exact.gameStateId, false) shouldBe true
            engine.join(3_000)

            board.bridge.cutCoordinator.awaitOptional(interaction, timeoutMs = 1, defaultOnTimeout = false)

            assertSoftly {
                seenOnResume.get() shouldBe true
                board.bridge.prioritySignal.consumePromptResolved() shouldBe false
            }
        }
    })
