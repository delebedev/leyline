package leyline.match

import forge.game.GameStage
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.longs.shouldBeGreaterThanOrEqual
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.bridge.bootstrap.ForgeGames
import leyline.bridge.handoff.BlockingInteraction
import leyline.bridge.handoff.PendingActionKind
import leyline.bridge.handoff.PendingActionState
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.SeatId
import leyline.game.PlaybackTerminalFailure
import leyline.game.state.GameBridge
import leyline.infra.MessageSink
import leyline.testkit.BoardTest
import leyline.testkit.TestCardRegistry
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.MatchServiceToClientMessage
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@Suppress("LargeClass")
class CoordinatorDrainBudgetTest :
    BoardTest({
        test("a continuous synchronization stream terminalizes and releases both waiting threads") {
            val board = startWithBoard { _, _, _ -> }
            val bridge = board.bridge
            bridge.cutCoordinator.registerViewer(SeatId(1))
            // Each stop advances the fake clock 30 s. Below the stop limit only the 1000 s ceiling
            // applies, so every real wait is priorityWaitMs; the fifth stop is past the 50 s total.
            bridge.priorityWaitMs = 30_000
            val clock = AtomicLong()
            val engineFailure = AtomicReference<Throwable>()
            val receiverFailure = AtomicReference<Throwable>()
            val engineDone = CountDownLatch(1)
            val receiverDone = CountDownLatch(1)
            val sink = DrainBudgetSink()
            val engine =
                Thread {
                    runCatching {
                        while (true) {
                            bridge.actionBridge(SeatId(1)).awaitAction(syncState())
                            clock.addAndGet(TimeUnit.SECONDS.toNanos(30))
                        }
                    }.onFailure(engineFailure::set)
                    engineDone.countDown()
                }.also { it.start() }
            bridge.awaitPriorityWithTimeout(1_000) shouldBe true
            val receiver =
                Thread {
                    runCatching {
                        drainCoordinatorBarrier(
                            sink,
                            bridge,
                            SeatId(1),
                            drainTimeoutMs = 50_000,
                            drainStopLimit = 5,
                            drainCeilingMs = 1_000_000,
                            nowNanos = clock::get,
                        )
                    }.onFailure(receiverFailure::set)
                    receiverDone.countDown()
                }.also { it.start() }
            try {
                assertSoftly {
                    receiverDone.await(60, TimeUnit.SECONDS) shouldBe true
                    engineDone.await(60, TimeUnit.SECONDS) shouldBe true
                    (receiverFailure.get() is PlaybackTerminalFailure) shouldBe true
                    engineFailure.get() shouldBe receiverFailure.get()
                    bridge.cutCoordinator.failure() shouldBe receiverFailure.get()
                    receiverFailure.get()?.cause?.message shouldBe
                        "Synchronization drain exceeded its 50000 ms limit after 5 synchronization stops without stack progress"
                    sink.gameStateIds.size shouldBeGreaterThanOrEqual 5
                    sink.gameStateIds.distinct().size shouldBe sink.gameStateIds.size
                }
            } finally {
                runCatching { bridge.cutCoordinator.failDelivery(IllegalStateException("Test teardown")) }
                engine.join(1_000)
                receiver.join(1_000)
            }
        }

        test("a progressing synchronization stream may exceed one horizon timeout") {
            val board = startWithBoard { _, _, _ -> }
            val bridge = board.bridge
            bridge.cutCoordinator.registerViewer(SeatId(1))
            bridge.priorityWaitMs = 200
            val actions = bridge.actionBridge(SeatId(1))
            val clock = AtomicLong()
            val engineFailure = AtomicReference<Throwable>()
            val stepNanos = TimeUnit.MILLISECONDS.toNanos(75)
            val engine =
                Thread {
                    runCatching {
                        for (stackSize in 4 downTo 1) {
                            actions.awaitAction(syncState(stackSize))
                            clock.addAndGet(stepNanos)
                        }
                        actions.awaitAction(syncState().copy(kind = PendingActionKind.PRIORITY))
                    }.onFailure {
                        engineFailure.set(it)
                        bridge.prioritySignal.signal()
                    }
                }.also { it.start() }

            // Read time at published horizons, rather than spending the 200 ms on thread scheduling.
            fun horizonTime(): Long {
                while (true) {
                    engineFailure.get()?.let { throw it }
                    if (actions.getPending() != null) return clock.get()
                    check(bridge.prioritySignal.awaitSignal(5_000)) { "Engine did not publish the next horizon" }
                }
            }

            try {
                val sink = DrainBudgetSink()
                assertSoftly {
                    drainCoordinatorBarrier(sink, bridge, SeatId(1), nowNanos = ::horizonTime).sent shouldBe true
                    clock.get() shouldBe 4 * stepNanos
                    clock.get() shouldBeGreaterThan TimeUnit.MILLISECONDS.toNanos(bridge.priorityWaitMs)
                    actions.getPending()?.state?.kind shouldBe PendingActionKind.PRIORITY
                    bridge.cutCoordinator.failure() shouldBe null
                    sink.messages.count { it.hasActionsAvailableReq() } shouldBe 1
                }
                actions.recheckPriority()
                engine.join(5_000)
                engineFailure.get()?.let { throw it }
                engine.isAlive shouldBe false
            } finally {
                runCatching { bridge.cutCoordinator.failDelivery(IllegalStateException("Test teardown")) }
                engine.join(1_000)
            }
        }

        // In this test and the ceiling test, fake steps are scaled to seconds so every remaining
        // budget the drain waits on strictly exceeds priorityWaitMs: each real horizon wait stays
        // at priorityWaitMs whatever the fake clock reads.
        test("a slow synchronization chain below the stop limit continues past the total drain time") {
            val board = startWithBoard { _, _, _ -> }
            val bridge = board.bridge
            bridge.cutCoordinator.registerViewer(SeatId(1))
            bridge.priorityWaitMs = 10_000
            val clock = AtomicLong()
            val stepNanos = TimeUnit.SECONDS.toNanos(40)
            val engine =
                Thread {
                    runCatching {
                        repeat(8) {
                            bridge.actionBridge(SeatId(1)).awaitAction(syncState())
                            clock.addAndGet(stepNanos)
                        }
                        bridge.actionBridge(SeatId(1)).awaitAction(syncState().copy(kind = PendingActionKind.PRIORITY))
                    }
                }.also { it.start() }
            try {
                bridge.awaitPriorityWithTimeout(1_000) shouldBe true
                val sink = DrainBudgetSink()
                assertSoftly {
                    drainCoordinatorBarrier(
                        sink,
                        bridge,
                        SeatId(1),
                        drainTimeoutMs = 100_000,
                        drainStopLimit = 20,
                        drainCeilingMs = 1_000_000,
                        nowNanos = clock::get,
                    ).sent shouldBe true
                    clock.get() shouldBe 8 * stepNanos
                    bridge.cutCoordinator.failure() shouldBe null
                    bridge
                        .actionBridge(SeatId(1))
                        .getPending()
                        ?.state
                        ?.kind shouldBe PendingActionKind.PRIORITY
                }
            } finally {
                runCatching { bridge.cutCoordinator.failDelivery(IllegalStateException("Test teardown")) }
                engine.join(1_000)
            }
        }

        test("a finite chain that shrinks the stack at every stop continues past the stop limit and the ceiling") {
            val board = startWithBoard { _, _, _ -> }
            val bridge = board.bridge
            bridge.cutCoordinator.registerViewer(SeatId(1))
            bridge.priorityWaitMs = 10_000
            val clock = AtomicLong()
            val stepNanos = TimeUnit.SECONDS.toNanos(30)
            // Three turn steps with an empty stack, then one land drop puts 20 landfall triggers on
            // the stack and each stop resolves one: 23 stops and 690 s, past the stop limit, the
            // total time and the ceiling, with only four stops that did not shrink the stack.
            val engine =
                Thread {
                    runCatching {
                        for (stackSize in listOf(0, 0, 0) + (20 downTo 1)) {
                            bridge.actionBridge(SeatId(1)).awaitAction(syncState(stackSize))
                            clock.addAndGet(stepNanos)
                        }
                        bridge.actionBridge(SeatId(1)).awaitAction(syncState().copy(kind = PendingActionKind.PRIORITY))
                    }
                }.also { it.start() }
            try {
                bridge.awaitPriorityWithTimeout(1_000) shouldBe true
                val sink = DrainBudgetSink()
                assertSoftly {
                    drainCoordinatorBarrier(
                        sink,
                        bridge,
                        SeatId(1),
                        drainTimeoutMs = 50_000,
                        drainStopLimit = 5,
                        drainCeilingMs = 200_000,
                        nowNanos = clock::get,
                    ).sent shouldBe true
                    clock.get() shouldBe 23 * stepNanos
                    bridge.cutCoordinator.failure() shouldBe null
                    bridge
                        .actionBridge(SeatId(1))
                        .getPending()
                        ?.state
                        ?.kind shouldBe PendingActionKind.PRIORITY
                }
            } finally {
                runCatching { bridge.cutCoordinator.failDelivery(IllegalStateException("Test teardown")) }
                engine.join(1_000)
            }
        }

        test("a slow resolution that shrinks the stack does not exhaust a nearly spent stalled budget") {
            val board = startWithBoard { _, _, _ -> }
            val bridge = board.bridge
            bridge.cutCoordinator.registerViewer(SeatId(1))
            bridge.priorityWaitMs = 10_000
            val clock = AtomicLong()
            // 90 s of the 100 s stalled ceiling go to stops that do not shrink the stack. The
            // next resolution takes 30 s and shrinks it, crossing the ceiling before it is released.
            // The drain reads the clock only while the engine is parked at a stop or finished, so a
            // read after a release always sees the engine's advance for the next stop.
            val engine =
                Thread {
                    runCatching {
                        repeat(4) {
                            bridge.actionBridge(SeatId(1)).awaitAction(syncState(5))
                            clock.addAndGet(TimeUnit.SECONDS.toNanos(30))
                        }
                        bridge.actionBridge(SeatId(1)).awaitAction(syncState(4))
                        bridge.actionBridge(SeatId(1)).awaitAction(syncState().copy(kind = PendingActionKind.PRIORITY))
                    }
                }.also { it.start() }
            try {
                bridge.awaitPriorityWithTimeout(1_000) shouldBe true
                val sink = DrainBudgetSink()
                assertSoftly {
                    drainCoordinatorBarrier(
                        sink,
                        bridge,
                        SeatId(1),
                        drainTimeoutMs = 50_000,
                        drainStopLimit = 1_000,
                        drainCeilingMs = 100_000,
                        nowNanos = {
                            awaitEngineParked(bridge, engine)
                            clock.get()
                        },
                    ).sent shouldBe true
                    clock.get() shouldBe TimeUnit.SECONDS.toNanos(120)
                    bridge.cutCoordinator.failure() shouldBe null
                    bridge
                        .actionBridge(SeatId(1))
                        .getPending()
                        ?.state
                        ?.kind shouldBe PendingActionKind.PRIORITY
                }
            } finally {
                runCatching { bridge.cutCoordinator.failDelivery(IllegalStateException("Test teardown")) }
                engine.join(1_000)
            }
        }

        test("an endless stream that refills its stack between stops terminalizes at the stalled-stop limit") {
            val board = startWithBoard { _, _, _ -> }
            val bridge = board.bridge
            bridge.cutCoordinator.registerViewer(SeatId(1))
            bridge.priorityWaitMs = 10_000
            val clock = AtomicLong()
            // Every other stop shrinks the stack and every other refills it, so half the stops stall.
            val engine =
                Thread {
                    runCatching {
                        var stackSize = 2
                        while (true) {
                            bridge.actionBridge(SeatId(1)).awaitAction(syncState(stackSize))
                            clock.addAndGet(TimeUnit.SECONDS.toNanos(30))
                            stackSize = 3 - stackSize
                        }
                    }
                }.also { it.start() }
            val receiverFailure = AtomicReference<Throwable>()
            val receiverDone = CountDownLatch(1)
            val sink = DrainBudgetSink()
            try {
                bridge.awaitPriorityWithTimeout(1_000) shouldBe true
                Thread {
                    runCatching {
                        drainCoordinatorBarrier(
                            sink,
                            bridge,
                            SeatId(1),
                            drainTimeoutMs = 50_000,
                            drainStopLimit = 5,
                            drainCeilingMs = 1_000_000,
                            nowNanos = clock::get,
                        )
                    }.onFailure(receiverFailure::set)
                    receiverDone.countDown()
                }.start()
                assertSoftly {
                    receiverDone.await(5_000, TimeUnit.MILLISECONDS) shouldBe true
                    (receiverFailure.get() is PlaybackTerminalFailure) shouldBe true
                    receiverFailure.get()?.cause?.message shouldBe
                        "Synchronization drain exceeded its 50000 ms limit after 5 synchronization stops without stack progress"
                }
            } finally {
                runCatching { bridge.cutCoordinator.failDelivery(IllegalStateException("Test teardown")) }
                engine.join(1_000)
            }
        }

        for ((stream, growth) in listOf("keeps refilling a tall stack" to 0, "grows its stack for ever" to 10)) {
            test("an endless stream that $stream terminalizes at the absolute ceiling") {
                val board = startWithBoard { _, _, _ -> }
                val bridge = board.bridge
                bridge.cutCoordinator.registerViewer(SeatId(1))
                bridge.priorityWaitMs = 10_000
                val clock = AtomicLong()
                val tallestStack = AtomicInteger()
                // Each cycle refills the stack and resolves it one object per stop, so only one stop
                // per cycle stalls and the stalled limits alone would allow thousands of seconds.
                val engine =
                    Thread {
                        runCatching {
                            for (height in generateSequence(50) { it + growth }) {
                                tallestStack.set(height)
                                for (stackSize in height downTo 1) {
                                    bridge.actionBridge(SeatId(1)).awaitAction(syncState(stackSize))
                                    clock.addAndGet(TimeUnit.SECONDS.toNanos(1))
                                }
                            }
                        }
                    }.also { it.start() }
                val receiverFailure = AtomicReference<Throwable>()
                val receiverDone = CountDownLatch(1)
                try {
                    bridge.awaitPriorityWithTimeout(1_000) shouldBe true
                    Thread {
                        runCatching {
                            drainCoordinatorBarrier(
                                DrainBudgetSink(),
                                bridge,
                                SeatId(1),
                                drainTimeoutMs = 50_000,
                                drainStopLimit = 1_000,
                                drainCeilingMs = 160_000,
                                drainAbsoluteCeilingMs = 400_000,
                                nowNanos = clock::get,
                            )
                        }.onFailure(receiverFailure::set)
                        receiverDone.countDown()
                    }.start()
                    assertSoftly {
                        receiverDone.await(10_000, TimeUnit.MILLISECONDS) shouldBe true
                        (receiverFailure.get() is PlaybackTerminalFailure) shouldBe true
                        receiverFailure.get()?.cause?.message shouldBe "Synchronization drain exceeded its 400000 ms absolute ceiling"
                        clock.get() shouldBeGreaterThanOrEqual TimeUnit.SECONDS.toNanos(400)
                        clock.get() shouldBeLessThan TimeUnit.SECONDS.toNanos(410L + tallestStack.get())
                    }
                } finally {
                    runCatching { bridge.cutCoordinator.failDelivery(IllegalStateException("Test teardown")) }
                    engine.join(1_000)
                }
            }
        }

        test("a landfall chain longer than the absolute ceiling completes and the turn goes on") {
            val board = startWithBoard { _, _, _ -> }
            val bridge = board.bridge
            bridge.cutCoordinator.registerViewer(SeatId(1))
            bridge.priorityWaitMs = 10_000
            val clock = AtomicLong()
            // 220 triggers at 10 s each take 2200 s, past the default 1800 s ceiling. The stops with
            // an empty stack after them do not shrink it.
            val stackSizes = listOf(0, 0) + (220 downTo 0) + List(20) { 0 }
            val engine =
                Thread {
                    runCatching {
                        for (stackSize in stackSizes) {
                            bridge.actionBridge(SeatId(1)).awaitAction(syncState(stackSize))
                            clock.addAndGet(TimeUnit.SECONDS.toNanos(10))
                        }
                        bridge.actionBridge(SeatId(1)).awaitAction(syncState().copy(kind = PendingActionKind.PRIORITY))
                    }
                }.also { it.start() }
            try {
                bridge.awaitPriorityWithTimeout(1_000) shouldBe true
                assertSoftly {
                    drainCoordinatorBarrier(DrainBudgetSink(), bridge, SeatId(1), nowNanos = clock::get).sent shouldBe true
                    clock.get() shouldBe TimeUnit.SECONDS.toNanos(10L * stackSizes.size)
                    bridge.cutCoordinator.failure() shouldBe null
                    bridge
                        .actionBridge(SeatId(1))
                        .getPending()
                        ?.state
                        ?.kind shouldBe PendingActionKind.PRIORITY
                }
            } finally {
                runCatching { bridge.cutCoordinator.failDelivery(IllegalStateException("Test teardown")) }
                engine.join(1_000)
            }
        }

        test("time the engine was suspended does not count towards the drain limits") {
            val board = startWithBoard { _, _, _ -> }
            val bridge = board.bridge
            bridge.cutCoordinator.registerViewer(SeatId(1))
            bridge.priorityWaitMs = 10_000
            val clock = AtomicLong()
            // The stack never shrinks, so nothing here earns progress credit.
            val engine =
                Thread {
                    runCatching {
                        repeat(4) {
                            bridge.actionBridge(SeatId(1)).awaitAction(syncState())
                            clock.addAndGet(TimeUnit.HOURS.toNanos(13))
                        }
                        bridge.actionBridge(SeatId(1)).awaitAction(syncState().copy(kind = PendingActionKind.PRIORITY))
                    }
                }.also { it.start() }
            try {
                bridge.awaitPriorityWithTimeout(1_000) shouldBe true
                assertSoftly {
                    drainCoordinatorBarrier(DrainBudgetSink(), bridge, SeatId(1), nowNanos = clock::get).sent shouldBe true
                    clock.get() shouldBe TimeUnit.HOURS.toNanos(52)
                    bridge.cutCoordinator.failure() shouldBe null
                    bridge
                        .actionBridge(SeatId(1))
                        .getPending()
                        ?.state
                        ?.kind shouldBe PendingActionKind.PRIORITY
                }
            } finally {
                runCatching { bridge.cutCoordinator.failDelivery(IllegalStateException("Test teardown")) }
                engine.join(1_000)
            }
        }

        test("a stuck stream still terminalizes in bounded engine time when a suspension interrupts it") {
            val board = startWithBoard { _, _, _ -> }
            val bridge = board.bridge
            bridge.cutCoordinator.registerViewer(SeatId(1))
            bridge.priorityWaitMs = 10_000
            val clock = AtomicLong()
            val stops = AtomicInteger()
            // One 13 h suspension, then 10 s of engine time per stop and no stack progress.
            val engine =
                Thread {
                    runCatching {
                        while (true) {
                            bridge.actionBridge(SeatId(1)).awaitAction(syncState(3))
                            clock.addAndGet(
                                if (stops.incrementAndGet() == 1) TimeUnit.HOURS.toNanos(13) else TimeUnit.SECONDS.toNanos(10),
                            )
                        }
                    }
                }.also { it.start() }
            val receiverFailure = AtomicReference<Throwable>()
            val receiverDone = CountDownLatch(1)
            try {
                bridge.awaitPriorityWithTimeout(1_000) shouldBe true
                Thread {
                    runCatching { drainCoordinatorBarrier(DrainBudgetSink(), bridge, SeatId(1), nowNanos = clock::get) }
                        .onFailure(receiverFailure::set)
                    receiverDone.countDown()
                }.start()
                assertSoftly {
                    receiverDone.await(10_000, TimeUnit.MILLISECONDS) shouldBe true
                    (receiverFailure.get() is PlaybackTerminalFailure) shouldBe true
                    receiverFailure.get()?.cause?.message shouldBe "Synchronization drain exceeded its 600000 ms ceiling"
                    // The suspension is charged 30 s, so the other 570 s take 57 stops.
                    stops.get() shouldBe 58
                }
            } finally {
                runCatching { bridge.cutCoordinator.failDelivery(IllegalStateException("Test teardown")) }
                engine.join(1_000)
            }
        }

        test("an endless synchronization stream below the stop limit terminalizes at the drain ceiling") {
            val board = startWithBoard { _, _, _ -> }
            val bridge = board.bridge
            bridge.cutCoordinator.registerViewer(SeatId(1))
            bridge.priorityWaitMs = 5_000
            val clock = AtomicLong()
            val engine =
                Thread {
                    runCatching {
                        while (true) {
                            bridge.actionBridge(SeatId(1)).awaitAction(syncState())
                            clock.addAndGet(TimeUnit.SECONDS.toNanos(30))
                        }
                    }
                }.also { it.start() }
            val receiverFailure = AtomicReference<Throwable>()
            val receiverDone = CountDownLatch(1)
            val sink = DrainBudgetSink()
            try {
                bridge.awaitPriorityWithTimeout(1_000) shouldBe true
                Thread {
                    runCatching {
                        drainCoordinatorBarrier(
                            sink,
                            bridge,
                            SeatId(1),
                            drainTimeoutMs = 50_000,
                            drainStopLimit = 1_000,
                            drainCeilingMs = 100_000,
                            nowNanos = clock::get,
                        )
                    }.onFailure(receiverFailure::set)
                    receiverDone.countDown()
                }.start()
                assertSoftly {
                    receiverDone.await(5_000, TimeUnit.MILLISECONDS) shouldBe true
                    (receiverFailure.get() is PlaybackTerminalFailure) shouldBe true
                    receiverFailure.get()?.cause?.message shouldBe "Synchronization drain exceeded its 100000 ms ceiling"
                    clock.get() shouldBe TimeUnit.SECONDS.toNanos(120)
                }
            } finally {
                runCatching { bridge.cutCoordinator.failDelivery(IllegalStateException("Test teardown")) }
                engine.join(1_000)
            }
        }

        test("a drain whose engine publishes nothing more returns when its priority wait expires, also after a suspension") {
            val board = startWithBoard { _, _, _ -> }
            val bridge = board.bridge
            bridge.cutCoordinator.registerViewer(SeatId(1))
            bridge.priorityWaitMs = 50
            val clock = AtomicLong()
            val released = CountDownLatch(1)
            val stuck = CountDownLatch(1)
            val engine =
                Thread {
                    runCatching {
                        bridge.actionBridge(SeatId(1)).awaitAction(syncState())
                        clock.addAndGet(TimeUnit.HOURS.toNanos(13))
                        released.countDown()
                        stuck.await()
                    }
                }.also { it.start() }
            try {
                bridge.awaitPriorityWithTimeout(1_000) shouldBe true
                val sink = DrainBudgetSink()
                assertSoftly {
                    drainCoordinatorBarrier(sink, bridge, SeatId(1), nowNanos = clock::get).synchronization shouldBe
                        SynchronizationDrain.Completed
                    released.await(1_000, TimeUnit.MILLISECONDS) shouldBe true
                    bridge.cutCoordinator.failure() shouldBe null
                    bridge.actionBridge(SeatId(1)).getPending() shouldBe null
                }
            } finally {
                stuck.countDown()
                runCatching { bridge.cutCoordinator.failDelivery(IllegalStateException("Test teardown")) }
                engine.join(1_000)
            }
        }

        test("a late horizon retains delivery after its ordinary wait expires") {
            val board = startWithBoard { _, _, _ -> }
            val bridge = board.bridge
            bridge.cutCoordinator.registerViewer(SeatId(1))
            bridge.priorityWaitMs = 25
            val released = CountDownLatch(1)
            val continueEngine = CountDownLatch(1)
            val engine =
                Thread {
                    runCatching {
                        bridge.actionBridge(SeatId(1)).awaitAction(syncState())
                        released.countDown()
                        continueEngine.await()
                        bridge.actionBridge(SeatId(1)).awaitAction(syncState().copy(kind = PendingActionKind.PRIORITY))
                    }
                }.also { it.start() }
            try {
                bridge.awaitPriorityWithTimeout(1_000) shouldBe true
                val sink = DrainBudgetSink()
                assertSoftly {
                    drainCoordinatorBarrier(sink, bridge, SeatId(1), drainTimeoutMs = 2_000).sent shouldBe true
                    released.await(500, TimeUnit.MILLISECONDS) shouldBe true
                    bridge.cutCoordinator.failure() shouldBe null
                    bridge.actionBridge(SeatId(1)).getPending() shouldBe null
                }
                continueEngine.countDown()
                bridge.awaitPriorityWithTimeout(1_000) shouldBe true
                val later = DrainBudgetSink()
                assertSoftly {
                    drainCoordinatorBarrier(later, bridge, SeatId(1), drainTimeoutMs = 2_000).sent shouldBe true
                    bridge.cutCoordinator.failure() shouldBe null
                    bridge
                        .actionBridge(SeatId(1))
                        .getPending()
                        ?.state
                        ?.kind shouldBe PendingActionKind.PRIORITY
                }
            } finally {
                continueEngine.countDown()
                runCatching { bridge.cutCoordinator.failDelivery(IllegalStateException("Test teardown")) }
                engine.join(1_000)
            }
        }

        test("a published priority window keeps its lifetime at an expired drain limit") {
            val board = startWithBoard { _, _, _ -> }
            val bridge = board.bridge
            bridge.cutCoordinator.registerViewer(SeatId(1))
            val engine =
                Thread {
                    runCatching { bridge.actionBridge(SeatId(1)).awaitAction(syncState().copy(kind = PendingActionKind.PRIORITY)) }
                }.also { it.start() }
            try {
                bridge.awaitPriorityWithTimeout(1_000) shouldBe true
                val sink = DrainBudgetSink()
                assertSoftly {
                    drainCoordinatorBarrier(sink, bridge, SeatId(1), drainTimeoutMs = 0, drainStopLimit = 0).sent shouldBe true
                    bridge.cutCoordinator.failure() shouldBe null
                    bridge
                        .actionBridge(SeatId(1))
                        .getPending()
                        ?.state
                        ?.kind shouldBe PendingActionKind.PRIORITY
                }
            } finally {
                runCatching { bridge.cutCoordinator.failDelivery(IllegalStateException("Test teardown")) }
                engine.join(1_000)
            }
        }

        test("a published numeric prompt keeps its lifetime at an expired drain limit") {
            val board = startWithBoard { _, human, _ -> addCard("Forest", human, ZoneType.Battlefield) }
            val bridge = board.bridge
            bridge.cutCoordinator.registerViewer(SeatId(1))
            val source =
                ForgeCardId(
                    board.human
                        .getZone(ZoneType.Battlefield)
                        .cards
                        .first()
                        .id,
                )
            val engine =
                Thread {
                    runCatching { bridge.cutCoordinator.awaitNumeric(BlockingInteraction.Numeric(source, 0, 2, 1), 2_000) }
                }.also { it.start() }
            try {
                bridge.awaitPriorityWithTimeout(1_000) shouldBe true
                val pending = checkNotNull(bridge.cutCoordinator.currentBlockingInteraction())
                val sink = DrainBudgetSink()
                assertSoftly {
                    drainCoordinatorBarrier(sink, bridge, SeatId(1), drainTimeoutMs = 0, drainStopLimit = 0).sent shouldBe true
                    bridge.cutCoordinator.failure() shouldBe null
                    bridge.cutCoordinator.currentBlockingInteraction() shouldBe pending
                    bridge.cutCoordinator.submitNumericAnswer(pending.interactionId, pending.gameStateId, 2) shouldBe true
                }
            } finally {
                runCatching { bridge.cutCoordinator.failDelivery(IllegalStateException("Test teardown")) }
                engine.join(1_000)
            }
        }

        test("a synchronization drain preserves priority published across its deadline") {
            val board = startWithBoard { _, _, _ -> }
            val bridge = board.bridge
            bridge.cutCoordinator.registerViewer(SeatId(1))
            val publishing = CountDownLatch(1)
            val engine =
                Thread {
                    runCatching {
                        bridge.actionBridge(SeatId(1)).awaitAction(syncState())
                        bridge.actionBridge(SeatId(1)).awaitAction(syncState().copy(kind = PendingActionKind.PRIORITY))
                    }
                }.also { it.start() }
            try {
                bridge.awaitPriorityWithTimeout(1_000) shouldBe true
                bridge.cutCoordinator.actions.beforePublished = {
                    publishing.countDown()
                    CountDownLatch(1).await(100, TimeUnit.MILLISECONDS)
                }
                val sink = DrainBudgetSink()
                assertSoftly {
                    drainCoordinatorBarrier(sink, bridge, SeatId(1), drainTimeoutMs = 50, drainStopLimit = 0).sent shouldBe true
                    publishing.count shouldBe 0L
                    bridge.cutCoordinator.failure() shouldBe null
                    bridge
                        .actionBridge(SeatId(1))
                        .getPending()
                        ?.state
                        ?.kind shouldBe PendingActionKind.PRIORITY
                }
            } finally {
                bridge.cutCoordinator.actions.beforePublished = null
                runCatching { bridge.cutCoordinator.failDelivery(IllegalStateException("Test teardown")) }
                engine.join(1_000)
            }
        }

        test("a committed terminal feed is delivered even after the drain limit") {
            val board = startWithBoard { _, _, _ -> }
            val bridge = board.bridge
            bridge.cutCoordinator.registerViewer(SeatId(1))
            bridge.cutCoordinator.publishConcession(SeatId(1))
            val sink = DrainBudgetSink()

            assertSoftly {
                drainCoordinatorBarrier(sink, bridge, SeatId(1), drainTimeoutMs = 0, drainStopLimit = 0).sent shouldBe true
                bridge.cutCoordinator.failure() shouldBe null
                bridge.cutCoordinator.hasCommittedBatches(SeatId(1)) shouldBe false
                sink.messages.any { it.hasGameStateMessage() && it.gameStateMessage.gameInfo.resultsCount > 0 } shouldBe true
            }
        }

        test("engine completion after synchronization returns before the terminal cut commits") {
            val board = startWithBoard { _, _, _ -> }
            val bridge = board.bridge
            bridge.cutCoordinator.registerViewer(SeatId(1))
            bridge.priorityWaitMs = 200
            val completed = CountDownLatch(1)
            val publishTerminal = CountDownLatch(1)
            val failure = AtomicReference<Throwable>()
            val engine =
                Thread {
                    runCatching {
                        bridge.actionBridge(SeatId(1)).awaitAction(syncState())
                        board.game.age = GameStage.GameOver
                        completed.countDown()
                        bridge.prioritySignal.signal()
                        publishTerminal.await()
                        bridge.cutCoordinator.publishConcession(SeatId(1))
                    }.onFailure(failure::set)
                }.also { it.start() }
            try {
                bridge.awaitPriorityWithTimeout(1_000) shouldBe true
                val sink = DrainBudgetSink()
                assertSoftly {
                    drainCoordinatorBarrier(sink, bridge, SeatId(1), drainTimeoutMs = 1_000).sent shouldBe true
                    completed.await(500, TimeUnit.MILLISECONDS) shouldBe true
                    bridge.cutCoordinator.committedGameOverOutcome() shouldBe null
                    bridge.cutCoordinator.failure() shouldBe null
                }
                publishTerminal.countDown()
                engine.join(1_000)
                failure.get() shouldBe null
                val terminalSink = DrainBudgetSink()
                drainCoordinatorBarrier(terminalSink, bridge, SeatId(1), drainTimeoutMs = 0, drainStopLimit = 0).sent shouldBe true
                terminalSink.messages.any { it.hasGameStateMessage() && it.gameStateMessage.gameInfo.resultsCount > 0 } shouldBe true
            } finally {
                publishTerminal.countDown()
                runCatching { bridge.cutCoordinator.failDelivery(IllegalStateException("Test teardown")) }
                engine.join(1_000)
            }
        }

        test("an expired drain limit returns once the game is over and before the game-over cut commits") {
            val board = startWithBoard { _, _, _ -> }
            val bridge = board.bridge
            bridge.cutCoordinator.registerViewer(SeatId(1))
            bridge.priorityWaitMs = 30_000
            val clock = AtomicLong()
            val receiverFailure = AtomicReference<Throwable>()
            val receiverDone = CountDownLatch(1)
            val engine =
                Thread {
                    runCatching {
                        while (true) {
                            bridge.actionBridge(SeatId(1)).awaitAction(syncState())
                            clock.addAndGet(TimeUnit.SECONDS.toNanos(30))
                        }
                    }
                }.also { it.start() }
            try {
                bridge.awaitPriorityWithTimeout(1_000) shouldBe true
                // The engine has marked the game over; its game-over cut has not committed.
                board.game.age = GameStage.GameOver
                Thread {
                    runCatching {
                        drainCoordinatorBarrier(
                            DrainBudgetSink(),
                            bridge,
                            SeatId(1),
                            drainTimeoutMs = 50_000,
                            drainStopLimit = 5,
                            drainCeilingMs = 100_000,
                            drainAbsoluteCeilingMs = 200_000,
                            // The engine parks at its next stop before the drain reads the clock, so
                            // the drain always finds a stop to release.
                            nowNanos = {
                                awaitEngineParked(bridge, engine)
                                clock.get()
                            },
                        )
                    }.onFailure(receiverFailure::set)
                    receiverDone.countDown()
                }.start()
                assertSoftly {
                    receiverDone.await(10, TimeUnit.SECONDS) shouldBe true
                    receiverFailure.get() shouldBe null
                    bridge.cutCoordinator.committedGameOverOutcome() shouldBe null
                    bridge.cutCoordinator.failure() shouldBe null
                    clock.get() shouldBeLessThan TimeUnit.SECONDS.toNanos(240)
                }
            } finally {
                runCatching { bridge.cutCoordinator.failDelivery(IllegalStateException("Test teardown")) }
                engine.join(1_000)
            }
        }

        for (seats in 2..3) {
            test("the observer releases a stop whose batch an earlier drain took in a $seats-player game") {
                val bridge = GameBridge(cardRepository = TestCardRegistry.repo)
                useBridge(bridge)
                bridge.wrapGame(ForgeGames.createPuzzleGame(playerCount = seats))
                bridge.cutCoordinator.registerViewer(SeatId(1))
                bridge.priorityWaitMs = 100
                val sent = CopyOnWriteArrayList<GREToClientMessage>()
                val sentAtRelease = AtomicInteger()
                val released = CountDownLatch(1)
                val sendStarted = CountDownLatch(1)
                val allowSend = CountDownLatch(1)
                val drainFailure = AtomicReference<Throwable>()
                val engine =
                    Thread {
                        runCatching {
                            bridge.actionBridge(SeatId(1)).awaitAction(syncState())
                            sentAtRelease.set(sent.size)
                            released.countDown()
                        }
                    }
                val sink =
                    object : MessageSink {
                        override fun send(messages: List<GREToClientMessage>) {
                            sendStarted.countDown()
                            check(allowSend.await(10, TimeUnit.SECONDS))
                            sent += messages
                        }

                        override fun sendRaw(msg: MatchServiceToClientMessage) = Unit
                    }
                val session =
                    MatchSession(
                        connection = ConnectionState(seatId = SeatId(1), matchId = "sync-stop", sink = sink, registry = MatchRegistry()),
                        gameBridge = bridge,
                        paceDelayMs = 0,
                    )
                val observer = MatchRuntimeDeliveryObserver(session, SeatId(1), MatchRuntimeDeliveryGeneration())
                val drain =
                    Thread {
                        runCatching {
                            synchronized(session.connection.sessionLock) {
                                // The stop is published after the drain looked for one and before it takes the batches.
                                drainCoordinatorBarrier(session, bridge, SeatId(1), beforeDrain = {
                                    engine.start()
                                    bridge.awaitPriorityWithTimeout(5_000) shouldBe true
                                })
                            }
                        }.onFailure(drainFailure::set)
                    }
                try {
                    drain.start()
                    sendStarted.await(10, TimeUnit.SECONDS) shouldBe true
                    assertSoftly {
                        releasableSynchronization(bridge, SeatId(1)) shouldNotBe null
                        bridge.cutCoordinator.hasCommittedBatches(SeatId(1)) shouldBe false
                    }

                    observer.start()

                    released.await(250, TimeUnit.MILLISECONDS) shouldBe false
                    allowSend.countDown()
                    assertSoftly {
                        released.await(5, TimeUnit.SECONDS) shouldBe true
                        sent.shouldNotBeEmpty()
                        sentAtRelease.get() shouldBe sent.size
                        drainFailure.get() shouldBe null
                        bridge.cutCoordinator.failure() shouldBe null
                    }
                } finally {
                    allowSend.countDown()
                    observer.stop()
                    runCatching { bridge.cutCoordinator.failDelivery(IllegalStateException("Test teardown")) }
                    drain.join(1_000)
                    engine.join(1_000)
                }
            }
        }

        test("a stop left pending at game over is not releasable") {
            val bridge = startWithBoard { _, _, _ -> }.bridge
            bridge.cutCoordinator.registerViewer(SeatId(1))
            val engine =
                Thread {
                    runCatching { bridge.actionBridge(SeatId(1)).awaitAction(syncState()) }
                }.also { it.start() }
            try {
                bridge.awaitPriorityWithTimeout(5_000) shouldBe true
                releasableSynchronization(bridge, SeatId(1)) shouldNotBe null

                bridge.cutCoordinator.publishConcession(SeatId(1))
                drainCoordinatorBarrier(DrainBudgetSink(), bridge, SeatId(1))

                assertSoftly {
                    bridge.cutCoordinator.hasCommittedBatches(SeatId(1)) shouldBe false
                    bridge.actionBridge(SeatId(1)).getPending() shouldNotBe null
                    releasableSynchronization(bridge, SeatId(1)) shouldBe null
                }
            } finally {
                runCatching { bridge.cutCoordinator.failDelivery(IllegalStateException("Test teardown")) }
                engine.join(1_000)
            }
        }
    })

