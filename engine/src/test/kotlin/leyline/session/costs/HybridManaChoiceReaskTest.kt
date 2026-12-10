package leyline.session.costs

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import leyline.game.data.KeywordAbilityIds
import leyline.testkit.SessionTest
import leyline.testkit.after
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionType
import wotc.mtgo.gre.external.messaging.Messages.FailureReason
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor
import forge.game.zone.ZoneType as ForgeZoneType

/**
 * Answers to `ManaType` rows that leave a cost the board cannot pay are refused with `UnpayableCost` and the same rows
 * are asked again; the cast stays pending and no land is tapped. Dismember costs {1}{B/P}{B/P}. A spell Forge may reduce
 * at payment, by convoke, improvise, emerge or offering, is never refused before payment.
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

        session(
            "improvise granted on the stack pays the generic of a black-black answer",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Dismember
                humanbattlefield=Swamp;Swamp;Inspiring Statuary
                humanlibrary=Swamp;Swamp
                aibattlefield=Grizzly Bears
                ailibrary=Forest;Forest
                """.trimIndent(),
        ) {
            val request = after { castSpellByName("Dismember").shouldBeTrue() }.expectOneCastingTimeOptionsReq()
            val answered = after { respondToManaTypeChoices(request.castingTimeOptionReqList.map { it.ctoId to ManaColor.Black_afc9 }) }
            answered.expectNoCastingTimeOptionsReq()
            answered.messages.filter { it.type == GREMessageType.IllegalRequest }.shouldBeEmpty()
            val payment = after { selectTargets(listOf(ai.battlefield.iid("Grizzly Bears"))) }.expectOnePayCostsReq()
            payment.paymentActions.actionsList.map { it.instanceId } shouldContain human.battlefield.iid("Inspiring Statuary")
            respondToMakePayment(human.battlefield.iid("Inspiring Statuary"))
            respondToPaymentDone()
            passUntilResolved()
            assertSoftly {
                human.life shouldBe 20
                human
                    .getCardsIn(ForgeZoneType.Battlefield)
                    .filter { it.isTapped }
                    .map { it.name }
                    .sorted() shouldBe
                    listOf("Inspiring Statuary", "Swamp", "Swamp")
                ai.getCardsIn(ForgeZoneType.Battlefield).filter { it.name == "Grizzly Bears" }.shouldBeEmpty()
            }
        }

        session(
            "convoke keeps a black-black answer K'rrik's rows would otherwise refuse",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Lethal Scheme
                humanbattlefield=Swamp;Swamp;K'rrik, Son of Yawgmoth;Grizzly Bears
                humanlibrary=Swamp;Swamp
                aibattlefield=Grizzly Bears
                ailibrary=Forest;Forest
                """.trimIndent(),
        ) {
            val request = after { castSpellByName("Lethal Scheme").shouldBeTrue() }.expectOneCastingTimeOptionsReq()
            val answered = after { respondToManaTypeChoices(request.castingTimeOptionReqList.map { it.ctoId to ManaColor.Black_afc9 }) }
            answered.expectNoCastingTimeOptionsReq()
            answered.messages.filter { it.type == GREMessageType.IllegalRequest }.shouldBeEmpty()
            val payment = after { selectTargets(listOf(ai.battlefield.iid("Grizzly Bears"))) }.expectOnePayCostsReq()
            payment.paymentActions.actionsList.map { it.instanceId } shouldContainAll
                listOf(human.battlefield.iid("K'rrik, Son of Yawgmoth"), human.battlefield.iid("Grizzly Bears"))
        }

        session(
            "emerge keeps a black-black answer the sacrifice makes payable",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Distended Mindbender
                humanbattlefield=Swamp;Swamp;Swamp;Swamp;Swamp;K'rrik, Son of Yawgmoth;Grizzly Bears
                humanlibrary=Swamp;Swamp
                ailibrary=Forest;Forest
                """.trimIndent(),
        ) {
            val grpId = bridge.cardRepository.findGrpIdByName("Distended Mindbender")!!
            val emerge = bridge.cardRepository.findKeywordAbilityGrpId(grpId, KeywordAbilityIds.EMERGE)!!
            val request =
                after { castSpellByName("Distended Mindbender", alternativeGrpId = emerge).shouldBeTrue() }
                    .expectOneCastingTimeOptionsReq()
            val answered = after { respondToManaTypeChoices(request.castingTimeOptionReqList.map { it.ctoId to ManaColor.Black_afc9 }) }
            answered.expectNoCastingTimeOptionsReq()
            answered.messages.filter { it.type == GREMessageType.IllegalRequest }.shouldBeEmpty()
        }

        val offeringPuzzle =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20

            humanhand=Patron of the Nezumi
            humanbattlefield=Swamp;Swamp;Swamp;Swamp;Swamp;K'rrik, Son of Yawgmoth;Rat Colony
            humanlibrary=Swamp;Swamp
            ailibrary=Forest;Forest
            """.trimIndent()

        session("offering keeps a black-black answer the sacrifice makes payable", puzzle = offeringPuzzle) {
            val offer = after { castSpellByName("Patron of the Nezumi").shouldBeTrue() }.expectOneCastingTimeOptionsReq()
            val manaRows =
                after {
                    respondToOptionalCost(
                        offer.castingTimeOptionReqList
                            .single {
                                it.castingTimeOptionType ==
                                    CastingTimeOptionType.AdditionalCost
                            }.ctoId,
                    )
                }.expectOneCastingTimeOptionsReq()
            val answered = after { respondToManaTypeChoices(manaRows.castingTimeOptionReqList.map { it.ctoId to ManaColor.Black_afc9 }) }
            answered.expectNoCastingTimeOptionsReq()
            answered.messages.filter { it.type == GREMessageType.IllegalRequest }.shouldBeEmpty()
        }

        session("declining the offering refuses the same black-black answer", puzzle = offeringPuzzle) {
            after { castSpellByName("Patron of the Nezumi").shouldBeTrue() }.expectOneCastingTimeOptionsReq()
            val manaRows = after { respondToOptionalCost(0) }.expectOneCastingTimeOptionsReq()
            val refusal = after { respondToManaTypeChoices(manaRows.castingTimeOptionReqList.map { it.ctoId to ManaColor.Black_afc9 }) }
            refusal.expectOneCastingTimeOptionsReq()
            refusal.messages.filter { it.type == GREMessageType.IllegalRequest }.map { it.illegalRequestMessage.reason } shouldBe
                listOf(FailureReason.UnpayableCost)
        }
    })
