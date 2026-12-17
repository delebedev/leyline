package leyline.mechanics.emerge

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.game.data.KeywordAbilityIds
import leyline.testkit.SessionTest
import leyline.testkit.after
import leyline.testkit.beInGraveyardOf
import leyline.testkit.beOnBattlefieldOf
import wotc.mtgo.gre.external.messaging.Messages.ActionType

/**
 * Crabomination ({4}{B}{B}, emerge {5}{B}{B} from an artifact) with Gilded Lotus, Millstone and two
 * Mountains: sacrificing the Lotus leaves {B}{B} with no black source, but sacrificing Millstone
 * leaves {3}{B}{B}, which the Lotus and the Mountains pay.
 */
class EmergeSacrificeChoiceTest :
    SessionTest({
        session(
            "Crabomination's emerge is offered and paid by sacrificing Millstone",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Crabomination
                humanbattlefield=Gilded Lotus;Millstone;Mountain;Mountain
                humanlibrary=Swamp;Swamp;Swamp
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val crabGrpId = bridge.cardRepository.findGrpIdByName("Crabomination")!!
            val emergeGrpId = bridge.cardRepository.findKeywordAbilityGrpId(crabGrpId, KeywordAbilityIds.EMERGE)!!
            val crabIid = human.hand.iid("Crabomination")
            allMessages
                .last { it.hasActionsAvailableReq() }
                .actionsAvailableReq.actionsList
                .filter { it.actionType == ActionType.Cast && it.instanceId == crabIid }
                .count { it.alternativeGrpId == emergeGrpId } shouldBe 1

            val payCosts = after { castSpellByName("Crabomination", alternativeGrpId = emergeGrpId).shouldBeTrue() }.expectOnePayCostsReq()
            payCosts.effectCostReq.costSelection.idsList shouldContainAll listOf(human.battlefield.iid("Millstone"))
            respondToEffectCost(listOf(human.battlefield.iid("Millstone")))
            passUntilResolved(maxPasses = 8)

            assertSoftly {
                "Crabomination" should beOnBattlefieldOf(human)
                "Gilded Lotus" should beOnBattlefieldOf(human)
                "Millstone" should beInGraveyardOf(human)
            }
        }
    })
