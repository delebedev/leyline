package leyline.match

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import leyline.IntegrationTag
import leyline.bridge.bootstrap.GameBootstrap
import leyline.config.MatchTimers
import leyline.testkit.TestCardRegistry
import leyline.testkit.clientMessage
import leyline.testkit.declareAttackersResp
import leyline.testkit.performAction
import leyline.testkit.playerDamageRecipient
import leyline.testkit.selectNResp
import leyline.testkit.selectTargetsResp
import leyline.testkit.submitTargetsReq
import wotc.mtgo.gre.external.messaging.Messages.*
import java.util.concurrent.atomic.AtomicLong

class MatchTimersFlowTest :
    FunSpec({
        tags(IntegrationTag)

        beforeSpec {
            GameBootstrap.initializeCardDatabase(quiet = true)
            TestCardRegistry.ensureRegistered()
        }

        val deck = "24 Mountain\n18 Raging Goblin\n18 Shock"

        fun match(
            timer: MatchTimers,
            people: Set<Int> = setOf(1, 2),
        ) = HumanMatchFixture(deck, deck, people = people, timer = timer)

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

/** Stops the match clocks; the returned milliseconds move them. */
private fun HumanMatchFixture.stopTime(): AtomicLong {
    val clocks = bridge.cutCoordinator.clocks
    val time = AtomicLong(clocks.now())
    clocks.now = time::get
    return time
}

/** The timers [seat] knows when it receives [prompt]. */
private fun HumanMatchFixture.timersAt(
    seat: Int,
    prompt: GREToClientMessage,
): Map<Int, TimerInfo> =
    greHistory(seat)
        .takeWhile { it.msgId <= prompt.msgId }
        .flatMap { it.gameStateMessage.timersList }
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
