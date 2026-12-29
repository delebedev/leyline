package leyline.match

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import leyline.IntegrationTag
import leyline.bridge.bootstrap.GameBootstrap
import leyline.game.mapping.ZoneIds.BATTLEFIELD
import leyline.testkit.TestCardRegistry
import wotc.mtgo.gre.external.messaging.Messages.*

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
        fun openQuestion(question: Question): HumanMatchFixture {
            val match = HumanMatchFixture(question.deck, "60 Forest")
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
