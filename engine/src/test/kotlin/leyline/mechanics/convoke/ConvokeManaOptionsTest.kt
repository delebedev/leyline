package leyline.mechanics.convoke

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import leyline.testkit.after
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

class ConvokeManaOptionsTest :
    SessionTest({
        session(
            "Auto-pay can use Birds of Paradise for white even when convoking it would pay only generic",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Conclave Tribunal
                humanbattlefield=Forest;Forest;Birds of Paradise;Savannah Lions;Grizzly Bears
                humanlibrary=Plains;Plains;Plains
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val birds = human.battlefield.iid("Birds of Paradise")
            after { castSpellByName("Conclave Tribunal").shouldBeTrue() }.expectOnePayCostsReq()
            val rest = after { respondToMakePayment(human.battlefield.iid("Grizzly Bears")) }.expectOnePayCostsReq()
            val offers = rest.paymentActions.actionsList.filter { it.instanceId == birds }
            val helper = offers.single { it.actionType == ActionType.MakePayment }
            val ability = offers.single { it.actionType == ActionType.ActivateMana }
            val white = ability.manaPaymentOptionsList.single { it.manaList.single().color == ManaColor.White_afc9 }
            assertSoftly {
                helper.manaPaymentOptionsList
                    .single()
                    .manaList
                    .single()
                    .color shouldBe ManaColor.Colorless_afc9
                rest.autoTapActionsReq.autoTapSolutionsList
                    .single()
                    .autoTapActionsList
                    .single { it.instanceId == birds }
                    .manaPaymentOption shouldBe white
            }

            respondToAutoTap()
            passUntilResolved(maxPasses = 8)
            human.battlefield.iid("Conclave Tribunal") shouldBeGreaterThan 0
        }

        session(
            "A mana trigger does not make the auto-pay plan choose an ambiguous convoke source colour",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Meeting of Minds
                humanbattlefield=Rattleclaw Mystic;Leyline of Abundance;Wastes;Wastes
                humanlibrary=Island;Island;Island
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val mystic = human.battlefield.iid("Rattleclaw Mystic")
            val initial = after { castSpellByName("Meeting of Minds").shouldBeTrue() }.expectOnePayCostsReq()
            val offers = initial.paymentActions.actionsList.filter { it.instanceId == mystic }
            assertSoftly {
                offers.map { it.actionType }.toSet() shouldBe setOf(ActionType.MakePayment, ActionType.ActivateMana)
                // Forge predicts {U}{G} together, so either the blue or green option could seem to match.
                initial.autoTapActionsReq.autoTapSolutionsCount shouldBe 0
            }
            val payment =
                after {
                    respondToActivateMana(offers.single { it.actionType == ActionType.ActivateMana }, ManaColor.Blue_afc9)
                }.expectOnePayCostsReq()
            payment.manaCostList.single().let { it.count to it.colorList } shouldBe (2 to listOf(ManaColor.Generic))
            respondToAutoTap()
            passUntilResolved(maxPasses = 8)
            human.graveyard.iid("Meeting of Minds") shouldBeGreaterThan 0
        }

        session(
            "Convoke assigns the green symbol to the untapped helper after another creature makes mana",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Scatter the Seeds
                humanbattlefield=Llanowar Elves;Elvish Mystic|SummonSick;Mountain;Mountain;Mountain
                humanlibrary=Forest;Forest;Forest
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val elves = human.battlefield.iid("Llanowar Elves")
            val mystic = human.battlefield.iid("Elvish Mystic")
            val initial = after { castSpellByName("Scatter the Seeds").shouldBeTrue() }.expectOnePayCostsReq()
            val offered = initial.paymentActions.actionsList.single { it.instanceId == elves && it.actionType == ActionType.ActivateMana }
            val rest = after { respondToActivateMana(offered) }.expectOnePayCostsReq()
            val helper = rest.paymentActions.actionsList.single { it.instanceId == mystic && it.actionType == ActionType.MakePayment }
            assertSoftly {
                rest.paymentActions.actionsList.none { it.instanceId == elves } shouldBe true
                helper.manaPaymentOptionsList
                    .single()
                    .manaList
                    .single()
                    .color shouldBe ManaColor.Green_afc9
            }
            respondToMakePayment(mystic)
            respondToAutoTap()
            passUntilResolved(maxPasses = 8)
            human.graveyard.iid("Scatter the Seeds") shouldBeGreaterThan 0
        }
    })
