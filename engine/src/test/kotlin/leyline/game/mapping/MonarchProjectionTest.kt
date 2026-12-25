package leyline.game.mapping

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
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

        test("an eliminated player is not the monarch while Forge still names them") {
            val board = startWithBoard { _, _, _ -> }
            board.snapshotDiff { board.game.action.becomeMonarch(board.ai, null) }

            // What Forge leaves when the monarch loses and the next player can't become the monarch.
            val gone =
                board.snapshotDiff {
                    board.ai.concede()
                    board.ai.removeMonarchEffect()
                }

            assertSoftly {
                board.ai.isMonarch shouldBe true
                gone.persistentAnnotationsList.filter(MonarchDesignationKind::matches).shouldBeEmpty()
                gone.gameObjectsList.filter { it.type == GameObjectType.Emblem }.shouldBeEmpty()
                gone.diffDeletedPersistentAnnotationIdsList shouldHaveSize 1
            }
        }
    })