private fun syncState(stackSize: Int = 0) =
    PendingActionState(
        phase = "CLEANUP",
        turn = 15,
        activePlayerId = 1,
        priorityPlayerId = 1,
        kind = PendingActionKind.SYNC_ONLY,
        stackSize = stackSize,
    )

private class DrainBudgetSink : GreMessageSink {
    val gameStateIds = mutableListOf<Int>()
    val messages = mutableListOf<GREToClientMessage>()

    override fun sendBundledGRE(messages: List<GREToClientMessage>) {
        this.messages += messages
        gameStateIds += messages.filter { it.hasGameStateMessage() }.map { it.gameStateId }
    }

    override fun sendRealGameState(
        bridge: GameBridge,
        revealForSeat: Int?,
    ) = Unit

    override fun sendGameOver() = Unit
}

/**
 * Waits until the engine thread is parked at a pending stop or has finished, so the caller
 * observes every clock advance the engine makes between stops.
 */
private fun awaitEngineParked(
    bridge: GameBridge,
    engine: Thread,
) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)

    fun parked() = bridge.actionBridge(SeatId(1)).getPending() != null || !engine.isAlive
    while (!parked() && System.nanoTime() < deadline) {
        Thread.onSpinWait()
    }
    check(parked()) { "engine did not park at a stop or finish within 5 s" }
}
