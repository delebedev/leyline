package leyline.session.targeting

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.testkit.FixturePinned
import leyline.testkit.SessionTest
import leyline.testkit.after
import leyline.testkit.annotationsOfType
import leyline.testkit.beInGraveyardOf
import leyline.testkit.beInHandOf
import leyline.testkit.detailInt
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

@FixturePinned
class TieredModalCostTest :
    SessionTest({

        session("Ice Magic emits a one-of-three Tiered modal-cost prompt", puzzleFile = "data/puzzles/tiered-ice-magic.pzl") {
            val cto = castSpellUntilCastingTimeOptionsReq("Ice Magic")
            val option = cto.getCastingTimeOptionReq(0)
            val modalReq = option.modalReq

            // protocol: Tiered.selection-bounds, Tiered.tier-cost, Tiered.zero-cost
            assertSoftly {
                option.ctoId shouldBe 2
                option.grpId shouldBe 95912
                modalReq.abilityGrpId shouldBe 189137
                modalReq.minSel shouldBe 1
                modalReq.maxSel shouldBe 1
                modalReq.modalOptionsList.map { it.grpId } shouldContainExactly listOf(189134, 189135, 189136)
                modalReq.excludedOptionsCount shouldBe 0

                modalReq.getModalOptions(0).modeCostList.map { it.manaCost.count } shouldContainExactly listOf(0)
                modalReq
                    .getModalOptions(0)
                    .getModeCost(0)
                    .manaCost
                    .getColor(0) shouldBe ManaColor.Generic
                modalReq.getModalOptions(1).modeCostList.map { it.manaCost.count } shouldContainExactly listOf(2)
                modalReq.getModalOptions(2).modeCostList.map { it.manaCost.count } shouldContainExactly listOf(5, 1)
                modalReq.modalOptionsList.flatMap { it.modeCostList }.map { it.id } shouldContainExactly listOf(1, 2, 3, 4)
                modalReq
                    .getModalOptions(2)
                    .getModeCost(1)
                    .manaCost
                    .getColor(0) shouldBe ManaColor.Blue_afc9
            }
        }

        session(
            "Ice Magic selected first tier resolves through target selection",
            puzzleFile = "data/puzzles/tiered-ice-magic.pzl",
        ) {
            val cto = castSpellUntilCastingTimeOptionsReq("Ice Magic")
            val firstTier = cto.getCastingTimeOptionReq(0).modalReq.getModalOptions(0)
            respondModalChoice(listOf(firstTier.grpId))

            selectTargets(listOf(human.battlefield.iid("Grizzly Bears")))
            passUntilResolved()

            assertSoftly {
                "Grizzly Bears" should beInHandOf(human)
                "Ice Magic" should beInGraveyardOf(human)
            }
        }

        session(
            "Thunder Magic selected middle tier pays the tier cost and resolves",
            puzzleFile = "data/puzzles/tiered-thunder-magic.pzl",
            forgeCatalog = true,
        ) {
            val cto = castSpellUntilCastingTimeOptionsReq("Thunder Magic")
            val option = cto.getCastingTimeOptionReq(0)
            val modalReq = option.modalReq
            val middleTier = modalReq.getModalOptions(1)
            val repo = bridge.cardRepository

            assertSoftly {
                option.ctoId shouldBe 2
                option.playerIdToPrompt shouldBe 1
                option.grpId shouldBe repo.findGrpIdByName("Thunder Magic")
                modalReq.minSel shouldBe 1
                modalReq.maxSel shouldBe 1
                modalReq.modalOptionsCount shouldBe 3
                modalReq.excludedOptionsCount shouldBe 0
                repo.findAbilityLocalization(modalReq.abilityGrpId)?.text.isNullOrBlank() shouldBe false
                modalReq.modalOptionsList.all { !repo.findAbilityLocalization(it.grpId)?.text.isNullOrBlank() } shouldBe true
                middleTier.getModeCost(0).manaCost.count shouldBe 3
            }

            val paymentStart = messageSnapshot()
            respondModalChoice(listOf(middleTier.grpId))
            selectTargets(listOf(ai.battlefield.iid("Grizzly Bears")))
            passUntilResolved()
            val tappedLandsDuringPayment =
                messagesSince(paymentStart)
                    .annotationsOfType(AnnotationType.TappedUntappedPermanent)
                    .filter { it.detailInt("tapped") == 1 }
                    .flatMap { it.affectedIdsList }
                    .distinct()
                    .size

            assertSoftly {
                "Grizzly Bears" should beInGraveyardOf(ai)
                "Thunder Magic" should beInGraveyardOf(human)
                tappedLandsDuringPayment shouldBe 4
            }
        }

        session(
            "Three Steps Ahead spree spell casts with its one payable mode",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Three Steps Ahead
                humanbattlefield=Island;Island;Island
                humanlibrary=Island;Island;Island
                ailibrary=Forest;Forest
                """.trimIndent(),
        ) {
            val cto = castSpellUntilCastingTimeOptionsReq("Three Steps Ahead")
            val draw =
                cto
                    .getCastingTimeOptionReq(0)
                    .modalReq.modalOptionsList
                    .single()
            val slice = after { respondModalChoice(listOf(draw.grpId)) }

            assertSoftly {
                slice.messages.filter { it.type == GREMessageType.IllegalRequest }.shouldBeEmpty()
                game().stack.map { it.spellAbility.hostCard.name } shouldContainExactly listOf("Three Steps Ahead")
            }
        }
    })
