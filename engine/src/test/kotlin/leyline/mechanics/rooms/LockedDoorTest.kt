package leyline.mechanics.rooms

import forge.card.CardStateName
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.testkit.*
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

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
            assertSoftly {
                open.diffDeletedPersistentAnnotationIdsList shouldContain left.id
                locks().single().id shouldBe right.id
                open.annotationsList.none { AnnotationType.LayeredEffectDestroyed in it.typeList } shouldBe true
            }
            val relock = board.snapshotDiff { card.lockRoom(board.human, CardStateName.LeftSplit) }
            val fresh = relock.persistentAnnotationsList.single { AnnotationType.ModifiedCost in it.typeList }
            fresh.detailInt("effect_id") shouldNotBe left.detailInt("effect_id")
            locks().size shouldBe 2
        }
    })
