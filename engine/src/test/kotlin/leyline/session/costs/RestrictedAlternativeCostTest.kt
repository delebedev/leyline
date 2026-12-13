package leyline.session.costs

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.annotationsOfType
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

/**
 * Security Rhox's alternative cost {R}{G} may be paid only with Treasure mana. The plain Cast pays its
 * printed cost; the alternative is a separate offer, payable only from Treasures.
 */
class RestrictedAlternativeCostTest :
    SessionTest({
        fun board(battlefield: String) =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20

            humanhand=Security Rhox
            humanbattlefield=$battlefield
            humanlibrary=Forest;Forest
            ailibrary=Forest;Forest
            """.trimIndent()

        session("without Treasures the plain Cast pays the printed cost", puzzle = board("Mountain;Mountain;Forest;Forest")) {
            val casts = rhoxCasts()
            assertSoftly {
                // The Treasure-only alternative cannot be paid without Treasures.
                casts.map { it.alternativeGrpId } shouldBe listOf(0)
                casts.single().manaCostList.sumOf { it.count } shouldBe 4
            }

            castSpellByName("Security Rhox").shouldBeTrue()
            passUntilResolved()

            assertSoftly {
                human.battlefield.card("Security Rhox")
                human.getCardsIn(ZoneType.Battlefield).count { it.isTapped } shouldBe 4
            }
        }

        session(
            "with only Treasures the alternative is offered and paid with Treasure mana",
            puzzle = board("T:c_a_treasure_sac;T:c_a_treasure_sac"),
        ) {
            val treasureIids =
                human
                    .getCardsIn(ZoneType.Battlefield)
                    .filter { it.name == "Treasure Token" }
                    .map { human.battlefield.iid(it) }
            val beforeCast = messageSnapshot()
            val alternative = rhoxCasts().single { it.alternativeGrpId != 0 }

            castSpellByName("Security Rhox", alternativeGrpId = alternative.alternativeGrpId).shouldBeTrue()
            passUntilResolved()

            assertSoftly {
                human.battlefield.card("Security Rhox")
                messagesSince(beforeCast).annotationsOfType(AnnotationType.ManaPaid).map { it.affectorId }.sorted() shouldBe
                    treasureIids.sorted()
                human.getCardsIn(ZoneType.Battlefield).none { it.name == "Treasure Token" } shouldBe true
            }
        }

        session(
            "with lands and Treasures both casts are offered and the plain Cast leaves the Treasures",
            puzzle = board("Mountain;Mountain;Forest;Forest;T:c_a_treasure_sac;T:c_a_treasure_sac"),
        ) {
            val casts = rhoxCasts()
            assertSoftly {
                casts shouldHaveSize 2
                casts.single { it.alternativeGrpId == 0 }.manaCostList.sumOf { it.count } shouldBe 4
            }
            castSpellByName("Security Rhox").shouldBeTrue()
            passUntilResolved()

            assertSoftly {
                human.battlefield.card("Security Rhox")
                human.getCardsIn(ZoneType.Battlefield).count { it.name == "Treasure Token" } shouldBe 2
            }
        }
    })

/** The active Cast offers for Security Rhox in the latest action window. */
private fun MatchFlowHarness.rhoxCasts(): List<Action> {
    val iid = human.hand.iid("Security Rhox")
    return allMessages
        .last { it.hasActionsAvailableReq() }
        .actionsAvailableReq
        .actionsList
        .filter { it.actionType == ActionType.Cast && it.instanceId == iid }
}
