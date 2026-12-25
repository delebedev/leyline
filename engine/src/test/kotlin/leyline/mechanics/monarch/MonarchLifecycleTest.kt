package leyline.mechanics.monarch

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import leyline.game.mapping.ZoneIds
import leyline.testkit.SessionTest
import leyline.testkit.allGameObjects
import leyline.testkit.annotationsOfType
import leyline.testkit.deletedPersistentAnnotationIds
import leyline.testkit.detailInt
import leyline.testkit.persistentAnnotationsOfType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType

private const val MONARCH = 2
private const val DRAW = 174540
private const val TAKE = 174647

private fun List<GREToClientMessage>.monarchRows(type: AnnotationType): List<AnnotationInfo> =
    (if (type == AnnotationType.Designation) persistentAnnotationsOfType(type) else annotationsOfType(type))
        .filter { it.detailInt("DesignationType") == MONARCH }

class MonarchLifecycleTest :
    SessionTest({
        session(
            "the monarch's row and emblem keep their identities as combat damage moves the title both ways",
            puzzleFile = "data/puzzles/monarch-changes-hands.pzl",
        ) {
            castSpellByName("Palace Sentinels").shouldBeTrue()
            passUntil(maxPasses = 8) { human.isMonarch }.shouldBeTrue()

            val gainGsm =
                allMessages
                    .filter { it.hasGameStateMessage() }
                    .map { it.gameStateMessage }
                    .first { gsm -> gsm.annotationsList.any { AnnotationType.GainDesignation in it.typeList } }
            val types = gainGsm.annotationsList.map { it.typeList.first() }
            val gain = allMessages.monarchRows(AnnotationType.GainDesignation).single()
            val row = allMessages.monarchRows(AnnotationType.Designation).single()
            val emblem = gainGsm.gameObjectsList.single { it.type == GameObjectType.Emblem }
            val source = gainGsm.annotationsList.single { AnnotationType.ResolutionStart in it.typeList }
            assertSoftly {
                // protocol: Monarch.gain
                gain.affectorId shouldBe 1
                gain.affectedIdsList shouldBe listOf(1)
                gain.detailsList shouldHaveSize 1
                (
                    types.indexOf(AnnotationType.GainDesignation) in
                        types.indexOf(AnnotationType.ResolutionStart)..types.indexOf(AnnotationType.ResolutionComplete)
                ).shouldBeTrue()
                // protocol: Monarch.persistent
                row.affectorId shouldBe 0
                row.affectedIdsList shouldBe listOf(1)
                row.detailsList shouldHaveSize 1
                emblem.grpId shouldBe 2
                emblem.zoneId shouldBe ZoneIds.COMMAND
                emblem.controllerSeatId shouldBe 1
                emblem.parentId shouldBe source.affectorId
                emblem.uniqueAbilitiesList.map { it.grpId }.shouldContainExactly(DRAW, TAKE)
            }

            val turn = messageSnapshot()
            passUntil(maxPasses = 40) { ai.isMonarch }.shouldBeTrue()
            val lost = messagesSince(turn)
            val abilities =
                allMessages
                    .allGameObjects()
                    .filter { it.type == GameObjectType.Ability && it.parentId == emblem.instanceId }
                    .distinctBy { it.instanceId }
            val moved = lost.monarchRows(AnnotationType.Designation).last()
            val movedEmblem = lost.allGameObjects().last { it.type == GameObjectType.Emblem }
            assertSoftly {
                // Each monarch draws at their own end step; the old monarch controls the abilities that take the title.
                abilities.filter { it.grpId == DRAW }.map { it.controllerSeatId } shouldBe listOf(1, 2)
                abilities.filter { it.grpId == TAKE }.map { it.controllerSeatId } shouldBe listOf(1, 1)
                // protocol: Monarch.moves
                moved.id shouldBe row.id
                moved.affectedIdsList shouldBe listOf(2)
                lost.monarchRows(AnnotationType.GainDesignation).single().affectedIdsList shouldBe listOf(2)
                lost.annotationsOfType(AnnotationType.LoseDesignation).shouldBeEmpty()
                lost.deletedPersistentAnnotationIds() shouldNotContain row.id
                movedEmblem.instanceId shouldBe emblem.instanceId
                movedEmblem.parentId shouldBe emblem.parentId
                movedEmblem.ownerSeatId shouldBe 2
                movedEmblem.controllerSeatId shouldBe 2
                lost.flatMap { it.gameStateMessage.diffDeletedInstanceIdsList } shouldNotContain emblem.instanceId
            }

            val back = messageSnapshot()
            passUntil(maxPasses = 40) { pendingPrompt()?.hasDeclareAttackersReq() == true }.shouldBeTrue()
            declareAttackers(listOf(human.battlefield.iid("Phantom Warrior")))
            passUntil(maxPasses = 12) { human.isMonarch }.shouldBeTrue()
            val regained = messagesSince(back)
            assertSoftly {
                regained.monarchRows(AnnotationType.Designation).last().let {
                    it.id shouldBe row.id
                    it.affectedIdsList shouldBe listOf(1)
                }
                regained.allGameObjects().last { it.type == GameObjectType.Emblem }.let {
                    it.instanceId shouldBe emblem.instanceId
                    it.controllerSeatId shouldBe 1
                }
            }
        }
    })
