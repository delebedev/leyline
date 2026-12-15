package leyline.session.costs

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import leyline.testkit.after
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

class FirstArtifactActivationDiscountTest :
    SessionTest({
        for (lastLand in listOf("Darksteel Citadel", "Swamp")) {
            session(
                "Repurposing Bay after casting Tezzeret with $lastLand",
                puzzle = """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanbattlefield=Swamp;Repurposing Bay;Island;$lastLand;Ornithopter;Island
                    humanhand=Tezzeret, Betrayer of Flesh
                    humanlibrary=Springleaf Drum;Plains
                    ailibrary=Mountain;Mountain
                """,
            ) {
                val tezzeret = "Tezzeret, Betrayer of Flesh"
                resolveSpell(tezzeret) shouldBe true
                assertSoftly {
                    human.isCardInPlay(tezzeret) shouldBe true
                    human.getCardsIn(ZoneType.Battlefield).count { it.isTapped } shouldBe 4
                    human.manaPool.totalMana() shouldBe 0
                }

                val bay = human.battlefield.card("Repurposing Bay")
                val bayIid = human.battlefield.iid(bay.name)
                val menu = allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq
                val active = menu.actionsList.filter { it.instanceId == bayIid && it.actionType == ActionType.Activate_add3 }
                if (lastLand == "Darksteel Citadel") {
                    active.size shouldBe 0
                    val inactive = menu.inactiveActionsList.single { it.instanceId == bayIid && it.actionType == ActionType.Activate_add3 }
                    inactive.hasAutoTapSolution() shouldBe false
                    inactive.manaCostList.single().apply {
                        colorList shouldBe listOf(ManaColor.Generic)
                        count shouldBe 2
                    }
                    bay.isTapped shouldBe false
                } else {
                    val offer = active.single()
                    offer.manaCostCount shouldBe 0
                    offer.hasAutoTapSolution() shouldBe false
                    after { submitAction(offer) }.expectOnePayCostsReq()
                    cancelAction()
                    bay.isTapped shouldBe false
                    val retry =
                        allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq.actionsList.single {
                            it.instanceId == bayIid && it.actionType == ActionType.Activate_add3
                        }
                    retry.manaCostCount shouldBe 0
                    after { submitAction(retry) }.expectOnePayCostsReq()
                    respondToEffectCost(listOf(human.battlefield.iid("Ornithopter")))
                    passUntil(maxPasses = 5) { allMessages.any { it.hasSearchReq() } } shouldBe true
                    respondToSearch(listOf(human.library.iid("Springleaf Drum")))
                    passUntil(maxPasses = 5) { human.isCardInPlay("Springleaf Drum") } shouldBe true
                    human.graveyard.card("Ornithopter")
                    bay.isTapped shouldBe true
                }
            }
        }

        for (lastLand in listOf("Darksteel Citadel", "Swamp")) {
            session(
                "Clue with Forensic Gadgeteer after casting Deduce with $lastLand on the opponent's end step",
                fullControl = true,
                puzzle = """
                    ActivePlayer=AI
                    ActivePhase=End of Turn
                    HumanLife=20
                    AILife=20
                    humanbattlefield=Tezzeret, Betrayer of Flesh|Counters:LOYALTY=4;Forensic Gadgeteer;Island;$lastLand
                    humanhand=Deduce
                    humanlibrary=Plains;Forest;Mountain
                    ailibrary=Mountain;Mountain
                """,
            ) {
                resolveSpell("Deduce") shouldBe true
                assertSoftly {
                    phase() shouldBe "END_OF_TURN"
                    human.battlefield.card(lastLand).isTapped shouldBe true
                    human.battlefield.card("Island").isTapped shouldBe true
                    human.manaPool.totalMana() shouldBe 0
                }

                val clueIid = human.battlefield.iid("Clue Token")
                val menu = allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq
                val active = menu.actionsList.filter { it.instanceId == clueIid && it.actionType == ActionType.Activate_add3 }
                if (lastLand == "Darksteel Citadel") {
                    active.size shouldBe 0
                    val inactive = menu.inactiveActionsList.single { it.instanceId == clueIid && it.actionType == ActionType.Activate_add3 }
                    inactive.hasAutoTapSolution() shouldBe false
                    inactive.manaCostList.single().apply {
                        colorList shouldBe listOf(ManaColor.Generic)
                        count shouldBe 1
                    }
                } else {
                    val offer = active.single()
                    offer.manaCostCount shouldBe 0
                    offer.hasAutoTapSolution() shouldBe false
                    submitAction(offer)
                    passUntil(maxPasses = 5) { human.getCardsIn(ZoneType.Hand).any { it.name == "Forest" } } shouldBe true
                    human.isCardInPlay("Clue Token") shouldBe false
                }
            }
        }
    })
