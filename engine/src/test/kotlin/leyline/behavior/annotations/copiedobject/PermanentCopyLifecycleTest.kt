package leyline.behavior.annotations.copiedobject

import forge.game.phase.PhaseType
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import leyline.game.codes.DetailKeys
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.allPersistentAnnotations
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

        session(
            "an activated self-copy retains the copied definition after the earlier layer expires",
            fullControl = true,
            turns = 5,
            puzzle =
                """
                [state]
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Mirage Mirror;Thespian's Stage;Island;Island;Island;Island
                humanlibrary=Island;Island;Island
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val mirror = human.battlefield.card("Mirage Mirror")
            val iid = human.battlefield.iid(mirror)
            val original = accumulator.objects.getValue(iid).grpId
            val stage = human.battlefield.iid("Thespian's Stage")
            val copied = accumulator.objects.getValue(stage).grpId
            check(activateAbility("Mirage Mirror"))
            selectTargets(listOf(stage))
            check(passUntil { mirror.isCloned })
            val activation =
                allMessages
                    .last { it.hasActionsAvailableReq() }
                    .actionsAvailableReq.actionsList
                    .single { it.actionType == ActionType.Activate_add3 && it.instanceId == iid }
            submitAction(activation)
            selectTargets(listOf(iid))
            check(passUntil { mirror.cloneStates.size == 2 })
            check(passUntil(maxPasses = 45) { mirror.cloneStates.size == 1 })
            val state = accumulator.objects.getValue(iid)
            val annotations = allMessages.allPersistentAnnotations()
            val deleted = allMessages.gameStateMessages().flatMap { it.diffDeletedPersistentAnnotationIdsList }.toSet()
            val live =
                annotations.filter {
                    AnnotationType.CopiedObject in it.typeList &&
                        it.affectedIdsList == listOf(iid) &&
                        it.id !in deleted
                }
            assertSoftly {
                mirror.cloneStates.size shouldBe 1
                mirror.name shouldBe "Thespian's Stage"
                state.grpId shouldBe original
                state.overlayGrpId shouldBe copied
                live.single().detailInt(DetailKeys.COPY_FROM_GRPID) shouldBe copied
            }
        }

        session(
            "Mirage Mirror keeps its copied Soldier's definition even after the token leaves",
            fullControl = true,
            puzzle =
                """
                [state]
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Raise the Alarm;Swords to Plowshares
                humanbattlefield=Mirage Mirror;Plains;Plains;Plains;Plains;Plains
                humanlibrary=Plains;Plains;Plains;Plains;Plains
                ailibrary=Mountain;Mountain;Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val mirror = human.battlefield.card("Mirage Mirror")
            val iid = human.battlefield.iid(mirror)
            val original = accumulator.objects.getValue(iid).grpId

            castSpellByName("Raise the Alarm").shouldBeTrue()
            passUntilResolved()
            val soldier = human.getZone(ZoneType.Battlefield).cards.first { it.isToken }
            val soldierIid = human.battlefield.iid(soldier)
            val tokenGrpId = accumulator.objects.getValue(soldierIid).grpId
            val sourceAbility = copyAbilityGrpId(iid)
            activateAbility("Mirage Mirror").shouldBeTrue()
            selectTargets(listOf(soldierIid))
            check(passUntil { mirror.isCloned }) { "Mirage Mirror did not copy the Soldier" }
            assertSoftly {
                mirror.name shouldBe soldier.name
                mirror.isToken shouldBe false
            }
            val layer = assertCopyPublication(iid, original, tokenGrpId, sourceAbility)

            castSpellByName("Swords to Plowshares").shouldBeTrue()
            selectTargets(listOf(soldierIid))
            passUntilResolved()
            assertSoftly {
                human.getZone(ZoneType.Battlefield).cards.count { it.isToken } shouldBe 1
                accumulator.objects.getValue(iid).overlayGrpId shouldBe tokenGrpId
                allMessages.gameStateMessages().flatMap { it.diffDeletedPersistentAnnotationIdsList } shouldNotContain layer.id
            }
        }

        session(
            "an activated copy preserves the transformed permanent's face before, during and after the layer",
            fullControl = true,
            turns = 5,
            puzzle =
                """
                [state]
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Loki, Lord of Misrule;Fervor;Concealing Curtains|Transformed;Grizzly Bears;Island
                humanlibrary=Island;Island;Island;Island;Island
                ailibrary=Mountain;Mountain;Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val eye = human.battlefield.card("Revealing Eye")
            val iid = human.battlefield.iid(eye)
            val before = accumulator.objects.getValue(iid)
            val original = before.grpId
            original shouldBe bridge.cardRepository.findGrpIdByNameAnyFace("Revealing Eye")
            val bears = human.battlefield.iid("Grizzly Bears")
            val copied = accumulator.objects.getValue(bears).grpId
            val loki = human.battlefield.iid("Loki, Lord of Misrule")
            val sourceAbility = copyAbilityGrpId(loki)
            activateAbility("Loki, Lord of Misrule").shouldBeTrue()
            selectTargets(listOf(bears))
            check(passUntil { eye.isCloned }) { "Revealing Eye did not copy Grizzly Bears" }
            eye.name shouldBe "Grizzly Bears"
            val layer = assertCopyPublication(iid, original, copied, sourceAbility)
            accumulator.objects.getValue(iid).othersideGrpId shouldBe before.othersideGrpId

            check(passUntil(maxPasses = 45) { !eye.isCloned }) { "The turn did not reach copy expiry" }
            assertCopyRetired(layer)
            val restored = accumulator.objects.getValue(iid)
            assertSoftly {
                eye.name shouldBe "Revealing Eye"
                restored.grpId shouldBe original
                restored.overlayGrpId shouldBe original
            }
        }

        session(
            "a resolving copy credits Saheeli's battlefield instance even if she died paying the cost",
            fullControl = true,
            puzzle =
                """
                [state]
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Saheeli, Sublime Artificer|Counters:LOYALTY=2;Ornithopter;Grizzly Bears
                humanlibrary=Island;Island;Island;Island;Island
                ailibrary=Mountain;Mountain;Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val saheeli = human.battlefield.iid("Saheeli, Sublime Artificer")
            val artifact = human.battlefield.card("Ornithopter")
            val iid = human.battlefield.iid(artifact)
            val original = accumulator.objects.getValue(iid).grpId
            val bears = human.battlefield.iid("Grizzly Bears")
            val copied = accumulator.objects.getValue(bears).grpId
            val sourceAbility = copyAbilityGrpId(saheeli)
            activateAbility("Saheeli, Sublime Artificer").shouldBeTrue()
            val request = allMessages.last { it.hasSelectTargetsReq() }.selectTargetsReq
            if (request.targetsCount == 1) {
                selectTargets(listOf(iid))
                selectTargets(listOf(bears))
            } else {
                selectTargets(mapOf(0 to listOf(iid), 1 to listOf(bears)))
            }
            check(passUntil { artifact.isCloned }) { "Saheeli's ability did not resolve" }
            human.graveyard.card("Saheeli, Sublime Artificer").name shouldBe "Saheeli, Sublime Artificer"
            val row = assertCopyPublication(iid, original, copied, sourceAbility)
            val effectId = row.detailInt(DetailKeys.EFFECT_ID)
            val annotations = allMessages.gameStateMessages().flatMap { it.annotationsList }
            val creation =
                annotations.single {
                    AnnotationType.LayeredEffectCreated in it.typeList &&
                        it.affectedIdsList ==
                        listOf(
                            effectId,
                        )
                }
            val resolvingIid = creation.affectorId
            val start = annotations.indexOfFirst { AnnotationType.ResolutionStart in it.typeList && it.affectorId == resolvingIid }
            val end = annotations.indexOfFirst { AnnotationType.ResolutionComplete in it.typeList && it.affectorId == resolvingIid }
            val created = annotations.indexOf(creation)
            val activation =
                annotations.single {
                    AnnotationType.AbilityInstanceCreated in it.typeList && resolvingIid in it.affectedIdsList
                }
            assertSoftly {
                activation.affectorId shouldBe saheeli
                (start in 0 until created && created < end) shouldBe true
                row.affectorId shouldBe saheeli
            }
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
            gsm.persistentAnnotationsList.any { AnnotationType.CopiedObject in it.typeList && it.affectedIdsList == listOf(iid) }
        } ?: error("No CopiedObject row after the ability resolved")
    val row = birth.persistentAnnotationsList.single { AnnotationType.CopiedObject in it.typeList && it.affectedIdsList == listOf(iid) }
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
