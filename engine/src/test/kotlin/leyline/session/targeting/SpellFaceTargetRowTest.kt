package leyline.session.targeting

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import leyline.testkit.detailInt
import leyline.testkit.persistentAnnotationsOfType
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

/** A spell's target prompt and TargetSpec name the row of the face that targets: an Adventure's or an Aura's Enchant. */
class SpellFaceTargetRowTest :
    SessionTest({
        session(
            "an Adventure's damage targets under the Adventure face's row",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Bonecrusher Giant
                humanbattlefield=Mountain;Mountain
                humanlibrary=Mountain
                aibattlefield=Grizzly Bears
                ailibrary=Mountain
                """,
        ) {
            val repo = bridge.cardRepository
            val stompRow =
                repo
                    .findLinkedFaces(repo.findGrpIdByName("Bonecrusher Giant")!!)
                    .single { repo.findNameByGrpId(it) == "Stomp" }
                    .let {
                        repo
                            .findByGrpId(it)!!
                            .abilityIds
                            .single()
                            .first
                    }
            val offer = allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq.actionsList
            submitAction(offer.single { it.actionType == ActionType.CastAdventure })

            val request = allMessages.last { it.hasSelectTargetsReq() }.selectTargetsReq
            selectTargets(listOf(ai.battlefield.iid("Grizzly Bears")))

            val targetSpec = allMessages.persistentAnnotationsOfType(AnnotationType.TargetSpec).single()
            assertSoftly {
                request.targetsList.single().targetingAbilityGrpId shouldBe stompRow
                targetSpec.detailInt("abilityGrpId") shouldBe stompRow
            }
        }

        session(
            "an Aura with Flash targets under its Enchant row",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Feather of Flight
                humanbattlefield=Plains;Plains
                humanlibrary=Plains
                aibattlefield=Grizzly Bears
                ailibrary=Plains
                """,
        ) {
            val rows = bridge.cardRepository.let { it.findByGrpId(it.findGrpIdByName("Feather of Flight")!!)!!.abilityIds }
            // Flash, then Enchant creature.
            val enchantRow = rows[1].first
            castSpellByName("Feather of Flight") shouldBe true

            val request = allMessages.last { it.hasSelectTargetsReq() }.selectTargetsReq
            selectTargets(listOf(ai.battlefield.iid("Grizzly Bears")))

            val targetSpec = allMessages.persistentAnnotationsOfType(AnnotationType.TargetSpec).single()
            assertSoftly {
                request.targetsList.single().targetingAbilityGrpId shouldBe enchantRow
                targetSpec.detailInt("abilityGrpId") shouldBe enchantRow
            }
        }
    })
