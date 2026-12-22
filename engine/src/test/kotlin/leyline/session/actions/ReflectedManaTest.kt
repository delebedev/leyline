package leyline.session.actions

import forge.card.MagicColor
import forge.game.phase.PhaseType
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.game.codes.DetailKeys
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.after
import leyline.testkit.annotationsOfType
import leyline.testkit.detailInt
import leyline.testkit.hasCard
import leyline.testkit.shouldHaveNoLostPlays
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

class ReflectedManaTest :
    SessionTest({
        val pit = "Pit of Offerings"
        val chrome = "Chrome Mox"
        val amber = "Mox Amber"
        val exiled = "Ghor-Clan Rampager"
        val spell = "Llanowar Elves"
        val green = ManaColor.Green_afc9
        val red = ManaColor.Red_afc9
        val start =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanlibrary=Plains;Plains;Plains
            ailibrary=Mountain;Mountain;Mountain
            """.trimIndent()

        session(
            "Pit of Offerings offers mana of the exiled card's colors after untapping and pays for a spell",
            fullControl = true,
            turns = 4,
            puzzle = "$start\nhumanhand=$pit;$spell\naigraveyard=$exiled",
        ) {
            check(playLand(pit))
            human.battlefield.card(pit).isTapped shouldBe true
            check(passUntil { pendingPrompt()?.hasSelectTargetsReq() == true })
            selectTargets(listOf(ai.graveyard.iid(exiled)))
            check(passUntil { ai.hasCard(exiled, ZoneType.Exile) })
            ai.exile.card(exiled).exiledWith shouldBe human.battlefield.card(pit)
            passUntilTurn(3)
            check(passUntil { game().phaseHandler.phase == PhaseType.MAIN1 })
            turn() shouldBe 3
            human.battlefield.card(pit).isTapped shouldBe false
            spendReflectedGreen(pit, spell, listOf(green, red))
            human.hasCard(spell, ZoneType.Battlefield) shouldBe true
        }

        session(
            "Chrome Mox offers mana of the imprinted card's colors and pays for a spell",
            fullControl = true,
            puzzle = "$start\nhumanhand=$chrome;$exiled;$spell",
        ) {
            holdNextOptionalAction()
            check(castSpellByName(chrome))
            check(passUntil { allMessages.any { it.hasOptionalActionMessage() } })
            respondToOptionalAction(accept = true)
            check(passUntil { pendingPrompt()?.hasSelectNReq() == true })
            respondToSelectN(listOf(human.hand.iid(exiled)))
            passUntilResolved()
            val imprinted = human.battlefield.card(chrome).imprintedCards
            imprinted.toList() shouldBe listOf(human.exile.card(exiled))
            spendReflectedGreen(chrome, spell, listOf(green, red))
            human.hasCard(spell, ZoneType.Battlefield) shouldBe true
        }

        session(
            "Mox Amber offers the color of a legendary creature and pays for a spell",
            fullControl = true,
            puzzle = "$start\nhumanbattlefield=$amber;Fynn, the Fangbearer\nhumanhand=$spell",
        ) {
            spendReflectedGreen(amber, spell, listOf(green))
            human.hasCard(spell, ZoneType.Battlefield) shouldBe true
        }

        session(
            "a spell whose only mana source reflects no lands is not offered",
            fullControl = true,
            puzzle = "$start\nhumanbattlefield=Exotic Orchard\nhumanhand=Savannah Lions",
        ) {
            val offers = allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq.actionsList
            assertSoftly {
                human.hasCard("Savannah Lions", ZoneType.Hand) shouldBe true
                offers.filter { it.instanceId == human.hand.iid("Savannah Lions") }.shouldBeEmpty()
                accumulator.objects.getValue(human.battlefield.iid("Exotic Orchard")).isTapped shouldBe false
            }
        }

        session(
            "a source with no colors to reflect can tap without making mana",
            fullControl = true,
            offerDiff = true,
            puzzle = "$start\nhumanbattlefield=$pit;$chrome;$amber\nhumanhand=$spell",
        ) {
            val pitId = human.battlefield.iid(pit)
            val pitOffers = manaOffers(pit)
            val colorless = pitOffers.single { it.manaPaymentOptionsCount != 0 }
            val empty = pitOffers.single { it.manaPaymentOptionsCount == 0 }
            assertSoftly {
                colorless.abilityGrpId shouldNotBe empty.abilityGrpId
                val payment = colorless.manaPaymentOptionsList.single()
                payment.manaList.single().color shouldBe ManaColor.Colorless_afc9
                bridge.offerDiffDiagnostics.snapshot().shouldHaveNoLostPlays()
            }

            for (source in listOf(pit, chrome, amber)) {
                val sourceId = human.battlefield.iid(source)
                val offer = manaOffers(source).single { it.manaPaymentOptionsCount == 0 }
                val card = human.battlefield.card(source)
                card.isTapped shouldBe false
                val messages = after { submitAction(offer) }.messages
                val activation =
                    messages.annotationsOfType(AnnotationType.UserActionTaken).single {
                        it.detailInt(DetailKeys.ACTION_TYPE) == ActionType.ActivateMana.number
                    }
                val tap =
                    messages.annotationsOfType(AnnotationType.TappedUntappedPermanent).single {
                        sourceId in it.affectedIdsList
                    }
                assertSoftly {
                    offer.abilityGrpId shouldNotBe 0
                    offer.isBatchable shouldBe false
                    offer.manaSelectionsCount shouldBe 0
                    offer.hasAutoTapSolution() shouldBe false
                    card.isTapped shouldBe true
                    human.manaPool.totalMana() shouldBe 0
                    activation.detailInt(DetailKeys.ABILITY_GRP_ID) shouldBe offer.abilityGrpId
                    tap.affectorId shouldBe activation.affectedIdsList.single()
                    tap.detailInt(DetailKeys.TAPPED) shouldBe 1
                    messages.annotationsOfType(AnnotationType.ManaPaid).shouldBeEmpty()
                }
            }

            val offers = allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq.actionsList
            assertSoftly {
                offers.none { it.actionType == ActionType.Cast && it.instanceId == human.hand.iid(spell) } shouldBe true
                offers.none { it.actionType == ActionType.ActivateMana && it.instanceId == pitId } shouldBe true
            }
        }
    })

private fun MatchFlowHarness.spendReflectedGreen(
    source: String,
    spell: String,
    expectedColors: List<ManaColor>,
) {
    val sourceId = human.battlefield.iid(source)
    val green = ManaColor.Green_afc9
    val reflected =
        manaOffers(source).withIndex().single { (_, action) ->
            action.manaPaymentOptionsList.any { it.manaList.single().color == green }
        }
    assertSoftly {
        reflected.value.manaPaymentOptionsList.map { it.manaList.single().color } shouldContainExactlyInAnyOrder expectedColors
        val selection = reflected.value.manaSelectionsList.single()
        selection.optionsList.map { it.selectedColor } shouldContainExactlyInAnyOrder expectedColors
    }
    check(activateMana(source, abilityIndex = reflected.index, selectedColor = green))
    human.manaPool.getAmountOfColor(MagicColor.GREEN) shouldBe 1
    val cast = after { check(resolveSpell(spell)) }.messages
    val paid = cast.annotationsOfType(AnnotationType.ManaPaid).single()
    assertSoftly {
        paid.affectorId shouldBe sourceId
        paid.detailInt(DetailKeys.COLOR) shouldBe green.number
        human.manaPool.totalMana() shouldBe 0
        human.battlefield.card(source).isTapped shouldBe true
    }
}

private fun MatchFlowHarness.manaOffers(source: String): List<Action> {
    val sourceId = human.battlefield.iid(source)
    return allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq.actionsList.filter {
        it.actionType == ActionType.ActivateMana && it.instanceId == sourceId
    }
}
