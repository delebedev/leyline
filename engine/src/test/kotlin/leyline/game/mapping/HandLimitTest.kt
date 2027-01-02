package leyline.game.mapping

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import leyline.testkit.*
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

class HandLimitTest :
    BoardTest({
        test("Folio keeps a separate hand-limit layer for each seat without replacing Tower") {
            val folio = "Folio of Fancies"
            val tower = "Reliquary Tower"
            val board =
                startWithBoard { _, human, _ ->
                    addCard(folio, human, ZoneType.Hand)
                    addCard(tower, human, ZoneType.Hand)
                }
            val entered =
                board.snapshotDiff {
                    for (name in listOf(folio, tower)) {
                        board.game.action.moveToPlay(board.human.hand.card(name), null, null)
                    }
                    board.game.action.checkStaticAbilities()
                }
            // protocol: MiscContinuousEffect.persistent, MiscContinuousEffect.hand-size-layered
            val rows = entered.persistentAnnotationsList.filter { AnnotationType.MiscContinuousEffect in it.typeList }
            val folioSource =
                board.instanceId(
                    board.human.battlefield
                        .card(folio)
                        .id,
                )
            val towerSource =
                board.instanceId(
                    board.human.battlefield
                        .card(tower)
                        .id,
                )
            assertSoftly {
                rows.map { it.affectorId to it.affectedIdsList }.toSet() shouldBe
                    setOf(folioSource to listOf(1), folioSource to listOf(2), towerSource to listOf(1))
                rows.map { it.id }.toSet().size shouldBe 3
                rows.map { it.detailInt("effect_id") }.toSet().size shouldBe 3
            }
            for (row in rows) {
                val effect = row.detailInt("effect_id")
                val birth =
                    entered.annotationsList.single {
                        AnnotationType.LayeredEffectCreated in it.typeList &&
                            it.affectedIdsList == listOf(effect)
                    }
                assertSoftly {
                    birth.affectorId shouldBe row.affectorId
                    row.typeList.toSet() shouldBe setOf(AnnotationType.MiscContinuousEffect, AnnotationType.LayeredEffect)
                    row.detailInt("MaxHandSize") shouldBe Int.MAX_VALUE
                    entered.playersList.single { it.systemSeatNumber == row.affectedIdsList.single() }.maxHandSize shouldBe Int.MAX_VALUE
                }
            }
            val steady = board.snapshotDiff {}
            assertSoftly {
                steady.persistentAnnotationsList.none { AnnotationType.MiscContinuousEffect in it.typeList } shouldBe true
                steady.diffDeletedPersistentAnnotationIdsList.intersect(rows.map { it.id }.toSet()) shouldBe emptySet()
            }
            val gone =
                board.snapshotDiff {
                    board.game.action.moveToGraveyard(board.human.battlefield.card(folio), null)
                    board.game.action.checkStaticAbilities()
                }
            val retired = rows.filter { it.affectorId == folioSource }
            val remaining = rows.single { it.affectorId == towerSource }
            val active =
                board.bridge
                    .projectionStateSnapshot()
                    .persistentAnnotations.activeAnnotations.values
            assertSoftly {
                gone.diffDeletedPersistentAnnotationIdsList.intersect(rows.map { it.id }.toSet()) shouldBe retired.map { it.id }.toSet()
                gone.playersList.single { it.systemSeatNumber == 2 }.maxHandSize shouldBe 7
                gone.annotationsList
                    .filter { AnnotationType.LayeredEffectDestroyed in it.typeList && it.affectorId == folioSource }
                    .map { it.affectedIdsList.single() }
                    .toSet() shouldBe retired.map { it.detailInt("effect_id") }.toSet()
                active.filter { AnnotationType.MiscContinuousEffect in it.typeList } shouldBe listOf(remaining)
            }
        }

        test("a combined finite limit is not attributed to either permanent") {
            val rings = "The Ten Rings"
            val jin = "Jin-Gitaxias, Core Augur"
            val board =
                startWithBoard { _, human, ai ->
                    addCard(rings, human, ZoneType.Hand)
                    addCard(jin, ai, ZoneType.Hand)
                }
            val entered =
                board.snapshotDiff {
                    board.game.action.moveToPlay(board.human.hand.card(rings), null, null)
                    board.game.action.checkStaticAbilities()
                }
            val row = entered.persistentAnnotationsList.single { AnnotationType.MiscContinuousEffect in it.typeList }
            row.detailInt("MaxHandSize") shouldBe 10

            val overlap =
                board.snapshotDiff {
                    board.game.action.moveToPlay(board.ai.hand.card(jin), null, null)
                    board.game.action.checkStaticAbilities()
                }
            assertSoftly {
                board.human.maxHandSize shouldBe 3
                overlap.playersList.single { it.systemSeatNumber == 1 }.maxHandSize shouldBe 3
                overlap.persistentAnnotationsList.filter { AnnotationType.MiscContinuousEffect in it.typeList } shouldBe emptyList()
                overlap.diffDeletedPersistentAnnotationIdsList.filter { it == row.id } shouldBe listOf(row.id)
            }

            val restored =
                board.snapshotDiff {
                    board.game.action.moveToGraveyard(board.ai.battlefield.card(jin), null)
                    board.game.action.checkStaticAbilities()
                }
            val newRow = restored.persistentAnnotationsList.single { AnnotationType.MiscContinuousEffect in it.typeList }
            assertSoftly {
                newRow.affectorId shouldBe row.affectorId
                newRow.affectedIdsList shouldBe row.affectedIdsList
                newRow.detailInt("MaxHandSize") shouldBe 10
            }
        }
    })
