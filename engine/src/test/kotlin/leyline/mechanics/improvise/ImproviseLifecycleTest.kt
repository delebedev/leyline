package leyline.mechanics.improvise

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.game.codes.DetailKeys
import leyline.game.data.KeywordAbilityIds
import leyline.testkit.SessionTest
import leyline.testkit.after
import leyline.testkit.beInZoneOf
import leyline.testkit.detailInt
import leyline.testkit.hasDetail
import leyline.testkit.haveManaCost
import leyline.testkit.persistentAnnotationsOfType
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor
import wotc.mtgo.gre.external.messaging.Messages.ManaSpecType

class ImproviseLifecycleTest :
    SessionTest({
        session(
            "Ironheart pays Improvise through PayCostsReq",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Ironheart, Clever Champion
                humanbattlefield=Island;Ornithopter;Short Sword;Witching Well;Gleaming Barrier
                humanlibrary=Island;Island;Island
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val artifactIids =
                listOf(
                    human.battlefield.iid("Ornithopter"),
                    human.battlefield.iid("Short Sword"),
                    human.battlefield.iid("Witching Well"),
                    human.battlefield.iid("Gleaming Barrier"),
                )
            val ironheartIid = human.hand.iid("Ironheart, Clever Champion")
            val castAction =
                allMessages
                    .last { it.hasActionsAvailableReq() }
                    .actionsAvailableReq
                    .actionsList
                    .single { it.actionType == ActionType.Cast && it.instanceId == ironheartIid }

            castAction should haveManaCost(generic = 4, blue = 1)

            val initialPayCosts = after { castSpellByName("Ironheart, Clever Champion").shouldBeTrue() }.expectOnePayCostsReq()
            val improviseActions = initialPayCosts.paymentActions.actionsList.filter { it.actionType == ActionType.MakePayment }
            improviseActions.map { it.instanceId }.toSet() shouldBe artifactIids.toSet()
            initialPayCosts.paymentActions.actionsList
                .filter { it.actionType == ActionType.ActivateMana }
                .map { it.instanceId } shouldBe listOf(human.battlefield.iid("Island"))
            improviseActions.forEach { action ->
                val mana =
                    action.manaPaymentOptionsList
                        .single()
                        .manaList
                        .single()
                assertSoftly {
                    mana.color shouldBe ManaColor.Colorless_afc9
                    mana.abilityGrpId shouldBe KeywordAbilityIds.IMPROVISE
                    mana.specsList.map { it.type } shouldContainAll listOf(ManaSpecType.ManaSubstitution)
                }
            }

            val paymentSnap = messageSnapshot()
            artifactIids.forEach { respondToMakePayment(it) }
            respondToPaymentDone()

            val annotations = annotationsSince(paymentSnap)
            val tappedIds = annotations.filter { AnnotationType.TappedUntappedPermanent in it.typeList }.flatMap { it.affectedIdsList }
            val paidByImprovise =
                annotations.filter {
                    AnnotationType.ManaPaid in it.typeList &&
                        it.hasDetail(DetailKeys.SUBSTITUTION_GRPID) &&
                        it.detailInt(DetailKeys.SUBSTITUTION_GRPID) == KeywordAbilityIds.IMPROVISE
                }

            assertSoftly {
                tappedIds shouldContainAll artifactIids
                paidByImprovise.map { it.affectorId }.toSet() shouldBe artifactIids.toSet()
                messagesSince(paymentSnap).persistentAnnotationsOfType(AnnotationType.CastingTimeOption).shouldBeEmpty()
            }
        }

        session(
            "Auto-pay names Sol Ring's two-mana ability, not its one-mana improvise payment",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Ironheart, Clever Champion
                humanbattlefield=Island;Island;Sol Ring;Ornithopter
                humanlibrary=Island;Island;Island
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val solRing = human.battlefield.iid("Sol Ring")
            after { castSpellByName("Ironheart, Clever Champion").shouldBeTrue() }.expectOnePayCostsReq()
            val rest = after { respondToMakePayment(human.battlefield.iid("Ornithopter")) }.expectOnePayCostsReq()
            val offers = rest.paymentActions.actionsList.filter { it.instanceId == solRing }
            assertSoftly {
                offers.map { it.actionType }.toSet() shouldBe setOf(ActionType.MakePayment, ActionType.ActivateMana)
                rest.autoTapActionsReq.autoTapSolutionsCount shouldBe 1
            }
            val mana = offers.single { it.actionType == ActionType.ActivateMana }
            val step =
                rest.autoTapActionsReq
                    .getAutoTapSolutions(0)
                    .autoTapActionsList
                    .single { it.instanceId == solRing }
            assertSoftly {
                step.abilityGrpId shouldBe mana.abilityGrpId
                step.manaPaymentOption shouldBe mana.manaPaymentOptionsList.single()
                step.manaPaymentOption.manaList.sumOf { it.count } shouldBe 2
            }
            respondToAutoTap()
            passUntilResolved(maxPasses = 8)
            human.battlefield.iid("Ironheart, Clever Champion") shouldBeGreaterThan 0
        }

        session(
            "Reverse Engineer can use Sol Ring for mana or as an improvise helper, but not both",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Reverse Engineer
                humanbattlefield=Island;Island;Island;Sol Ring
                humanlibrary=Island;Island;Island;Island
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val ring = human.battlefield.iid("Sol Ring")

            fun tapIslands(): Action {
                var payment = after { castSpellByName("Reverse Engineer").shouldBeTrue() }.expectOnePayCostsReq()
                repeat(3) {
                    val land =
                        payment.paymentActions.actionsList.first {
                            it.actionType == ActionType.ActivateMana && it.instanceId != ring
                        }
                    payment = after { respondToActivateMana(land) }.expectOnePayCostsReq()
                }
                payment.manaCostList.sumOf { it.count } shouldBe 2
                payment.paymentActions.actionsList.any { it.instanceId == ring && it.actionType == ActionType.MakePayment } shouldBe true
                return payment.paymentActions.actionsList.single { it.instanceId == ring && it.actionType == ActionType.ActivateMana }
            }
            tapIslands()
            val remaining = after { respondToMakePayment(ring) }.expectOnePayCostsReq()
            assertSoftly {
                remaining.manaCostList.sumOf { it.count } shouldBe 1
                remaining.paymentActions.actionsList.none { it.instanceId == ring } shouldBe true
                remaining.autoTapActionsReq.autoTapSolutionsCount shouldBe 0
            }
            cancelAction()
            human.battlefield.card("Sol Ring").isTapped shouldBe false

            respondToActivateMana(tapIslands())
            passUntilResolved(maxPasses = 8)
            human.battlefield.card("Sol Ring").isTapped shouldBe true
            "Island" should beInZoneOf(ZoneType.Hand, human, count = 3)
        }
    })
