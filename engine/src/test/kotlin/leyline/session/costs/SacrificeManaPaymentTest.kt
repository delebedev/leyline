package leyline.session.costs

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import leyline.testkit.after
import wotc.mtgo.gre.external.messaging.Messages.ActionType

class SacrificeManaPaymentTest :
    SessionTest({
        val prospectorPayments =
            listOf(
                Triple("Goblin Instigator", "", true),
                Triple("Raging Goblin", "", false),
                Triple("Goblin Instigator", ";Mountain", false),
            )
        for ((spellName, land, usesPiker) in prospectorPayments) {
            val sources = if (land.isEmpty()) "Prospector" else "Prospector and Mountain"
            session(
                "automatic payment for $spellName with $sources",
                puzzle = """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanhand=$spellName
                    humanbattlefield=Skirk Prospector;Goblin Piker$land
                    humanlibrary=Plains
                    ailibrary=Mountain
                """,
            ) {
                val spellIid = human.hand.iid(spellName)
                val offer =
                    allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq.actionsList.single {
                        it.instanceId == spellIid && it.actionType == ActionType.Cast
                    }
                val payment = after { submitAction(offer) }
                payment.messages.none { it.hasIllegalRequestMessage() } shouldBe true
                passUntil(maxPasses = 5) { human.isCardInPlay(spellName) } shouldBe true
                human.graveyard.card("Skirk Prospector")
                human.isCardInPlay("Goblin Piker") shouldBe !usesPiker
                if (usesPiker) human.graveyard.card("Goblin Piker")
                if (land.isNotEmpty()) human.battlefield.card("Mountain").isTapped shouldBe true
                human.manaPool.totalMana() shouldBe 0
            }
        }

        // The offer asks under the controller the payment runs under, so each board gets one answer.
        val sharedResources =
            listOf(
                Triple("Gray Ogre", "Phyrexian Altar;Goblin Piker;Goblin Piker;Goblin Piker", true),
                Triple("Gray Ogre", "Phyrexian Altar;Goblin Piker;Goblin Piker", false),
                Triple("Mind Stone", "Springleaf Drum;Springleaf Drum;Memnite;Ornithopter", true),
                Triple("Mind Stone", "Springleaf Drum;Springleaf Drum;Memnite", false),
            )
        for ((spellName, board, payable) in sharedResources) {
            session(
                "$spellName is ${if (payable) "offered and paid" else "not offered"} with $board",
                puzzle = """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanhand=$spellName;Mountain
                    humanbattlefield=$board
                    humanlibrary=Plains
                    ailibrary=Mountain
                """,
            ) {
                val spellIid = human.hand.iid(spellName)
                val offer =
                    allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq.actionsList.singleOrNull {
                        it.instanceId == spellIid && it.actionType == ActionType.Cast
                    }
                (offer != null) shouldBe payable
                if (offer != null) {
                    val payment = after { submitAction(offer) }
                    val resolved = passUntil(maxPasses = 5) { human.isCardInPlay(spellName) }
                    assertSoftly {
                        payment.messages.none { it.hasIllegalRequestMessage() } shouldBe true
                        resolved shouldBe true
                        human.manaPool.totalMana() shouldBe 0
                    }
                }
            }
        }
    })
