package leyline.match

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldBeIn
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import leyline.IntegrationTag
import leyline.bridge.bootstrap.GameBootstrap
import leyline.bridge.coord.ClockReading
import leyline.bridge.types.SeatId
import leyline.config.MatchTimers
import leyline.game.mapping.PromptIds
import leyline.testkit.TestCardRegistry
import leyline.testkit.clientMessage
import leyline.testkit.declareAttackersResp
import leyline.testkit.performAction
import leyline.testkit.playerDamageRecipient
import leyline.testkit.selectNResp
import leyline.testkit.selectTargetsResp
import leyline.testkit.submitTargetsReq
import leyline.tooling.headless.manaTypeResp
import wotc.mtgo.gre.external.messaging.Messages.*
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class MatchTimersFlowTest :
    FunSpec({
        tags(IntegrationTag)

        beforeSpec {
            GameBootstrap.initializeCardDatabase(quiet = true)
            TestCardRegistry.ensureRegistered()
        }

        test("each request runs the timer of the seat it asks, and the answer returns it to zero") {
            match(MatchTimers.Inactivity).use { match ->
                val time = match.stopTime()
                val asked = mutableMapOf<Int, MutableSet<GREMessageType>>()
                match.play { seat, prompt ->
                    asked.getOrPut(seat) { mutableSetOf() } += prompt.type
                    val timers = match.timersAt(seat, prompt)
                    withClue("seat $seat ${prompt.type} msgId=${prompt.msgId}") {
                        assertSoftly {
                            // protocol: Timers.set-inactivity-only
                            timers.keys shouldBe setOf(1, 2)
                            timers.values.map { Triple(it.type, it.durationSec, it.behavior) }.toSet() shouldBe
                                setOf(Triple(TimerType.Inactivity_a5e2, 1020, TimerBehavior.Timeout_a3cd))
                            // protocol: Timers.open-request
                            timers.values.filter { it.running }.map { it.timerId } shouldBe listOf(seat)
                            timers.values.map { it.elapsedMs }.toSet() shouldBe setOf(0)
                        }
                    }
                    time.addAndGet(5_000)
                }
                val states = (1..2).flatMap { match.greHistory(it) }.filter { it.hasGameStateMessage() }.map { it.gameStateMessage }
                assertSoftly {
                    for (seat in 1..2) {
                        asked.getValue(seat) shouldContainAll
                            setOf(
                                GREMessageType.MulliganReq_aa0d,
                                GREMessageType.ActionsAvailableReq_695e,
                                GREMessageType.SelectTargetsReq_695e,
                                GREMessageType.DeclareAttackersReq_695e,
                                GREMessageType.DeclareBlockersReq_695e,
                            )
                    }
                    states.map { it.gameInfo.maxTimeoutCount }.toSet() shouldBe setOf(0)
                    // protocol: Timers.seat-runs
                    states.flatMap { it.playersList }.map { it.systemSeatNumber to it.timerIdsList.toList() }.toSet() shouldBe
                        setOf(1 to listOf(1), 2 to listOf(2))
                }
            }
        }

        test("a refused answer and a reconnect leave the used time as it is") {
            match(MatchTimers.Inactivity).use { match ->
                val time = match.stopTime()
                match.keepAll()
                val (seat, prompt) = match.awaitGre { it.hasActionsAvailableReq() }
                time.addAndGet(7_000)
                val pass = performAction { actionType = ActionType.Pass }
                match.reply(seat, prompt.toBuilder().setMsgId(prompt.msgId - 1).build(), pass)
                match.awaitGre(seat) { it.type == GREMessageType.IllegalRequest }
                time.addAndGet(3_000)
                val other = 3 - seat
                val before = match.greHistory(other).size
                match.connect(other)
                match.awaitGre(other) { it.gameStateMessage.type == GameStateType.Full }
                val full = match.greHistory(other).drop(before).first { it.gameStateMessage.type == GameStateType.Full }
                val timers = full.gameStateMessage.timersList.associateBy { it.timerId }
                assertSoftly {
                    timers.getValue(seat).running shouldBe true
                    timers.getValue(seat).elapsedMs shouldBe 10_000
                    timers.getValue(seat).elapsedSec shouldBe 10
                    timers.getValue(other).running shouldBe false
                }
                match.connect(seat)
                val (_, again) = match.awaitGre(seat) { it.hasActionsAvailableReq() }
                match.running(seat, again) shouldBe listOf(seat to 10_000)
            }
        }

        test("a request that is sent again after a refused answer keeps the used time") {
            match(MatchTimers.Inactivity).use { match ->
                val time = match.stopTime()
                match.keepAll()
                val (seat, prompt) =
                    match.playUntil(play = { _, actions ->
                        actions.firstOrNull { it.actionType == ActionType.Play_add3 }
                            ?: actions.firstOrNull {
                                it.actionType == ActionType.Cast &&
                                    it.grpId == TestCardRegistry.repo.findGrpIdByName("Raging Goblin") &&
                                    it.hasAutoTapSolution()
                            }
                    }) { _, prompt -> prompt.hasDeclareAttackersReq() }
                time.addAndGet(7_000)
                match.reply(seat, prompt, declareAttackersResp(listOf(999_999)))
                match.awaitGre(seat) { it.type == GREMessageType.IllegalRequest }
                val (_, again) = match.awaitGre(seat) { it.hasDeclareAttackersReq() }
                match.running(seat, again) shouldBe listOf(seat to 7_000)
            }
        }

        test("a refused cost gives no new time, and an accepted one does even when the payment then fails") {
            match(MatchTimers.Inactivity, deck = "60 Gut Shot").use { match ->
                val time = match.stopTime()
                match.keepAll()
                val (seat, priority) = match.awaitGre { it.hasActionsAvailableReq() }
                time.addAndGet(5_000)
                match.reply(
                    seat,
                    priority,
                    performAction(priority.actionsAvailableReq.actionsList.first { it.actionType == ActionType.Cast }),
                )

                val (_, cost) = match.awaitGre(seat) { it.hasCastingTimeOptionsReq() }
                match.running(seat, cost) shouldBe listOf(seat to 0)

                fun red(asked: GREToClientMessage) =
                    manaTypeResp(asked.castingTimeOptionsReq.castingTimeOptionReqList.map { it.ctoId to ManaColor.Red_afc9 })
                time.addAndGet(10_000)
                match.reply(seat, cost, red(cost))
                val (_, costAgain) = match.awaitGre(seat) { it.hasCastingTimeOptionsReq() }
                match.running(seat, costAgain) shouldBe listOf(seat to 10_000)

                match.reply(seat, costAgain, red(costAgain))
                val (_, targets) = match.awaitGre(seat) { it.hasSelectTargetsReq() }
                match.running(seat, targets) shouldBe listOf(seat to 0)
                time.addAndGet(20_000)
                match.reply(seat, targets, selectTargetsResp(listOf(3 - seat)))
                val (_, chosen) = match.awaitGre(seat) { it.hasSelectTargetsReq() }
                time.addAndGet(3_000)
                match.reply(seat, chosen, submitTargetsReq())
                val (_, priorityAgain) = match.awaitGre(seat) { it.hasActionsAvailableReq() }
                match.greHistory(seat).count { it.type == GREMessageType.IllegalRequest } shouldBe 2
                // protocol: Timers.inactivity-reset
                match.running(seat, priorityAgain) shouldBe listOf(seat to 0)
            }
        }

        test("a coin flip told to everybody asks nobody") {
            match(MatchTimers.Inactivity, deck = "30 Mountain\n30 Mana Crypt").use { match ->
                match.stopTime()
                match.keepAll()
                val told = { seat: Int -> match.greHistory(seat).any { it.prompt.promptId == PromptIds.COIN_FLIP } }
                match.playUntil(play = { _, actions ->
                    actions.firstOrNull { it.actionType == ActionType.Cast }
                }) { seat, prompt ->
                    match.running(seat, prompt) shouldBe listOf(seat to 0)
                    told(1) && told(2)
                }
            }
        }

        test("the next mulligan question does not take over the time of the one just answered") {
            match(MatchTimers.Inactivity).use { match ->
                val time = match.stopTime()
                val coordinator = match.bridge.cutCoordinator
                val (seat, first) = match.awaitGre { it.hasMulliganReq() }
                match.reply(seat, first, redrawHand())
                val (other, second) = match.awaitGre { it.hasMulliganReq() }
                match.reply(other, second, keepHand())
                match.awaitGre(seat) { it.hasMulliganReq() }
                time.addAndGet(10_000)
                val mulligans = match.bridge.mulliganBridge(SeatId(seat))
                synchronized(coordinator.feedLock) {
                    coordinator.clocks.answering(SeatId(seat), keepHand()) {
                        val answered = mulligans.promptSequence
                        mulligans.submitKeep() shouldBe true
                        while (mulligans.pendingPromptAfter(answered) == null) Thread.onSpinWait()
                    }
                }
                val (_, putBack) = match.awaitGre(seat) { it.hasGroupReq() }
                match.running(seat, putBack) shouldBe listOf(seat to 0)
            }
        }

        test("the clock of a player who left stays stopped while Forge closes their request") {
            threeSeats().use { match ->
                val time = match.stopTime()
                match.keepAll()
                val (leaver, _) = match.awaitGre { it.hasActionsAvailableReq() }
                val coordinator = match.bridge.cutCoordinator
                time.addAndGet(5_000)
                match.whileNothingIsCommitted(leaver) {
                    match.concede(leaver)
                    val timers = coordinator.clocks.reading()!!.timers
                    timers.filter { it.runningSinceMs != null }.map { it.id } shouldBe listOf(3)
                    timers.single { it.id == leaver }.usedMs shouldBe 5_000
                }
                val (stays, prompt) = match.awaitGre { it.hasActionsAvailableReq() }
                stays shouldBe 3 - leaver
                match.running(stays, prompt) shouldBe listOf(stays to 0)
            }
        }

        test("a match with clocks has no other answer limit") {
            for ((timer, limited) in listOf(MatchTimers.Off to true, MatchTimers.Inactivity to false)) {
                match(timer, people = setOf(1)).use { match ->
                    withClue(timer) {
                        (match.bridge.promptBridge(SeatId(1)).timeoutMs != null) shouldBe limited
                    }
                }
            }
        }

        for (loser in 1..2) {
            test("seat $loser loses on time, once, when its clock runs out") {
                match(MatchTimers.Inactivity).use { match ->
                    val time = match.stopTime()
                    val clocks = match.bridge.cutCoordinator.clocks
                    match.keepAll()
                    val (_, prompt) =
                        match.playUntil(play = { _, _ -> null }) { seat, prompt ->
                            seat == loser &&
                                prompt.hasActionsAvailableReq()
                        }
                    time.addAndGet(1_019_999)
                    clocks.checkDeadline()
                    match.bridge.cutCoordinator.committedGameOverOutcome() shouldBe null
                    time.addAndGet(1)
                    clocks.checkDeadline()
                    match.reply(loser, prompt, performAction { actionType = ActionType.Pass })
                    match.concede(loser)
                    match.awaitAllCompleted(expectedWinner = 3 - loser)
                    clocks.answering(SeatId(loser), keepHand()) { error("A late answer was handled") }
                    assertSoftly {
                        for (seat in 1..2) {
                            // protocol: Timers.loss-reason
                            match.results(seat).map { it.reason } shouldBe listOf(ResultReason.Timeout_ae0a)
                            match
                                .greHistory(seat)
                                .single { it.hasIntermissionReq() }
                                .intermissionReq.result.reason shouldBe ResultReason.Timeout_ae0a
                            val end = match.greHistory(seat).first { it.gameStateMessage.gameInfo.stage == GameStage.GameOver }
                            end.gameStateMessage.timersList.map { Triple(it.timerId, it.elapsedSec, it.running) } shouldBe
                                listOf(Triple(loser, 1020, false))
                            end.gameStateMessage.annotationsList
                                .flatMap { it.typeList }
                                .shouldBeEmpty()
                        }
                    }
                }
            }
        }

        test("a concession leaves the clock running in the first final state and the second one stops it") {
            match(MatchTimers.Inactivity).use { match ->
                val time = match.stopTime()
                match.keepAll()
                val (seat, _) = match.awaitGre { it.hasActionsAvailableReq() }
                time.addAndGet(5_000)
                match.concede(seat)
                match.awaitAllCompleted(expectedWinner = 3 - seat)
                for (viewer in 1..2) {
                    match
                        .greHistory(viewer)
                        .filter { it.gameStateMessage.gameInfo.stage == GameStage.GameOver }
                        .map { end -> end.gameStateMessage.timersList.map { Triple(it.timerId, it.elapsedSec, it.running) } }
                        .take(2) shouldBe listOf(listOf(Triple(seat, 5, true)), listOf(Triple(seat, 5, false)))
                }
            }
        }

        test("with more than two players only the one whose clock runs out is out") {
            threeSeats().use { match ->
                val time = match.stopTime()
                val coordinator = match.bridge.cutCoordinator
                match.keepAll()
                val (late, _) = match.awaitGre { it.hasActionsAvailableReq() }
                time.addAndGet(1_020_000)
                coordinator.clocks.checkDeadline()
                coordinator.clocks.answering(SeatId(late), keepHand()) { error("A late answer was handled") }
                val (stays, prompt) = match.awaitGre { it.hasActionsAvailableReq() }
                assertSoftly {
                    stays shouldBe 3 - late
                    match.running(stays, prompt) shouldBe listOf(stays to 0)
                    checkNotNull(match.bridge.getPlayer(SeatId(late))).hasLost() shouldBe true
                    coordinator.committedGameOverOutcome() shouldBe null
                }
                time.addAndGet(1_020_000)
                coordinator.clocks.checkDeadline()
                match.awaitAllCompleted(expectedWinner = 3)
                for (seat in 1..2) {
                    match.results(seat).map { it.reason } shouldBe listOf(ResultReason.Timeout_ae0a)
                    match.shouldEndFor(seat, ResultReason.Timeout_ae0a)
                }
            }
        }

        test("one person who runs out of time against two computers loses on time") {
            threeSeats(people = setOf(1)).use { match ->
                val time = match.stopTime()
                match.keepAll()
                match.awaitGre(1) { it.hasActionsAvailableReq() }
                time.addAndGet(1_020_000)
                match.bridge.cutCoordinator.clocks
                    .checkDeadline()
                match.awaitAllCompleted(expectedWinner = 0)
                match.results(1).map { it.reason } shouldBe listOf(ResultReason.Timeout_ae0a)
                match.shouldEndFor(1, ResultReason.Timeout_ae0a)
            }
        }

        test("the last of several players to give up is reported as a concession, also after another ran out of time") {
            threeSeats().use { match ->
                val time = match.stopTime()
                match.keepAll()
                val (late, _) = match.awaitGre { it.hasActionsAvailableReq() }
                time.addAndGet(1_020_000)
                match.bridge.cutCoordinator.clocks
                    .checkDeadline()
                match.awaitGre(3 - late) { it.hasActionsAvailableReq() }
                match.concede(3 - late)
                match.awaitAllCompleted(expectedWinner = 3)
                match.results(late).map { it.reason } shouldBe listOf(ResultReason.Concede)
            }
        }

        for (first in 1..2) {
            test("when seat $first and then the other leave before the first turn, the reason is that of the other") {
                fun reasonAfter(vararg leave: HumanMatchFixture.(Int, AtomicLong) -> Unit) =
                    threeSeats().use { match ->
                        val time = match.stopTime()
                        leave.forEachIndexed { index, how -> match.how(if (index == 0) first else 3 - first, time) }
                        match.awaitAllCompleted(expectedWinner = 3)
                        (1..2).map { seat -> match.results(seat).single().reason }
                    }
                val concession: HumanMatchFixture.(Int, AtomicLong) -> Unit = { seat, _ -> concede(seat) }
                val timeout: HumanMatchFixture.(Int, AtomicLong) -> Unit = { seat, time ->
                    // The opening hands are decided one after the other.
                    val (asked, prompt) = awaitGre { it.hasMulliganReq() }
                    if (asked != seat) {
                        reply(asked, prompt, keepHand())
                        awaitGre(seat) { it.hasMulliganReq() }
                    }
                    time.addAndGet(1_020_000)
                    bridge.cutCoordinator.clocks.checkDeadline()
                }
                reasonAfter(concession, timeout) shouldBe List(2) { ResultReason.Timeout_ae0a }
                reasonAfter(timeout, concession) shouldBe List(2) { ResultReason.Concede }
            }
        }

        test("a game decided by the rules ends with every clock stopped") {
            val goblins = "24 Mountain\n36 Raging Goblin"
            HumanMatchFixture("60 Mountain", goblins, people = setOf(1), timer = MatchTimers.Inactivity).use { match ->
                val time = match.stopTime()
                match.bridge.cutCoordinator.beforePublicationLock = { time.addAndGet(1_000) }
                match.playOn(untilTurn = 60)
                match.results(1).map { it.reason } shouldBe listOf(ResultReason.Game_ae0a)
                val states = match.greHistory(1).filter { it.hasGameStateMessage() }.map { it.gameStateMessage }
                val end = states.indexOfFirst { it.gameInfo.stage == GameStage.GameOver }
                val before = states.take(end).flatMap { it.timersList }
                val shown = states.take(end + 1).flatMap { it.timersList }.associateBy { it.timerId }
                assertSoftly {
                    before.filter { it.timerId == 2 && it.running }.shouldNotBeEmpty()
                    shown.getValue(2).let { it.running to it.elapsedMs } shouldBe (false to 0)
                    shown.getValue(1).running shouldBe false
                }
            }
        }

        test("the clock runs out by itself") {
            match(MatchTimers.Inactivity).use { match ->
                match.keepAll()
                val (seat, prompt) = match.awaitGre { it.hasActionsAvailableReq() }
                val clocks = match.bridge.cutCoordinator.clocks
                clocks.now = { System.nanoTime() / 1_000_000 + 1_019_800 }
                val stale = prompt.toBuilder().setMsgId(prompt.msgId - 1).build()
                match.reply(seat, stale, performAction { actionType = ActionType.Pass })
                match.awaitAllCompleted(expectedWinner = 3 - seat)
                match.results(seat).map { it.reason } shouldBe listOf(ResultReason.Timeout_ae0a)
            }
        }

        test("neither an answer in time nor a slow computer loses, however long the game then takes") {
            match(MatchTimers.Inactivity, people = setOf(1)).use { match ->
                val time = match.stopTime()
                val coordinator = match.bridge.cutCoordinator
                match.keepAll()
                val (_, prompt) = match.awaitGre(1) { it.hasActionsAvailableReq() }
                time.addAndGet(1_019_999)
                val delayed = AtomicReference<ClockReading>()
                coordinator.beforePublicationLock = {
                    if (delayed.get() == null) {
                        time.addAndGet(2_000_000)
                        coordinator.clocks.checkDeadline()
                        delayed.set(coordinator.clocks.reading())
                    }
                }
                match.reply(1, prompt, performAction { actionType = ActionType.Pass })
                match.awaitGre(1) { it.hasActionsAvailableReq() }
                assertSoftly {
                    delayed.get().timers.associate { it.id to it.elapsedMs(delayed.get().atMs) } shouldBe mapOf(1 to 0L, 2 to 1_020_000L)
                    coordinator.committedGameOverOutcome() shouldBe null
                    match.results(1).shouldBeEmpty()
                }
            }
        }

        test("the computer's timer runs only while the player is not asked") {
            match(MatchTimers.Inactivity, people = setOf(1)).use { match ->
                match.stopTime()
                match.play(untilTurn = 3) { seat, prompt ->
                    match
                        .timersAt(seat, prompt)
                        .values
                        .filter { it.running }
                        .map { it.timerId } shouldBe listOf(1)
                }
                val running = match.greHistory(1).flatMap { it.gameStateMessage.timersList }.filter { it.running }
                running.filter { it.timerId == 2 }.shouldNotBeEmpty()
            }
        }

        test("turn clocks: an expired clock leaves the request open for the player's answer") {
            match(MatchTimers.TurnClocks).use { match ->
                val time = match.stopTime()
                val coordinator = match.bridge.cutCoordinator
                match.keepAll()
                val (seat, prompt) = match.awaitGre { it.hasActionsAvailableReq() }
                time.addAndGet(2_000)
                coordinator.clocks.checkDeadline()
                time.addAndGet(200_000)
                coordinator.clocks.checkDeadline()
                val reading = synchronized(coordinator.feedLock) { checkNotNull(coordinator.clocks.reading()) }
                assertSoftly {
                    reading.timers.filter { it.runningSinceMs != null }.map { it.elapsedMs(reading.atMs) } shouldBe
                        listOf(61_000L, 150_000L)
                    coordinator.committedGameOverOutcome() shouldBe null
                    (1..2).flatMap { match.greHistory(it) }.filter { it.hasIntermissionReq() || it.hasEdictalMessage() }.shouldBeEmpty()
                }
                match.reply(seat, prompt, performAction { actionType = ActionType.Pass })
                match.awaitGre { isTableQuestion(it) }.second.msgId shouldBeGreaterThan prompt.msgId
            }
        }

        test("turn clocks: the delay comes first, then the clock of the seat that is asked") {
            match(MatchTimers.TurnClocks).use { match ->
                val time = match.stopTime()
                val clocks = match.bridge.cutCoordinator.clocks
                val started = mutableSetOf<Pair<Int, TimerType>>()
                match.play { seat, prompt ->
                    val running = match.timersAt(seat, prompt).values.filter { it.running }
                    withClue("seat $seat ${prompt.type} msgId=${prompt.msgId}") {
                        assertSoftly {
                            running.map { (it.timerId - 1) / 6 + 1 }.toSet() shouldBe setOf(seat)
                            running.map { it.type }.toSet() shouldBeIn
                                listOf(
                                    // protocol: Timers.delay-first
                                    setOf(TimerType.Delay_a5e2),
                                    setOf(TimerType.Prologue, TimerType.Inactivity_a5e2),
                                    setOf(TimerType.ActivePlayer, TimerType.Inactivity_a5e2),
                                    setOf(TimerType.NonActivePlayer, TimerType.Inactivity_a5e2),
                                )
                        }
                    }
                    started += running.map { seat to it.type }
                    time.addAndGet(2_000)
                    clocks.checkDeadline()
                }
                for (viewer in 1..2) {
                    val sent = match.greHistory(viewer)
                    val restated = sent.filter { it.hasTimerStateMessage() }.map { it.timerStateMessage }
                    val states = sent.filter { it.hasGameStateMessage() }.map { it.gameStateMessage }
                    assertSoftly {
                        // protocol: Timers.delay-expiry
                        restated.map { it.seatId }.toSet() shouldBe setOf(1, 2)
                        for (message in restated) {
                            // protocol: Timers.state-message-seat
                            message.timersList.map { it.timerId } shouldBe (1..6).map { it + (message.seatId - 1) * 6 }
                            val (inactivity, turnClock) =
                                message.timersList.filter { it.running }.partition {
                                    it.type ==
                                        TimerType.Inactivity_a5e2
                                }
                            inactivity.size shouldBe 1
                            turnClock.single().type shouldBeIn listOf(TimerType.ActivePlayer, TimerType.NonActivePlayer)
                            message.timersList.single { it.type == TimerType.Delay_a5e2 }.elapsedMs shouldBe 0
                        }
                        // protocol: Timers.server-behaviors
                        (states.flatMap { it.timersList } + restated.flatMap { it.timersList }).map { it.behavior }.toSet() shouldBe
                            setOf(TimerBehavior.TakeControl, TimerBehavior.Timeout_a3cd, TimerBehavior.StartDelayedTimer)
                        // protocol: Timers.set-turn-clock
                        states.first { it.type == GameStateType.Full }.timersList.map {
                            Triple(
                                it.timerId,
                                it.type,
                                it.durationSec,
                            )
                        } shouldBe
                            listOf(0, 6).flatMap { first ->
                                listOf(
                                    Triple(first + 1, TimerType.Prologue, 120),
                                    Triple(first + 2, TimerType.Epilogue, 145),
                                    Triple(first + 3, TimerType.ActivePlayer, 61),
                                    Triple(first + 4, TimerType.NonActivePlayer, 45),
                                    Triple(first + 5, TimerType.Delay_a5e2, 2),
                                    Triple(first + 6, TimerType.Inactivity_a5e2, 150),
                                )
                            }
                        states
                            .filter { it.hasGameInfo() }
                            .map { Triple(it.gameInfo.maxTimeoutCount, it.gameInfo.maxPipCount, it.gameInfo.timeoutDurationSec) }
                            .toSet() shouldBe setOf(Triple(4, 3, 30))
                        states.flatMap { it.playersList }.map { it.systemSeatNumber to it.timerIdsList.toList() }.toSet() shouldBe
                            setOf(1 to (1..6).toList(), 2 to (7..12).toList())
                    }
                }
                for (seat in 1..2) {
                    started.filter { it.first == seat }.map { it.second } shouldContainAll
                        listOf(TimerType.Prologue, TimerType.Delay_a5e2, TimerType.ActivePlayer)
                }
            }
        }

        test("turn clocks: reconnect keeps the deadline, tells both players once and preserves the request") {
            match(MatchTimers.TurnClocks).use { match ->
                val time = match.stopTime()
                match.keepAll()
                val (asked, _) = match.awaitGre { it.hasActionsAvailableReq() }
                val clocks = match.bridge.cutCoordinator.clocks

                fun reconnect(): GREToClientMessage {
                    match.connect(asked)
                    return match.awaitGre(asked) { it.hasActionsAvailableReq() }.second
                }
                time.addAndGet(1_000)
                match.running(asked, reconnect()) shouldBe listOf((asked - 1) * 6 + 5 to 1_000)
                time.addAndGet(999)
                clocks.checkDeadline()
                match.greHistory(asked).filter { it.hasTimerStateMessage() }.shouldBeEmpty()
                time.addAndGet(1)
                clocks.checkDeadline()
                val told = List(2) { match.awaitGre { it.hasTimerStateMessage() } }
                time.addAndGet(1_000)
                val rebound = reconnect()
                clocks.checkDeadline()
                assertSoftly {
                    told.map { (viewer, _) -> viewer }.toSet() shouldBe setOf(1, 2)
                    told.map { (_, message) -> message.timerStateMessage.seatId }.toSet() shouldBe setOf(asked)
                    match.running(asked, rebound) shouldBe listOf((asked - 1) * 6 + 3 to 1_000, (asked - 1) * 6 + 6 to 1_000)
                    (1..2).map { seat -> match.greHistory(seat).count { it.hasTimerStateMessage() } } shouldBe listOf(1, 1)
                }
                match.reply(asked, rebound, performAction { actionType = ActionType.Pass })
                match.awaitGre { isTableQuestion(it) }.second.msgId shouldBeGreaterThan rebound.msgId
            }
        }

        test("turn clocks: the state that begins a turn shows both players' clocks at their start") {
            match(MatchTimers.TurnClocks).use { match ->
                val time = match.stopTime()
                match.play { _, _ ->
                    time.addAndGet(3_000)
                    match.bridge.cutCoordinator.clocks
                        .checkDeadline()
                }
                val turnClocks = setOf(TimerType.ActivePlayer, TimerType.NonActivePlayer)
                for (viewer in 1..2) {
                    val known = mutableMapOf<Int, TimerInfo>()
                    var resets = 0
                    match.greHistory(viewer).forEach { message ->
                        val moved = known.values.count { it.type in turnClocks && (it.elapsedMs > 0 || it.durationSec !in setOf(61, 45)) }
                        val sent = message.gameStateMessage.timersList + message.timerStateMessage.timersList
                        sent.forEach { known[it.timerId] = it }
                        if (message.gameStateMessage.annotationsList.any { AnnotationType.NewTurnStarted in it.typeList }) {
                            resets += moved
                            withClue("seat $viewer msgId=${message.msgId}") {
                                // protocol: Timers.turn-reset
                                known.values
                                    .filter { it.type in turnClocks }
                                    .map { Triple(it.durationSec, it.elapsedMs, it.running) }
                                    .toSet() shouldBe setOf(Triple(61, 0, false), Triple(45, 0, false))
                            }
                        }
                    }
                    resets shouldBeGreaterThan 3
                    known.values.map { it.timerId }.toSet() shouldBe (1..12).toSet()
                }
            }
        }

        test("turn clocks: a land, an attack and combat add time to the clocks") {
            match(MatchTimers.TurnClocks).use { match ->
                match.stopTime()
                match.play { _, _ -> }
                val durations =
                    match
                        .greHistory(1)
                        .flatMap { it.gameStateMessage.timersList }
                        .groupBy({ it.type }, { it.durationSec })
                        .mapValues { (_, seconds) -> seconds.toSet() }
                assertSoftly {
                    durations.getValue(TimerType.ActivePlayer) shouldContainAll setOf(61, 68, 75)
                    // A land, a creature, attackers against none or one creature, the attack, blockers and damage.
                    durations.getValue(TimerType.ActivePlayer).max() shouldBeGreaterThan 61 + 7 + 20 + 7 + 15
                    durations.getValue(TimerType.NonActivePlayer) shouldContainAll setOf(45, 60)
                }
            }
        }

        test("without clocks the timers never change, and clocks change nothing but the timers") {
            fun messages(timer: MatchTimers) =
                match(timer).use { match ->
                    match.play { _, _ -> }
                    (1..2).associateWith { match.greHistory(it) }
                }

            fun withoutTimers(message: GREToClientMessage) =
                message
                    .toBuilder()
                    .apply {
                        if (hasGameStateMessage()) gameStateMessageBuilder.clearTimers().gameInfoBuilder.clearMatchID()
                        if (hasConnectResp()) clearConnectResp()
                    }.build()

            val off = messages(MatchTimers.Off)
            val on = messages(MatchTimers.Inactivity)
            val fixed = listOf(Triple(1, false, 0), Triple(2, true, 0))
            assertSoftly {
                for (seat in 1..2) {
                    val sent = off.getValue(seat)
                    sent.map { it.gameStateMessage.timersList }.filter { it.isNotEmpty() }.toSet().map { timers ->
                        timers.map { Triple(it.timerId, it.running, it.elapsedMs) }
                    } shouldBe listOf(fixed)
                    sent.filter { it.hasTimerStateMessage() }.shouldBeEmpty()
                    // The last output is still on its way when play stops.
                    val compared = minOf(sent.size, on.getValue(seat).size)
                    compared shouldBeGreaterThan 100
                    on.getValue(seat).take(compared).map(::withoutTimers) shouldBe sent.take(compared).map(::withoutTimers)
                }
            }
        }
    })

