package leyline.session.targeting

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import leyline.testkit.detailInt
import leyline.testkit.persistentAnnotationsOfType
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

/**
 * A spell's target prompt and TargetSpec name the row of the face that targets: an Adventure's or an Aura's Enchant.
 * A cost choice names the ability that asks.
 */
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

        session(
            "a cost choice names the permanent's ability that asks, not the spell it was cast as",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Glare of Subdual
                humanbattlefield=Forest;Forest;Plains;Plains;Grizzly Bears;Runeclaw Bear
                humanlibrary=Plains
                aibattlefield=Hill Giant
                ailibrary=Plains
                """,
        ) {
            val activatedRow =
                bridge.cardRepository
                    .let { it.findByGrpId(it.findGrpIdByName("Glare of Subdual")!!)!! }
                    .abilityIds
                    .single()
                    .first
            castSpellByName("Glare of Subdual")
            passUntil(maxPasses = 4) { game().stack.isEmpty }
            activateAbility("Glare of Subdual")
            selectTargets(listOf(ai.battlefield.iid("Hill Giant")))

            val cost = allMessages.last { it.hasSelectTargetsReq() }.selectTargetsReq
            assertSoftly {
                cost.targetsList
                    .single()
                    .targetsList
                    .map { it.targetInstanceId }
                    .toSet() shouldBe
                    setOf(human.battlefield.iid("Grizzly Bears"), human.battlefield.iid("Runeclaw Bear"))
                cost.targetsList.single().targetingAbilityGrpId shouldBe activatedRow
            }
        }
    })
