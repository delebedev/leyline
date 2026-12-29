package leyline.match

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import leyline.IntegrationTag
import leyline.bridge.bootstrap.GameBootstrap
import leyline.bridge.types.SeatId
import leyline.config.MatchTimers
import leyline.game.mapping.ZoneIds.BATTLEFIELD
import leyline.testkit.TestCardRegistry
import leyline.testkit.clientMessage
import leyline.testkit.performAction
import wotc.mtgo.gre.external.messaging.Messages.*
import wotc.mtgo.gre.external.messaging.Messages.Target
import java.util.concurrent.TimeUnit

/** Returns once [thread] waits for a lock that somebody else holds. */
private fun awaitBlocked(thread: Thread) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    while (thread.state != Thread.State.BLOCKED) {
        check(System.nanoTime() < deadline) { "The concession did not wait: ${thread.state}" }
        Thread.onSpinWait()
    }
}

/** Between two people a concession ends the match for both, whatever question is open. */
class ConcedeDuringPaymentTest :
    FunSpec({
        tags(IntegrationTag)

        beforeSpec {
            GameBootstrap.initializeCardDatabase(quiet = true)
            TestCardRegistry.ensureRegistered()
        }

        class Question(
            val name: String,
            val deck: String,
            /** What seat 1 has in play before it casts [spell]. */
            val board: Map<String, Int>,
            val spell: String,
            val asks: (GREToClientMessage) -> Boolean,
        )

        val payments =
            listOf(
                Question(
                    "a cost at upkeep",
                    "30 Mountain\n30 Pact of the Titan",
                    mapOf("Mountain" to 5),
                    "Pact of the Titan",
                ) { it.hasPayCostsReq() },
                Question(
                    "a convoke payment",
                    "25 Plains\n15 Memnite\n20 Venerated Loxodon",
                    mapOf("Plains" to 5, "Memnite" to 1),
                    "Venerated Loxodon",
                ) { it.hasPayCostsReq() },
            )
        val otherQuestion =
            Question("targets", "30 Mountain\n30 Lightning Bolt", mapOf("Mountain" to 1), "Lightning Bolt") { it.hasSelectTargetsReq() }

        /** Seat 1 builds the board, casts the spell and leaves the question open. */
        fun openQuestion(
            question: Question,
            timer: MatchTimers = MatchTimers.Off,
        ): HumanMatchFixture {
            val match = HumanMatchFixture(question.deck, "60 Forest", timer = timer)
            match.keepAll()

            fun grpId(card: String) = checkNotNull(TestCardRegistry.repo.findGrpIdByName(card))

            fun inPlay(card: String) = match.inZone(1, grpId(card), BATTLEFIELD).size
            var cast = false
            match.playUntil(
                play = { seat, actions ->
                    val ready = question.board.all { (card, count) -> inPlay(card) >= count }

                    fun castOf(card: String) = actions.firstOrNull { it.actionType == ActionType.Cast && it.grpId == grpId(card) }
                    when {
                        seat != 1 || cast -> null
                        ready -> castOf(question.spell)?.also { cast = true }
                        else ->
                            actions.firstOrNull { it.actionType == ActionType.Play_add3 }
                                ?: question.board.keys
                                    .filter { inPlay(it) < question.board.getValue(it) }
                                    .firstNotNullOfOrNull(::castOf)
                    }
                },
                stop = { seat, prompt -> seat == 1 && cast && question.asks(prompt) },
            )
            return match
        }

        for (question in payments + otherQuestion) {
            for (loser in 1..2) {
                test("seat $loser concedes while seat 1 is asked for ${question.name}, and both get the one result") {
                    openQuestion(question).use { match ->
                        match.concede(loser)
                        match.awaitAllCompleted(expectedWinner = 3 - loser)
                        assertSoftly {
                            for (seat in 1..2) {
                                match.results(seat).map { it.reason to it.winningTeamId } shouldBe
                                    listOf(ResultReason.Concede to 3 - loser)
                            }
                            match.result.get().winningTeam shouldBe 3 - loser
                        }
                    }
                }
            }
        }

        test("a concession that crosses the other player's payment answer waits for it, and both get the one result") {
            openQuestion(payments.last()).use { match ->
                val memnite = checkNotNull(TestCardRegistry.repo.findGrpIdByName("Memnite"))
                val creature = match.inZone(1, memnite, BATTLEFIELD).first()
                val request = match.greHistory(1).last { it.hasPayCostsReq() }
                val concession = Thread { match.concede(2) }
                // The engine has the answer and seat 1's thread waits for its reply.
                match.bridge.cutCoordinator
                    .promptRuntimes(SeatId(1))
                    .manaSourcePayments
                    .beforeDeliveryRelease = {
                    concession.start()
                    awaitBlocked(concession)
                }
                match.reply(
                    1,
                    request,
                    performAction {
                        actionType = ActionType.MakePayment
                        instanceId = creature
                    },
                )
                concession.join(5_000)
                match.awaitAllCompleted(expectedWinner = 1)
                for (seat in 1..2) match.results(seat).size shouldBe 1
            }
        }

        /**
         * Seat 1 answers [question] in part, and its time runs out while it is being asked for the rest.
         * Returns every result each seat received.
         */
        fun runOutOfTimeOnTheNextRequest(
            question: Question,
            answer: (HumanMatchFixture) -> ClientToGREMessage,
        ): List<List<ResultReason>> =
            openQuestion(question, MatchTimers.Inactivity).use { match ->
                val clocks = match.bridge.cutCoordinator.clocks
                match.onDelivery = { seat, message ->
                    if (seat == 1 && message.greToClientEvent.greToClientMessagesList.any(question.asks)) {
                        match.onDelivery = null
                        val now = clocks.now
                        clocks.now = { now() + TimeUnit.HOURS.toMillis(1) }
                        Thread(clocks::checkDeadline).apply { start() }.join()
                    }
                }
                val request = match.greHistory(1).last(question.asks)
                val answering = Thread { match.reply(1, request, answer(match)) }.apply { start() }
                try {
                    match.awaitAllCompleted(expectedWinner = 2)
                    answering.join(5_000)
                    answering.isAlive shouldBe false
                } finally {
                    // An answer stuck in the engine would keep the match from closing.
                    answering.interrupt()
                }
                match.bridge.cutCoordinator.failure() shouldBe null
                (1..2).map { seat -> match.results(seat).map { it.reason } }
            }

        test("a player whose time runs out between two convoke choices loses, and both get the one result") {
            val results =
                runOutOfTimeOnTheNextRequest(payments.last()) { match ->
                    val memnite = checkNotNull(TestCardRegistry.repo.findGrpIdByName("Memnite"))
                    performAction {
                        actionType = ActionType.MakePayment
                        instanceId = match.inZone(1, memnite, BATTLEFIELD).first()
                    }
                }
            results shouldBe List(2) { listOf(ResultReason.Timeout_ae0a) }
        }

        test("a player whose time runs out between choosing and confirming a target loses, and both get the one result") {
            val results =
                runOutOfTimeOnTheNextRequest(otherQuestion) { match ->
                    val group =
                        match
                            .greHistory(1)
                            .last(otherQuestion.asks)
                            .selectTargetsReq.targetsList
                            .first()
                    clientMessage(ClientMessageType.SelectTargetsResp_097b) {
                        selectTargetsResp =
                            SelectTargetsResp
                                .newBuilder()
                                .setTarget(
                                    TargetSelection
                                        .newBuilder()
                                        .setTargetIdx(group.targetIdx)
                                        .addTargets(
                                            Target
                                                .newBuilder()
                                                .setTargetInstanceId(group.targetsList.first().targetInstanceId)
                                                .setLegalAction(SelectAction.Select_a1ad),
                                        ),
                                ).build()
                    }
                }
            results shouldBe List(2) { listOf(ResultReason.Timeout_ae0a) }
        }

        test("a result that cannot be published after the planned stop still ends the match") {
            openQuestion(payments.first()).use { match ->
                val broken = IllegalStateException("result")
                val output = match.bridge.cutCoordinator
                output.gameOver.beforeMaterialization = { throw broken }
                match.concede(2)
                assertSoftly {
                    output.failure()?.cause shouldBe broken
                    match.completedOutcomes() shouldBe emptyMap()
                    match.result.isCompletedExceptionally shouldBe true
                }
            }
        }

        test("a guest who was away when the host conceded during a payment still gets the result") {
            openQuestion(payments.first()).use { match ->
                match.detachGuest()
                match.concede(1)
                match.connect(2)
                match.awaitAllCompleted(expectedWinner = 2)
                match.results(2).size shouldBe 1
            }
        }
    })
