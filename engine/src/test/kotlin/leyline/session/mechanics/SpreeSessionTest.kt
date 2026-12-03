package leyline.session.mechanics

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType

private fun threeStepsAhead(islands: Int) =
    """
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20
    humanhand=Three Steps Ahead
    humanbattlefield=${List(islands) { "Island" }.joinToString(";")}
    humanlibrary=Island;Island;Island
    ailibrary=Forest;Forest
    """.trimIndent()

/** Spree spells (CR 702.172a): at least one mode is chosen, and its cost is added to the spell's mana cost. */
class SpreeSessionTest :
    SessionTest({
        session(
            "a spree spell is not offered when no mode's additional cost can be paid",
            puzzle = threeStepsAhead(islands = 1),
            fullControl = true,
        ) {
            offersCast("Three Steps Ahead") shouldBe false
        }

        session(
            "a spree spell is offered when a mode's additional cost can be paid",
            puzzle = threeStepsAhead(islands = 3),
        ) {
            offersCast("Three Steps Ahead") shouldBe true
            check(castSpellByName("Three Steps Ahead"))
            val modes =
                allMessages
                    .last { it.hasCastingTimeOptionsReq() }
                    .castingTimeOptionsReq
                    .getCastingTimeOptionReq(0)
                    .modalReq
                    .modalOptionsList
            respondModalChoice(listOf(modes.single().grpId))
            assertSoftly {
                allMessages.none { it.type == GREMessageType.IllegalRequest } shouldBe true
                game().stack.map { it.spellAbility.hostCard.name } shouldBe listOf("Three Steps Ahead")
            }
        }
    })

private fun MatchFlowHarness.offersCast(cardName: String): Boolean {
    val iid =
        human
            .getZone(ZoneType.Hand)
            .cards
            .first { it.name == cardName }
            .let(bridge::instanceId)
    return allMessages
        .last { it.hasActionsAvailableReq() }
        .actionsAvailableReq
        .actionsList
        .any { it.actionType == ActionType.Cast && it.instanceId == iid }
}
