package leyline.mechanics.rooms

import forge.card.CardStateName
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.testkit.*
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.CardColor

@FixturePinned
class LockedDoorTest :
    BoardTest({
        test("each door retires independently and relocking creates a fresh effect") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Surgical Suite", human, ZoneType.Battlefield)
                }
            val card =
                board.human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .single { it.isRoom }
            val iid = board.instanceId(card.id)

            fun locks() =
                board.bridge.projectionStateSnapshot().persistentAnnotations.activeAnnotations.values.filter {
                    AnnotationType.ModifiedCost in
                        it.typeList
                }
            board.stateOnlyDiff()
            // protocol: ModifiedCost.combined-row
            locks().size shouldBe 2
            val left = locks().single { it.detailInt(iid.toString()) == 174302 }
            val right = locks().single { it.detailInt(iid.toString()) == 143859 }
            left.detailInt("effect_id") shouldNotBe right.detailInt("effect_id")
            val open = board.snapshotDiff { card.unlockRoom(board.human, CardStateName.LeftSplit) }
            val opened = open.gameObjectsList.single { it.instanceId == iid }
            assertSoftly {
                open.diffDeletedPersistentAnnotationIdsList shouldContain left.id
                (right.id in open.diffDeletedPersistentAnnotationIdsList) shouldBe false
                locks().single() shouldBe right
                open.annotationsList.none { AnnotationType.LayeredEffectDestroyed in it.typeList } shouldBe true
                opened.grpId shouldBe 92094
                opened.name shouldBe 812367
                opened.colorList shouldBe listOf(CardColor.White_a3b0)
                opened.uniqueAbilitiesList.map { it.grpId } shouldBe listOf(174302)
            }
            val relock = board.snapshotDiff { card.lockRoom(board.human, CardStateName.LeftSplit) }
            val fresh = relock.persistentAnnotationsList.single { AnnotationType.ModifiedCost in it.typeList }
            val relocked = relock.gameObjectsList.single { it.instanceId == iid }
            assertSoftly {
                fresh.detailInt("effect_id") shouldNotBe left.detailInt("effect_id")
                fresh.detailIntList(iid.toString()) shouldBe listOf(174302)
                locks().toSet() shouldBe setOf(fresh, right)
                (right.id in relock.diffDeletedPersistentAnnotationIdsList) shouldBe false
                relocked.grpId shouldBe opened.grpId
                relocked.overlayGrpId shouldBe opened.overlayGrpId
                relocked.name shouldBe 0
                relocked.colorList shouldBe emptyList()
                relocked.uniqueAbilitiesList shouldBe emptyList()
            }
        }
    })