private fun match(
    timer: MatchTimers,
    people: Set<Int> = setOf(1, 2),
    deck: String = "24 Mountain\n18 Raging Goblin\n18 Shock",
) = HumanMatchFixture(deck, deck, people = people, timer = timer)

private fun threeSeats(people: Set<Int> = setOf(1, 2)) =
    HumanMatchFixture(
        "1 Ghalta, Primal Hunger\n99 Forest",
        "1 Etali, Primal Storm\n99 Mountain",
        variant = "commander",
        moreDecks = listOf("1 Isamaru, Hound of Konda\n99 Plains"),
        people = people,
        timer = MatchTimers.Inactivity,
    )

/** The running timers [seat] knows when it receives [prompt], with the time they show. */
private fun HumanMatchFixture.running(
    seat: Int,
    prompt: GREToClientMessage,
) = timersAt(seat, prompt).values.filter { it.running }.map { it.timerId to it.elapsedMs }

/** Stops the match clocks; the returned milliseconds move them. */
private fun HumanMatchFixture.stopTime(): AtomicLong {
    val clocks = bridge.cutCoordinator.clocks
    val time = AtomicLong(clocks.now())
    clocks.now = time::get
    return time
}

/** [seat] received the match's end once, with [reason], every clock stopped and no loss annotation. */
private fun HumanMatchFixture.shouldEndFor(
    seat: Int,
    reason: ResultReason,
) {
    val ends = greHistory(seat).filter { it.gameStateMessage.gameInfo.stage == GameStage.GameOver }.map { it.gameStateMessage }
    withClue("seat $seat") {
        assertSoftly {
            greHistory(seat)
                .single { it.hasIntermissionReq() }
                .intermissionReq.result.reason shouldBe reason
            ends.flatMap { it.timersList }.filter { it.running }.shouldBeEmpty()
            ends
                .flatMap { it.annotationsList }
                .flatMap { it.typeList }
                .filter { it == AnnotationType.LossOfGame_af5a }
                .shouldBeEmpty()
        }
    }
}

