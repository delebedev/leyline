package leyline.session.costs

import forge.card.MagicColor
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.after
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionsReq
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

/** Blood Celebrant makes one mana of any color for {B} and 1 life; K'rrik lets 2 life pay that {B}. */
class ManaAbilityLifePaymentTest :
    SessionTest({
        fun puzzle(
            battlefield: String,
            life: Int = 20,
        ) = """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=$life
            AILife=20
            humanbattlefield=$battlefield
            humanlibrary=Forest;Forest
            ailibrary=Forest;Forest
            """.trimIndent()

        val withKrrik = "Blood Celebrant;K'rrik, Son of Yawgmoth;Swamp"

        for ((payment, life, blackLeft) in listOf(
            Triple(ManaColor.Black_afc9, 19, 0),
            Triple(ManaColor.Phyrexian_afc9, 17, 1),
        )) {
            session(
                "blue mana from Blood Celebrant under K'rrik, its black symbol answered $payment",
                puzzle = puzzle(withKrrik),
                fullControl = true,
            ) {
                submitAction(manaOffer("Swamp"))
                val request = after { submitAction(manaOffer("Blood Celebrant", ManaColor.Blue_afc9)) }.expectOneCastingTimeOptionsReq()
                val row = request.castingTimeOptionReqList.single { it.hasSelectManaTypeReq() }
                row.selectManaTypeReq.manaColorsList shouldBe listOf(ManaColor.Phyrexian_afc9, ManaColor.Black_afc9)
                assertSoftly {
                    human.life shouldBe 20
                    human.manaPool.getAmountOfColor(MagicColor.BLACK) shouldBe 1
                }
                respondToManaTypeChoices(listOf(row.ctoId to payment))
                assertSoftly {
                    human.life shouldBe life
                    human.manaPool.getAmountOfColor(MagicColor.BLACK) shouldBe blackLeft
                    human.manaPool.getAmountOfColor(MagicColor.BLUE) shouldBe 1
                    human.manaPool.totalMana() shouldBe blackLeft + 1
                }
            }
        }

        session("cancelling the payment choice keeps the mana and life", puzzle = puzzle(withKrrik), fullControl = true) {
            submitAction(manaOffer("Swamp"))
            after { submitAction(manaOffer("Blood Celebrant", ManaColor.Blue_afc9)) }.expectOneCastingTimeOptionsReq()
            cancelAction()
            assertSoftly {
                human.life shouldBe 20
                human.manaPool.getAmountOfColor(MagicColor.BLACK) shouldBe 1
                human.manaPool.totalMana() shouldBe 1
            }
            manaOffer("Blood Celebrant", ManaColor.Blue_afc9)
        }

        session("two life cannot pay both the symbol and the printed life", puzzle = puzzle(withKrrik, life = 2), fullControl = true) {
            submitAction(manaOffer("Swamp"))
            val request = after { submitAction(manaOffer("Blood Celebrant", ManaColor.Blue_afc9)) }.expectOneCastingTimeOptionsReq()
            val lifeFor = { asked: CastingTimeOptionsReq ->
                listOf(asked.castingTimeOptionReqList.single().ctoId to ManaColor.Phyrexian_afc9)
            }
            // An unpayable answer is asked once more; the same answer again goes on to payment, which refuses it.
            val again = after { respondToManaTypeChoices(lifeFor(request)) }.expectOneCastingTimeOptionsReq()
            respondToManaTypeChoices(lifeFor(again))
            assertSoftly {
                human.life shouldBe 2
                human.manaPool.getAmountOfColor(MagicColor.BLACK) shouldBe 1
                human.manaPool.totalMana() shouldBe 1
            }
        }

        session(
            "without K'rrik the ability takes black mana and 1 life, unasked",
            puzzle = puzzle("Blood Celebrant;Swamp"),
            fullControl = true,
        ) {
            submitAction(manaOffer("Swamp"))
            after { submitAction(manaOffer("Blood Celebrant", ManaColor.Blue_afc9)) }.expectNoCastingTimeOptionsReq()
            assertSoftly {
                human.life shouldBe 19
                human.manaPool.getAmountOfColor(MagicColor.BLUE) shouldBe 1
                human.manaPool.totalMana() shouldBe 1
            }
        }
    })

/** The offered activation of [source], answered with [output] when it makes a choice of colors. */
private fun MatchFlowHarness.manaOffer(
    source: String,
    output: ManaColor? = null,
): Action {
    val iid = human.battlefield.iid(source)
    val offer =
        allMessages
            .last { it.hasActionsAvailableReq() }
            .actionsAvailableReq.actionsList
            .single { it.actionType == ActionType.ActivateMana && it.instanceId == iid }
    if (output == null) return offer
    val chosen = offer.manaPaymentOptionsList.single { option -> option.manaList.single().color == output }
    return offer
        .toBuilder()
        .clearManaPaymentOptions()
        .addManaPaymentOptions(chosen)
        .clearManaSelections()
        .build()
}
