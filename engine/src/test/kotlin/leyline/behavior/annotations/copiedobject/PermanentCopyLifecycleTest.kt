package leyline.behavior.annotations.copiedobject

import forge.game.phase.PhaseType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import leyline.game.codes.DetailKeys
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.detailInt
import leyline.testkit.gameStateMessages
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.CardType

class PermanentCopyLifecycleTest :
    SessionTest({
        session(
            "a temporary copy preserves the permanent and leaves when its duration expires",
            fullControl = true,
            turns = 5,
            puzzle =
                """
                [state]
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Rise and Shine;Unsummon
                humanbattlefield=Mirage Mirror;Grizzly Bears;Island;Island;Island;Island;Island
                humanlibrary=Island;Island;Island;Island;Island
                ailibrary=Mountain;Mountain;Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val mirror = human.battlefield.card("Mirage Mirror")
            val iid = human.battlefield.iid(mirror)
            val originalGrpId = accumulator.objects.getValue(iid).grpId
            val bears = human.battlefield.iid("Grizzly Bears")
            val copiedGrpId = accumulator.objects.getValue(bears).grpId

            castSpellByName("Rise and Shine").shouldBeTrue()
            selectTargets(listOf(iid))
            passUntilResolved()
            accumulator.objects
                .getValue(iid)
                .power.value shouldBe 4

            val sourceAbility = copyAbilityGrpId(iid)
            activateAbility("Mirage Mirror").shouldBeTrue()
            selectTargets(listOf(bears))
            passUntil { mirror.isCloned }.shouldBeTrue()
            mirror.name shouldBe "Grizzly Bears"
            val layer = assertCopyPublication(iid, originalGrpId, copiedGrpId, sourceAbility)

            castSpellByName("Unsummon").shouldBeTrue()
            selectTargets(listOf(bears))
            passUntilResolved()
            assertSoftly {
                human.hand.card("Grizzly Bears").name shouldBe "Grizzly Bears"
                accumulator.objects.getValue(iid).overlayGrpId shouldBe copiedGrpId
                allMessages.gameStateMessages().flatMap { it.diffDeletedPersistentAnnotationIdsList } shouldNotContain layer.id
            }

            check(passUntil(maxPasses = 45) { !mirror.isCloned }) { "The turn did not reach copy expiry" }
            assertCopyRetired(layer)
            val restored = accumulator.objects.getValue(iid)
            assertSoftly {
                restored.overlayGrpId shouldBe originalGrpId
                restored.cardTypesList shouldContain CardType.Creature
                restored.power.value shouldBe 4
            }
        }

        session(
            "an activated land copy persists across turns and retires when the copying permanent leaves",
            fullControl = true,
            turns = 5,
            puzzle =
                """
                [state]
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Stone Rain
                humanbattlefield=Thespian's Stage;Forest;Mountain;Mountain;Mountain
                humanlibrary=Mountain;Mountain;Mountain;Mountain;Mountain
                ailibrary=Island;Island;Island;Island;Island
                """.trimIndent(),
        ) {
            val stage = human.battlefield.card("Thespian's Stage")
            val iid = human.battlefield.iid(stage)
            val originalGrpId = accumulator.objects.getValue(iid).grpId
            val forest = human.battlefield.iid("Forest")
            val copiedGrpId = accumulator.objects.getValue(forest).grpId

            val sourceAbility = copyAbilityGrpId(iid)
            activateAbility("Thespian's Stage").shouldBeTrue()
            selectTargets(listOf(forest))
            passUntil { stage.isCloned }.shouldBeTrue()
            stage.name shouldBe "Forest"
            val layer = assertCopyPublication(iid, originalGrpId, copiedGrpId, sourceAbility)

            val creationTurn = turn()
            val reachedNextMain =
                passUntil(maxPasses = 45) {
                    turn() > creationTurn && game().phaseHandler.playerTurn == human && game().phaseHandler.phase == PhaseType.MAIN1
                }
            check(reachedNextMain) { "The game did not reach the next main phase" }
            assertSoftly {
                accumulator.objects.getValue(iid).overlayGrpId shouldBe copiedGrpId
                allMessages.gameStateMessages().flatMap { it.diffDeletedPersistentAnnotationIdsList } shouldNotContain layer.id
            }

            castSpellByName("Stone Rain").shouldBeTrue()
            selectTargets(listOf(iid))
            passUntilResolved()
            human.graveyard.card("Thespian's Stage").name shouldBe "Thespian's Stage"
            assertCopyRetired(layer)
        }
    })

private fun MatchFlowHarness.copyAbilityGrpId(iid: Int): Int =
    allMessages
        .last { it.hasActionsAvailableReq() }
        .actionsAvailableReq.actionsList
        .single { it.actionType == ActionType.Activate_add3 && it.instanceId == iid }
        .abilityGrpId

// protocol: CopiedObject.layered, CopiedObject.overlay, CopiedObject.effect-introduced
private fun MatchFlowHarness.assertCopyPublication(
    iid: Int,
    originalGrpId: Int,
    copiedGrpId: Int,
    sourceAbility: Int,
): AnnotationInfo {
    val gsms = allMessages.gameStateMessages()
    val birth =
        gsms.firstOrNull { gsm ->
            gsm.persistentAnnotationsList.any { AnnotationType.CopiedObject in it.typeList }
        } ?: error("No CopiedObject row after the ability resolved")
    val row = birth.persistentAnnotationsList.single { AnnotationType.CopiedObject in it.typeList }
    val effectId = row.detailInt(DetailKeys.EFFECT_ID)
    val objectAtBirth = birth.gameObjectsList.single { it.instanceId == iid }
    assertSoftly {
        row.typeList shouldContain AnnotationType.LayeredEffect
        row.affectedIdsList shouldBe listOf(iid)
        row.detailInt(DetailKeys.COPY_FROM_GRPID) shouldBe copiedGrpId
        row.detailsList.single { it.key == DetailKeys.LAYERED_EFFECT_TYPE }.valueStringList shouldBe listOf("CopyObject")
        row.detailInt(DetailKeys.SOURCE_ABILITY_GRPID) shouldBe sourceAbility
        objectAtBirth.grpId shouldBe originalGrpId
        objectAtBirth.overlayGrpId shouldBe copiedGrpId
        gsms
            .takeWhile { it.gameStateId <= birth.gameStateId }
            .flatMap { it.annotationsList }
            .count { AnnotationType.LayeredEffectCreated in it.typeList && it.affectedIdsList == listOf(effectId) } shouldBe 1
    }
    return row
}

// protocol: CopiedObject.ends-with-destroyed
private fun MatchFlowHarness.assertCopyRetired(row: AnnotationInfo) {
    val deletion = allMessages.gameStateMessages().single { row.id in it.diffDeletedPersistentAnnotationIdsList }
    deletion.annotationsList
        .filter { AnnotationType.LayeredEffectDestroyed in it.typeList }
        .flatMap { it.affectedIdsList } shouldContain row.detailInt(DetailKeys.EFFECT_ID)
}
