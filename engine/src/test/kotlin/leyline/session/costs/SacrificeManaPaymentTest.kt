package leyline.session.costs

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
    })
