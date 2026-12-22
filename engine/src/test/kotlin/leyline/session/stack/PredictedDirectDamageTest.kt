package leyline.session.stack

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.testkit.FixturePinned
import leyline.testkit.SessionTest
import leyline.testkit.beInGraveyardOf
import leyline.testkit.detailInt
import leyline.testkit.persistentAnnotationsOfType
import leyline.tooling.headless.MatchFlowHarness
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GameObjectInfo
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType

@FixturePinned
class PredictedDirectDamageTest :
    SessionTest({

        // protocol: PredictedDirectDamage.persistent, PredictedDirectDamage.self-affecting
        // protocol: PredictedDirectDamage.value, PredictedDirectDamage.lifecycle
        session(
            "a marked damage spell predicts its conditional amount until it resolves",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Galvanic Blast
                humanbattlefield=Mountain;Ornithopter;Ornithopter;Ornithopter
                humanlibrary=Mountain
                ailibrary=Mountain
                """,
        ) {
            castSpellByName("Galvanic Blast") shouldBe true
            selectTargets(listOf(OPPONENT_SEAT))

            val row = predictionRows().single()
            assertSoftly {
                row.affectedIdsList shouldBe listOf(row.affectorId)
                row.detailInt("value") shouldBe 4
                stackObject(row.affectorId).type shouldBe GameObjectType.Card
            }

            passUntilResolved()
            ai.life shouldBe 16
            deletedOnResolution(row) shouldBe true
        }

        // protocol: PredictedDirectDamage.value
        session(
            "a kicked spell predicts the damage of the branch that applies",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Fight with Fire
                humanbattlefield=Mountain;Mountain;Mountain;Mountain;Mountain;Mountain;Mountain;Mountain;Mountain
                humanlibrary=Mountain
                ailibrary=Mountain
                """,
        ) {
            val options = castSpellUntilCastingTimeOptionsReq("Fight with Fire")
            respondToOptionalCost(options.castingTimeOptionReqList.first { it.ctoId != 0 }.ctoId)
            selectTargets(listOf(OPPONENT_SEAT))
            respondToDistribution(listOf(OPPONENT_SEAT to 10))

            predictionRows().single().detailInt("value") shouldBe 10
            passUntilResolved()
            ai.life shouldBe 10
        }

        // protocol: PredictedDirectDamage.value
        session(
            "a raid spell predicts the raid damage after an attack",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Firecannon Blast
                humanbattlefield=Mountain;Mountain;Mountain;Mountain;Grizzly Bears
                humanlibrary=Mountain
                aibattlefield=Craw Wurm
                ailibrary=Mountain
                """,
        ) {
            advanceToCombat()
            declareAttackers(listOf(human.battlefield.iid("Grizzly Bears")))
            advanceToMain2()
            castSpellByName("Firecannon Blast") shouldBe true
            selectTargets(listOf(ai.battlefield.iid("Craw Wurm")))

            predictionRows().single().detailInt("value") shouldBe 6
            passUntilResolved()
            "Craw Wurm" should beInGraveyardOf(ai)
        }

        // protocol: PredictedDirectDamage.marked-abilities
        session(
            "an unmarked damage spell has no prediction",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Shock
                humanbattlefield=Mountain
                humanlibrary=Mountain
                ailibrary=Mountain
                """,
        ) {
            castSpellByName("Shock") shouldBe true
            selectTargets(listOf(OPPONENT_SEAT))
            passUntilResolved()
            ai.life shouldBe 18
            predictionRows().shouldBeEmpty()
        }

        // protocol: PredictedDirectDamage.marked-abilities, PredictedDirectDamage.self-affecting
        session(
            "a marked activated ability predicts on its ability instance",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanbattlefield=Mountain;Heartfire Immolator
                humanlibrary=Mountain
                aibattlefield=Hill Giant
                ailibrary=Mountain
                """,
        ) {
            val giant = ai.battlefield.iid("Hill Giant")
            activateAbility("Heartfire Immolator") shouldBe true
            selectTargets(listOf(giant))

            val row = predictionRows().single()
            assertSoftly {
                row.affectedIdsList shouldBe listOf(row.affectorId)
                row.detailInt("value") shouldBe 2
                stackObject(row.affectorId).type shouldBe GameObjectType.Ability
                stackObject(row.affectorId).grpId shouldBe 137939
                // protocol: Ability.identity-only
                stackObject(row.affectorId).cardTypesList.shouldBeEmpty()
                stackObject(row.affectorId).hasPower() shouldBe false
                stackObject(row.affectorId).uniqueAbilitiesList.shouldBeEmpty()
                stackObject(row.affectorId).overlayGrpId shouldBe 0
                stackObject(row.affectorId).name shouldBe 0
            }

            passUntilResolved()
            deletedOnResolution(row) shouldBe true
        }
    })

private fun MatchFlowHarness.predictionRows(): List<AnnotationInfo> =
    allMessages.persistentAnnotationsOfType(AnnotationType.PredictedDirectDamage).distinctBy { it.id }

private fun MatchFlowHarness.stackObject(instanceId: Int): GameObjectInfo =
    allMessages
        .filter { it.hasGameStateMessage() }
        .flatMap { it.gameStateMessage.gameObjectsList }
        .last { it.instanceId == instanceId && it.zoneId == STACK_ZONE }

/** The row is deleted in the state message that completes its object's resolution. */
private fun MatchFlowHarness.deletedOnResolution(row: AnnotationInfo): Boolean {
    val deleting =
        allMessages
            .filter { it.hasGameStateMessage() && row.id in it.gameStateMessage.diffDeletedPersistentAnnotationIdsList }
            .map { it.gameStateMessage }
    deleting shouldHaveSize 1
    deleting.single().annotationsList.map { it.typeList to it.affectorId } shouldContain
        (listOf(AnnotationType.ResolutionComplete) to row.affectorId)
    return true
}

private const val STACK_ZONE = 27