/** The timers [seat] knows when it receives [prompt]. */
private fun HumanMatchFixture.timersAt(
    seat: Int,
    prompt: GREToClientMessage,
): Map<Int, TimerInfo> =
    greHistory(seat)
        .takeWhile { it.msgId <= prompt.msgId }
        .flatMap { it.gameStateMessage.timersList + it.timerStateMessage.timersList }
        .associateBy { it.timerId }

/** Both people play lands, creatures and one Shock each, and attack with one creature. */
private fun HumanMatchFixture.play(
    untilTurn: Int = 8,
    onQuestion: (Int, GREToClientMessage) -> Unit,
) {
    val shocked = mutableSetOf<Int>()
    var declared = false
    while (turn() < untilTurn) {
        val (seat, prompt) = awaitGre { isTableQuestion(it) || it.hasMulliganReq() }
        onQuestion(seat, prompt)
        val answer =
            when {
                prompt.hasMulliganReq() -> keepHand()
                prompt.hasSelectTargetsReq() ->
                    prompt.selectTargetsReq.targetsList.single().let { group ->
                        if (group.selectedTargets > 0) {
                            submitTargetsReq()
                        } else {
                            selectTargetsResp(listOf(group.targetsList.first { it.targetInstanceId == 3 - seat }.targetInstanceId))
                        }
                    }
                prompt.hasDeclareAttackersReq() ->
                    if (declared) {
                        clientMessage(ClientMessageType.SubmitAttackersReq)
                    } else {
                        val attacker =
                            prompt.declareAttackersReq.qualifiedAttackersList
                                .first()
                                .attackerInstanceId
                        declareAttackersResp(listOf(attacker), damageRecipients = mapOf(attacker to playerDamageRecipient(3 - seat)))
                    }.also { declared = !declared }
                prompt.hasDeclareBlockersReq() -> clientMessage(ClientMessageType.SubmitBlockersReq)
                prompt.hasSelectNReq() -> selectNResp(prompt.selectNReq.idsList.take(prompt.selectNReq.minSel))
                else -> {
                    val actions = prompt.actionsAvailableReq.actionsList
                    val shock = TestCardRegistry.repo.findGrpIdByName("Shock")
                    val action =
                        actions.firstOrNull { it.actionType == ActionType.Play_add3 }
                            ?: actions
                                .filter { it.actionType == ActionType.Cast && it.hasAutoTapSolution() }
                                .firstOrNull { it.grpId != shock || shocked.add(seat) }
                    action?.let(::performAction) ?: performAction { actionType = ActionType.Pass }
                }
            }
        reply(seat, prompt, answer)
    }
}
