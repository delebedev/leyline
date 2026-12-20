package leyline.bridge.coord

import forge.game.card.Card
import forge.game.card.CardCollection
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import leyline.bridge.handoff.BlockingInteraction
import leyline.bridge.handoff.DamageAssignmentCommand
import leyline.bridge.handoff.DamageAssignmentGate
import leyline.bridge.handoff.DamageAssignmentRow
import leyline.bridge.handoff.GameActionBridge
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.SeatId
import leyline.testkit.BoardTest
import leyline.testkit.TestActionWindowRuntime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class MatchBlockingInteractionTimeoutTest :
    BoardTest({
        val puzzle =
            """
            [metadata]
            Name:blocking interaction timeout
            Goal:Win
            Turns:1

            [state]
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanhand=Forest
            humanbattlefield=Forest
            humanlibrary=Forest
            ailibrary=Forest
            """.trimIndent()

        fun numeric(board: leyline.testkit.Board) =
            BlockingInteraction.Numeric(
                ForgeCardId(
                    board.human
                        .getZone(ZoneType.Battlefield)
                        .cards
                        .first()
                        .id,
                ),
                0,
                2,
                1,
            )

        test("answered blocking window is hidden before engine cleanup") {
            val board = startPuzzleAtMain1(puzzle)
            board.bridge.cutCoordinator.drain(SeatId(1))
            val returned = CountDownLatch(1)
            val failure = AtomicReference<Throwable>()
            Thread {
                runCatching { board.bridge.cutCoordinator.awaitNumeric(numeric(board), 3_000) }
                    .onSuccess { returned.countDown() }
                    .onFailure(failure::set)
            }.start()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (board.bridge.cutCoordinator.currentBlockingInteraction() == null &&
                failure.get() == null &&
                System.nanoTime() < deadline
            ) {
                Thread.onSpinWait()
            }
            check(failure.get() == null) { "numeric interaction failed: ${failure.get()}" }
            val pending = checkNotNull(board.bridge.cutCoordinator.currentBlockingInteraction())

            assertSoftly {
                board.bridge.cutCoordinator.submitNumericAnswer(pending.interactionId, pending.gameStateId, 2) shouldBe true
                board.bridge.cutCoordinator.currentBlockingInteraction() shouldBe null
                board.bridge.cutCoordinator.submitNumericAnswer(pending.interactionId, pending.gameStateId, 1) shouldBe false
            }
            check(returned.await(3, TimeUnit.SECONDS))
        }

        test("timed-out blocking window rejects a late answer without output or state change") {
            val board = startPuzzleAtMain1(puzzle)
            board.bridge.cutCoordinator.drain(SeatId(1))
            val returned = AtomicReference<Int>()
            val engine = Thread { returned.set(board.bridge.cutCoordinator.awaitNumeric(numeric(board), 200)) }.also { it.start() }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            var published = board.bridge.cutCoordinator.currentBlockingInteraction()
            while (published == null && System.nanoTime() < deadline) {
                Thread.onSpinWait()
                published = board.bridge.cutCoordinator.currentBlockingInteraction()
            }
            val exact = checkNotNull(published)
            engine.join(3_000)
            val projection = board.bridge.projectionStateSnapshot()
            val counter = board.counter.snapshot()
            val queued = board.bridge.cutCoordinator.drain(SeatId(1))

            assertSoftly {
                returned.get() shouldBe 1
                board.bridge.cutCoordinator.submitNumericAnswer(exact.interactionId, exact.gameStateId, 2) shouldBe false
                board.bridge.projectionStateSnapshot() shouldBe projection
                board.counter.snapshot() shouldBe counter
                board.bridge.cutCoordinator.drain(SeatId(1)) shouldBe emptyList()
                queued.flatten().any { it.hasNumericInputReq() } shouldBe true
            }
        }

        test("answer completed before timeout retirement wins the interaction") {
            val board = startPuzzleAtMain1(puzzle)
            board.bridge.cutCoordinator.drain(SeatId(1))
            val timedOut = CountDownLatch(1)
            val release = CountDownLatch(1)
            board.bridge.cutCoordinator.beforeBlockingTimeoutClaim = {
                timedOut.countDown()
                check(release.await(3, TimeUnit.SECONDS))
            }
            val returned = AtomicReference<Int>()
            val engine = Thread { returned.set(board.bridge.cutCoordinator.awaitNumeric(numeric(board), 20)) }.also { it.start() }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            var pending = board.bridge.cutCoordinator.currentBlockingInteraction()
            while (pending == null && System.nanoTime() < deadline) {
                Thread.onSpinWait()
                pending = board.bridge.cutCoordinator.currentBlockingInteraction()
            }
            val exact = checkNotNull(pending)
            check(timedOut.await(3, TimeUnit.SECONDS))

            board.bridge.cutCoordinator.submitNumericAnswer(exact.interactionId, exact.gameStateId, 2) shouldBe true
            release.countDown()
            engine.join(3_000)
            board.bridge.cutCoordinator.beforeBlockingTimeoutClaim = null

            returned.get() shouldBe 2
            board.bridge.cutCoordinator.currentBlockingInteraction() shouldBe null
        }

        test("a re-sent damage request restarts the engine's wait for an answer") {
            val board = startPuzzleAtMain1(puzzle)
            board.bridge.cutCoordinator.drain(SeatId(1))
            val attacker =
                board.human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .first()
            val blocker =
                board.ai
                    .getZone(ZoneType.Library)
                    .cards
                    .first()
            val interaction =
                BlockingInteraction.Damage.of(
                    attackerId = ForgeCardId(attacker.id),
                    blockerIds = listOf(ForgeCardId(blocker.id)),
                    damageDealt = 2,
                    hasDeathtouch = false,
                    hasTrample = false,
                    hasDefender = true,
                )
            val resent = CountDownLatch(1)
            // The first deadline passes; re-sending before the engine claims it must keep the window open.
            board.bridge.cutCoordinator.beforeBlockingTimeoutClaim = {
                if (resent.count > 0) {
                    val open = checkNotNull(board.bridge.cutCoordinator.currentBlockingInteraction())
                    check(board.bridge.cutCoordinator.resendDamage(open.interactionId, open.gameStateId))
                    resent.countDown()
                }
            }
            val returned = AtomicReference<MutableMap<forge.game.card.Card?, Int>?>()
            val engine =
                Thread {
                    returned.set(
                        board.bridge.cutCoordinator.awaitDamage(
                            interaction,
                            attacker,
                            forge.game.card.CardCollection(listOf(blocker)),
                            board.ai,
                            timeoutMs = 1_000,
                            fallback = { mutableMapOf() },
                        ),
                    )
                }.also { it.start() }
            check(resent.await(3, TimeUnit.SECONDS))
            val open = checkNotNull(board.bridge.cutCoordinator.currentBlockingInteraction())
            val attackerInstanceId = board.bridge.getOrAllocInstanceId(ForgeCardId(attacker.id)).value
            val blockerInstanceId = board.bridge.getOrAllocInstanceId(ForgeCardId(blocker.id)).value

            board.bridge.cutCoordinator.submitDamageCommand(
                open.interactionId,
                open.gameStateId,
                listOf(DamageAssignmentCommand(attackerInstanceId, listOf(DamageAssignmentRow(blockerInstanceId, 2)), 2)),
            ) shouldBe true
            engine.join(3_000)
            board.bridge.cutCoordinator.beforeBlockingTimeoutClaim = null

            returned.get()?.get(blocker) shouldBe 2
        }
        test("a request re-sent on reconnect restarts the engine's wait for an answer") {
            val board = startPuzzleAtMain1(puzzle)
            val coordinator = board.bridge.cutCoordinator
            coordinator.drain(SeatId(1))
            val rebound = AtomicReference<Int>()
            // The first deadline passes; a reconnect re-send before the engine claims it must keep the window open.
            coordinator.beforeBlockingTimeoutClaim = {
                if (rebound.get() == null) {
                    synchronized(coordinator.feedLock) {
                        val horizon = checkNotNull(coordinator.prompts.reconnectHorizonLocked(SeatId(1)))
                        val resent =
                            horizon.request
                                .toBuilder()
                                .setMsgId(horizon.request.msgId + 100)
                                .setGameStateId(horizon.request.gameStateId + 100)
                                .build()
                        horizon.bindLocked(resent, listOf(resent))
                        rebound.set(resent.gameStateId)
                    }
                }
            }
            val returned = AtomicReference<Int>()
            val engine = Thread { returned.set(coordinator.awaitNumeric(numeric(board), 1_000)) }.also { it.start() }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (rebound.get() == null && System.nanoTime() < deadline) Thread.onSpinWait()
            val open = checkNotNull(coordinator.currentBlockingInteraction())

            assertSoftly {
                open.gameStateId shouldBe rebound.get()
                coordinator.submitNumericAnswer(open.interactionId, open.gameStateId, 2) shouldBe true
            }
            engine.join(3_000)
            coordinator.beforeBlockingTimeoutClaim = null

            returned.get() shouldBe 2
        }
        test("an unanswered request to assign as though unblocked declines, and Forge divides the damage without asking again") {
            val board = startPuzzleAtMain1(puzzle)
            board.bridge.cutCoordinator.drain(SeatId(1))
            val attacker =
                board.human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .first()
            val blockers = CardCollection(board.ai.getZone(ZoneType.Library).cards)
            val gate =
                DamageAssignmentGate(
                    GameActionBridge(timeoutMs = 200, windowRuntime = TestActionWindowRuntime()),
                    board.bridge.cutCoordinator,
                    promptDeadlines = true,
                )
            val forgeDivision = mutableMapOf<Card?, Int>(blockers.first() to 2)

            assertSoftly {
                gate.awaitIgnoreBlockers(attacker, blockers, damageDealt = 2, defender = board.ai) shouldBe false
                gate.takeDeclined(attacker, blockers) { forgeDivision } shouldBe forgeDivision
                gate.takeDeclined(attacker, blockers) { error("taken once") } shouldBe null
                board.bridge.cutCoordinator.currentBlockingInteraction() shouldBe null
            }
        }
    })
