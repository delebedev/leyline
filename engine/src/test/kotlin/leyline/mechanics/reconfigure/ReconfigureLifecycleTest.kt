package leyline.mechanics.reconfigure

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import leyline.acceptance.AcceptancePaths
import leyline.game.codes.DetailKeys
import leyline.game.data.KeywordAbilityIds
import leyline.game.mapping.ZoneIds
import leyline.testkit.ProtocolContract
import leyline.testkit.SessionTest
import leyline.testkit.after
import leyline.testkit.allPersistentAnnotations
import leyline.testkit.annotationsOfType
import leyline.testkit.detailInt
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.CardType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType

class ReconfigureLifecycleTest :
    SessionTest({
        // protocol: Reconfigure.mode-offers, Reconfigure.shared-stack-ability, ModifiedType.persistent
        // protocol: Reconfigure.attached-not-creature, Reconfigure.unattach-rows
        session(
            "Rabbit Battery attaches, moves to another creature and unattaches through Reconfigure",
            puzzleFile = "data/puzzles/reconfigure-rabbit-battery.pzl",
        ) {
            val rabbitIid = human.battlefield.iid("Rabbit Battery")
            val bearIid = human.battlefield.iid("Grizzly Bears")
            val goblinIid = human.battlefield.iid("Raging Goblin")

            fun rabbitActivations(): List<Int> =
                allMessages
                    .last { it.hasActionsAvailableReq() }
                    .actionsAvailableReq.actionsList
                    .filter { it.actionType == ActionType.Activate_add3 && it.instanceId == rabbitIid }
                    .map { it.abilityGrpId }

            fun stackAbilityGrpIds(messages: List<GREToClientMessage>): Set<Int> =
                messages
                    .filter { it.hasGameStateMessage() }
                    .flatMap { it.gameStateMessage.gameObjectsList }
                    .filter { it.type == GameObjectType.Ability && it.zoneId == ZoneIds.STACK }
                    .mapTo(mutableSetOf()) { it.grpId }
            rabbitActivations() shouldBe listOf(KeywordAbilityIds.RECONFIGURE_ATTACH)

            val attachSlice =
                after {
                    activateAbility("Rabbit Battery", abilityIndex = 0).shouldBeTrue()
                    selectTargets(listOf(bearIid))
                }.messages

            val attachedObject = accumulator.objects[rabbitIid].shouldNotBeNull()
            val attachedPersistent = attachSlice.allPersistentAnnotations()
            assertSoftly {
                attachedObject.cardTypesList shouldContain CardType.Artifact_a80b
                attachedObject.cardTypesList shouldNotContain CardType.Creature
                attachedObject.parentId shouldBe bearIid
                attachedPersistent
                    .any {
                        AnnotationType.Attachment in it.typeList && it.affectorId == rabbitIid && bearIid in it.affectedIdsList
                    }.shouldBeTrue()
                attachedPersistent
                    .any {
                        AnnotationType.ModifiedType in it.typeList &&
                            rabbitIid in it.affectedIdsList &&
                            AnnotationType.LayeredEffect in it.typeList &&
                            it.detailsList.any { d -> d.key == DetailKeys.EFFECT_ID }
                    }.shouldBeTrue()
            }

            rabbitActivations() shouldContainExactlyInAnyOrder
                listOf(KeywordAbilityIds.RECONFIGURE_ATTACH, KeywordAbilityIds.RECONFIGURE_UNATTACH)
            val reconfigureAbility = stackAbilityGrpIds(attachSlice).single()
            reconfigureAbility shouldNotBe KeywordAbilityIds.RECONFIGURE_ATTACH

            val firstAttachInstance =
                attachSlice
                    .annotationsOfType(AnnotationType.AbilityInstanceCreated)
                    .single { it.affectorId == rabbitIid }
                    .affectedIdsList
                    .single()
            val moveSlice =
                after {
                    activateAbility("Rabbit Battery", abilityIndex = 0).shouldBeTrue()
                    selectTargets(listOf(goblinIid))
                }.messages
            accumulator.objects[rabbitIid].shouldNotBeNull().parentId shouldBe goblinIid
            val moveInstance =
                moveSlice
                    .annotationsOfType(AnnotationType.AbilityInstanceCreated)
                    .single { it.affectorId == rabbitIid }
                    .affectedIdsList
                    .single()
            moveSlice
                .annotationsOfType(AnnotationType.ZoneTransfer_af5a)
                .filter { moveInstance in it.affectedIdsList }
                .shouldBeEmpty()

            val unattachSlice =
                after {
                    activateAbility("Rabbit Battery", abilityIndex = 1).shouldBeTrue()
                    passUntilResolved()
                }.messages

            val contract = ProtocolContract.load(AcceptancePaths.resolve("conformance/contracts/rabbit-battery.yaml"))
            contract.verify(allMessages)

            // Make the second activation's creation and targeting rows agree on the retired instance.
            val movedWithRetiredId =
                allMessages.map { message ->
                    if (message !in moveSlice || !message.hasGameStateMessage()) {
                        return@map message
                    }
                    val gsm = message.gameStateMessage
                    val rows =
                        gsm.annotationsList.map { row ->
                            val index = row.affectedIdsList.indexOf(moveInstance)
                            if (index < 0) row else row.toBuilder().setAffectedIds(index, firstAttachInstance).build()
                        }
                    message.toBuilder().setGameStateMessage(gsm.toBuilder().clearAnnotations().addAllAnnotations(rows)).build()
                }
            shouldThrow<AssertionError> { contract.verify(movedWithRetiredId) }
                .message
                .orEmpty()
                .shouldContain("exact count for {type=AbilityInstanceCreated")

            val unattachedObject = accumulator.objects[rabbitIid].shouldNotBeNull()
            val removeAttachment = allMessages.annotationsOfType(AnnotationType.RemoveAttachment).lastOrNull()
            val allActivePersistent =
                bridge
                    .projectionStateSnapshot()
                    .persistentAnnotations
                    .activeAnnotations
                    .values

            assertSoftly {
                stackAbilityGrpIds(moveSlice) shouldBe setOf(reconfigureAbility)
                stackAbilityGrpIds(unattachSlice) shouldBe setOf(reconfigureAbility)
                unattachedObject.cardTypesList shouldContain CardType.Artifact_a80b
                unattachedObject.cardTypesList shouldContain CardType.Creature
                unattachedObject.parentId shouldBe 0
                removeAttachment.shouldNotBeNull().affectorId shouldBe rabbitIid
                removeAttachment.affectedIdsList shouldBe listOf(goblinIid)
                removeAttachment.detailInt(DetailKeys.INVALIDATING_GRPID) shouldBe 244
                unattachSlice
                    .annotationsOfType(AnnotationType.LayeredEffectDestroyed)
                    .shouldNotBeEmpty()
                allActivePersistent
                    .none {
                        AnnotationType.Attachment in it.typeList && it.affectorId == rabbitIid
                    }.shouldBeTrue()
                allActivePersistent
                    .none {
                        AnnotationType.ModifiedType in it.typeList && rabbitIid in it.affectedIdsList
                    }.shouldBeTrue()
            }
        }
    })
