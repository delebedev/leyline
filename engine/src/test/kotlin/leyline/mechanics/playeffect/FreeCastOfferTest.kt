package leyline.mechanics.playeffect

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import leyline.game.mapping.PromptIds
import leyline.testkit.SessionTest
import leyline.testkit.battlefield
import leyline.testkit.hand
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AllowCancel

private val PUZZLE =
    """
    [metadata]
    Name:Kari Zev's Expertise free cast
    Goal:Survive
    Turns:5
    Difficulty:Easy
    Description:Kari Zev's Expertise lets the player cast Shock from hand without paying its mana cost.

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanhand=Kari Zev's Expertise;Shock
    humanbattlefield=Mountain;Mountain;Mountain
    humanlibrary=Mountain;Mountain;Mountain;Mountain
    aibattlefield=Grizzly Bears
    ailibrary=Forest;Forest;Forest;Forest
    """.trimIndent()

private val ARCANIST_PUZZLE =
    """
    [metadata]
    Name:Dreadhorde Arcanist free cast
    Goal:Survive
    Turns:5
    Difficulty:Easy
    Description:Dreadhorde Arcanist attacks and offers Shock from the graveyard.

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanbattlefield=Dreadhorde Arcanist;Mountain
    humangraveyard=Shock
    humanlibrary=Mountain;Mountain;Mountain;Mountain
    ailibrary=Forest;Forest;Forest;Forest
    """.trimIndent()

private fun leyline.testkit.MatchFlowHarness.pendingFreeCastOffer() =
    allMessages.lastOrNull {
        it.hasActionsAvailableReq() &&
            it.actionsAvailableReq.actionsList.any { action -> action.alternativeGrpId == 149 }
    }

/** A play effect's cast without paying its mana cost is offered as a cast and a pass, as cascade's is (#1503). */
class FreeCastOfferTest :
    SessionTest({

        listOf(true, false).forEach { cast ->
            session(
                "Kari Zev's Expertise offers Shock from hand as a free cast; ${if (cast) "casting" else "passing"} it",
                forgeCatalog = true,
                puzzle = PUZZLE,
            ) {
                holdNextOptionalAction()
                castSpellByName("Kari Zev's Expertise") shouldBe true
                selectTargets(listOf(ai.battlefield.iid("Grizzly Bears")))
                passUntil(maxPasses = 8) {
                    allMessages.any { it.hasActionsAvailableReq() && it.prompt.promptId == PromptIds.FREE_CAST_FROM_REVEAL }
                } shouldBe
                    true
                val offer = allMessages.last { it.hasActionsAvailableReq() && it.prompt.promptId == PromptIds.FREE_CAST_FROM_REVEAL }
                val actions = offer.actionsAvailableReq.actionsList
                val expertise =
                    bridge.instanceId(
                        bridge
                            .getGame()!!
                            .stack
                            .single()
                            .sourceCard,
                    )
                val shock = human.hand.card("Shock")
                assertSoftly {
                    allMessages.none { it.hasOptionalActionMessage() } shouldBe true
                    offer.allowCancel shouldBe AllowCancel.No_a526
                    actions.map { it.actionType } shouldBe listOf(ActionType.Cast, ActionType.Pass)
                    actions.first().instanceId shouldBe bridge.instanceId(shock)
                    actions.first().alternativeGrpId shouldBe 149
                    actions.first().sourceId shouldBe expertise
                    actions.first().alternativeSourceZcid shouldBe expertise
                    offer.prompt.parametersList.map { it.numberValue } shouldBe listOf(expertise)
                }
                submitAction(actions.first { it.actionType == if (cast) ActionType.Cast else ActionType.Pass })
                if (cast) selectTargets(listOf(human.battlefield.iid("Grizzly Bears")))
                passUntil(maxPasses = 12) { bridge.getGame()!!.stack.isEmpty } shouldBe true
                assertSoftly {
                    human.getZone(forge.game.zone.ZoneType.Hand).cards.any { it.name == "Shock" } shouldBe !cast
                    ai.getZone(forge.game.zone.ZoneType.Graveyard).cards.map { it.name } shouldBe
                        if (cast) listOf("Grizzly Bears") else emptyList()
                    isGameOver() shouldBe false
                }
            }
        }

        session(
            "Dreadhorde Arcanist's free cast names its attack trigger, whose prompt the offer carries",
            puzzle = ARCANIST_PUZZLE,
        ) {
            holdNextOptionalAction()
            passUntil(maxPasses = 20) { phase() == "COMBAT_DECLARE_ATTACKERS" } shouldBe true
            declareAttackers(listOf(human.battlefield.iid("Dreadhorde Arcanist")))
            passUntil(maxPasses = 8) {
                allMessages.last().hasSelectTargetsReq() ||
                    allMessages.last().hasActionsAvailableReq() &&
                    allMessages.last().prompt.promptId != PromptIds.PASS_PRIORITY
            }
            if (allMessages.last().hasSelectTargetsReq()) {
                selectTargets(
                    listOf(bridge.instanceId(human.getZone(forge.game.zone.ZoneType.Graveyard).cards.single())),
                )
            }
            passUntil(maxPasses = 8) { pendingFreeCastOffer() != null } shouldBe true
            val offer = pendingFreeCastOffer()!!
            val cast = offer.actionsAvailableReq.actionsList.first()
            // The catalog gives the trigger its second row; the client's row for it is keyed in PromptIds.
            val trigger =
                bridge.cardRepository
                    .findByGrpId(
                        bridge.cardRepository.findGrpIdByName("Dreadhorde Arcanist")!!,
                    )!!
                    .abilityIds[1]
                    .first
            assertSoftly {
                cast.actionType shouldBe ActionType.Cast
                cast.abilityGrpId shouldBe trigger
                cast.alternativeGrpId shouldBe 149
                offer.prompt.promptId shouldBe PromptIds.freeCastOffer(cast.abilityGrpId)
                PromptIds.freeCastOffer(133064) shouldBe 7445
            }
        }
    })
