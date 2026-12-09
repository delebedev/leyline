package leyline.game.bundle

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.GameStateType

class GameStateMessageDiffTest :
    FunSpec({
        tags(UnitTag)

        fun row(
            id: Int,
            affected: Int,
        ) = AnnotationInfo
            .newBuilder()
            .setId(id)
            .addAffectedIds(affected)
            .build()

        test("a folded diff adds, restates and deletes persistent rows") {
            val full =
                GameStateMessage
                    .newBuilder()
                    .setType(GameStateType.Full)
                    .setGameStateId(1)
                    .addPersistentAnnotations(row(10, 100))
                    .addPersistentAnnotations(row(11, 101))
                    .build()
            val diff =
                GameStateMessage
                    .newBuilder()
                    .setType(GameStateType.Diff)
                    .setGameStateId(2)
                    .addPersistentAnnotations(row(11, 102))
                    .addPersistentAnnotations(row(12, 103))
                    .addDiffDeletedPersistentAnnotationIds(10)
                    .build()

            val folded = full.applyDiff(diff)

            assertSoftly {
                folded.persistentAnnotationsList shouldContainExactlyInAnyOrder listOf(row(11, 102), row(12, 103))
                folded.diffDeletedPersistentAnnotationIdsList.shouldBeEmpty()
                folded.type shouldBe GameStateType.Full
            }
        }
    })
