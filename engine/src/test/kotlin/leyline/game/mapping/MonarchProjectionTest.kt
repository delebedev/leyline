package leyline.game.mapping

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import leyline.game.state.MonarchDesignationKind
import leyline.testkit.BoardTest
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType

class MonarchProjectionTest :
    BoardTest({
        // The title moves this way when the monarch leaves a multiplayer game.
        test("the emblem keeps its instance when the title moves with nothing resolving") {
            val board = startWithBoard { _, _, _ -> }
            val first = board.snapshotDiff { board.game.action.becomeMonarch(board.human, null) }
            val second = board.snapshotDiff { board.game.action.becomeMonarch(board.ai, null) }

            val emblem = first.gameObjectsList.single { it.type == GameObjectType.Emblem }
            val moved = second.gameObjectsList.single { it.type == GameObjectType.Emblem }
            assertSoftly {
                moved.instanceId shouldBe emblem.instanceId
                moved.controllerSeatId shouldBe 2
                second.diffDeletedInstanceIdsList.shouldBeEmpty()
                second.persistentAnnotationsList.single(MonarchDesignationKind::matches).let {
                    it.id shouldBe first.persistentAnnotationsList.single(MonarchDesignationKind::matches).id
                    it.affectedIdsList shouldBe listOf(2)
                }
                second.annotationsList
                    .single { AnnotationType.GainDesignation in it.typeList }
                    .affectedIdsList shouldBe listOf(2)
            }
        }
    })
