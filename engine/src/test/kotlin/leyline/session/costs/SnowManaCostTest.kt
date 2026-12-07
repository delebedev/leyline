package leyline.session.costs

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import leyline.bridge.ActionAvailability
import leyline.bridge.Affordability
import leyline.bridge.getNonManaActivatedAbilities
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import wotc.mtgo.gre.external.messaging.Messages.ActionType

/** A {S} symbol can be paid only with mana from a snow source. */
class SnowManaCostTest :
    SessionTest({
        fun board(battlefield: String) =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20

            humanbattlefield=Icehide Troll;$battlefield
            humanlibrary=Forest;Forest
            ailibrary=Forest;Forest
            """.trimIndent()

        session("a snow cost is not offered without a snow source", puzzle = board("Forest;Forest;Island")) {
            val troll = human.battlefield.card("Icehide Troll")
            assertSoftly {
                getNonManaActivatedAbilities(troll, human).map { ActionAvailability.affordability(it, human) } shouldBe
                    listOf(Affordability.Unaffordable)
                offersActivate("Icehide Troll") shouldBe false
            }
        }

        session("snow lands pay a snow cost and the ability resolves", puzzle = board("Snow-Covered Forest;Snow-Covered Forest")) {
            offersActivate("Icehide Troll") shouldBe true
            activateAbility("Icehide Troll").shouldBeTrue()
            passUntilResolved()

            // The ability taps the Troll as it resolves; its pump ends with the turn the harness passes to.
            assertSoftly {
                game().stackZone.size() shouldBe 0
                human.battlefield.card("Icehide Troll").isTapped shouldBe true
                human.getCardsIn(ZoneType.Battlefield).filter { it.name == "Snow-Covered Forest" }.all { it.isTapped } shouldBe true
            }
        }
    })

private fun MatchFlowHarness.offersActivate(cardName: String): Boolean {
    val iid = human.battlefield.iid(cardName)
    // With nothing to offer, no action window may have been published yet.
    return allMessages
        .lastOrNull { it.hasActionsAvailableReq() }
        ?.actionsAvailableReq
        ?.actionsList
        .orEmpty()
        .any { it.actionType == ActionType.Activate_add3 && it.instanceId == iid }
}
