package leyline.session.costs

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import leyline.testkit.after
import wotc.mtgo.gre.external.messaging.Messages.FailureReason
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor
import forge.game.zone.ZoneType as ForgeZoneType

/**
 * Answers to `ManaType` rows that leave a cost the board cannot pay are refused with `UnpayableCost` and the same rows
 * are asked again; the cast stays pending and no land is tapped. Dismember costs {1}{B/P}{B/P}.
 */
class HybridManaChoiceReaskTest :
    SessionTest({
        val puzzle =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20

            humanhand=Dismember
            humanbattlefield=Swamp;Swamp
            humanlibrary=Swamp;Swamp
            aibattlefield=Grizzly Bears
            ailibrary=Forest;Forest
            """.trimIndent()

        session("black for both Phyrexian symbols on two Swamps asks the rows again", puzzle = puzzle) {
            val first = after { castSpellByName("Dismember").shouldBeTrue() }.expectOneCastingTimeOptionsReq()
            val refusal =
                after { respondToManaTypeChoices(first.castingTimeOptionReqList.map { it.ctoId to ManaColor.Black_afc9 }) }
            val again = refusal.expectOneCastingTimeOptionsReq()
            assertSoftly {
                refusal.messages.filter { it.type == GREMessageType.IllegalRequest }.map { it.illegalRequestMessage.reason } shouldBe
                    listOf(FailureReason.UnpayableCost)
                again.castingTimeOptionReqList.map { it.castingTimeOptionType to it.selectManaTypeReq.manaColorsList } shouldBe
                    first.castingTimeOptionReqList.map { it.castingTimeOptionType to it.selectManaTypeReq.manaColorsList }
                human.hand.card("Dismember")
                human.getCardsIn(ForgeZoneType.Battlefield).filter { it.isTapped }.shouldBeEmpty()
            }

            val rows = again.castingTimeOptionReqList.map { it.ctoId }
            respondToManaTypeChoices(listOf(rows[0] to ManaColor.Black_afc9, rows[1] to ManaColor.Phyrexian_afc9))
            selectTargets(listOf(ai.battlefield.iid("Grizzly Bears")))
            passUntilResolved()
            assertSoftly {
                human.life shouldBe 18
                human.getCardsIn(ForgeZoneType.Battlefield).filter { it.isTapped } shouldHaveSize 2
                ai.getCardsIn(ForgeZoneType.Battlefield).filter { it.name == "Grizzly Bears" }.shouldBeEmpty()
            }
        }

        session("a payable answer is applied without asking again", puzzle = puzzle) {
            val request = after { castSpellByName("Dismember").shouldBeTrue() }.expectOneCastingTimeOptionsReq()
            val rows = request.castingTimeOptionReqList.map { it.ctoId }
            val answered =
                after { respondToManaTypeChoices(listOf(rows[0] to ManaColor.Phyrexian_afc9, rows[1] to ManaColor.Black_afc9)) }
            answered.expectNoCastingTimeOptionsReq()
            answered.messages.filter { it.type == GREMessageType.IllegalRequest }.shouldBeEmpty()
            selectTargets(listOf(ai.battlefield.iid("Grizzly Bears")))
            passUntilResolved()
            human.life shouldBe 18
        }
    })
