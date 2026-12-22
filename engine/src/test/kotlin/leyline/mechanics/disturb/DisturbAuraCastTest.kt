package leyline.mechanics.disturb

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import leyline.bridge.ActionAvailability
import leyline.bridge.getAllCastableAbilities
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.after
import leyline.testkit.detailInt
import leyline.testkit.persistentAnnotationsOfType
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

/**
 * The graveyard cast of a disturb card whose back face is an Aura, from its offer to the attached
 * permanent. Which boards offer such a cast is covered by `DisturbActionTest`.
 */
class DisturbAuraCastTest :
    SessionTest({
        val puzzle =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20

            humangraveyard=Dorothea, Vengeful Victim
            humanbattlefield=Plains;Island;Plains;Grizzly Bears;Centaur Courser
            humanlibrary=Plains
            ailibrary=Plains
            """.trimIndent()

        fun MatchFlowHarness.graveyardCasts(card: String): List<Action> {
            val iid = human.graveyard.iid(card)
            return allMessages
                .asReversed()
                .first { it.hasActionsAvailableReq() }
                .actionsAvailableReq
                .actionsList
                .filter { it.actionType == ActionType.Cast && it.instanceId == iid }
        }

        session(
            "Dorothea asks for a creature and resolves attached to it as Dorothea's Retribution",
            puzzle = puzzle,
        ) {
            val dorothea = human.graveyard.card("Dorothea, Vengeful Victim")
            val offered = getAllCastableAbilities(dorothea, human).single()
            ActionAvailability.canExecute(offered, human)
            assertSoftly {
                offered.hostCard shouldBe dorothea
                offered.targets.size shouldBe 0
                dorothea.name shouldBe "Dorothea, Vengeful Victim"
            }

            val bears = human.battlefield.iid("Grizzly Bears")
            val courser = human.battlefield.iid("Centaur Courser")
            val targets = after { submitAction(graveyardCasts("Dorothea, Vengeful Victim").single()) }.expectOneSelectTargetsReq()
            targets.targetsList.flatMap { it.targetsList }.map { it.targetInstanceId } shouldContainExactlyInAnyOrder listOf(bears, courser)

            selectTargets(listOf(bears))
            val targetSpec = allMessages.persistentAnnotationsOfType(AnnotationType.TargetSpec).single()
            val repo = bridge.cardRepository
            val enchantRow =
                repo
                    .findByGrpId(repo.findGrpIdByNameAnyFace("Dorothea's Retribution")!!)!!
                    .abilityIds
                    .first()
                    .first
            assertSoftly {
                targets.targetsList.single().targetingAbilityGrpId shouldBe enchantRow
                targetSpec.detailInt("abilityGrpId") shouldBe enchantRow
            }
            passUntilResolved(maxPasses = 8)

            val aura = human.battlefield.card("Dorothea's Retribution")
            assertSoftly {
                aura.isAura shouldBe true
                aura.enchantingCard?.name shouldBe "Grizzly Bears"
                human.getZone(ZoneType.Graveyard).cards.shouldBeEmpty()
            }
        }
    })
