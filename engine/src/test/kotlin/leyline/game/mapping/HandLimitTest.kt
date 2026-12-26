package leyline.game.mapping

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import leyline.testkit.*
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

class HandLimitTest :
    BoardTest({
        test("each seat gets its own unlimited hand effect until its Tower leaves") {
            val board =
                startWithBoard { _, human, ai ->
                    addCard("Reliquary Tower", human, ZoneType.Hand)
                    addCard("Reliquary Tower", ai, ZoneType.Hand)
                }
            val entered =
                board.snapshotDiff {
                    for (owner in listOf(board.human, board.ai)) {
                        board.game.action.moveToPlay(owner.hand.card("Reliquary Tower"), null, null)
                    }
                    board.game.action.checkStaticAbilities()
                }
            // protocol: MiscContinuousEffect.persistent, MiscContinuousEffect.hand-size-layered
            val rows = entered.persistentAnnotationsList.filter { AnnotationType.MiscContinuousEffect in it.typeList }
            rows.size shouldBe 2
            for ((index, player) in listOf(board.human, board.ai).withIndex()) {
                val source = board.instanceId(player.battlefield.card("Reliquary Tower").id)
                val seat = index + 1
                val row = rows.single { it.affectorId == source }
                val effect = row.detailInt("effect_id")
                val birth =
                    entered.annotationsList.single {
                        AnnotationType.LayeredEffectCreated in it.typeList &&
                            it.affectedIdsList == listOf(effect)
                    }
                assertSoftly {
                    birth.affectorId shouldBe source
                    row.typeList.toSet() shouldBe setOf(AnnotationType.MiscContinuousEffect, AnnotationType.LayeredEffect)
                    row.affectedIdsList shouldBe listOf(seat)
                    row.detailInt("MaxHandSize") shouldBe Int.MAX_VALUE
                    entered.playersList.single { it.systemSeatNumber == seat }.maxHandSize shouldBe Int.MAX_VALUE
                }
            }
            val gone =
                board.snapshotDiff {
                    board.game.action.moveToGraveyard(board.human.battlefield.card("Reliquary Tower"), null)
                    board.game.action.checkStaticAbilities()
                }
            val old = rows.single { it.affectedIdsList == listOf(1) }
            assertSoftly {
                gone.diffDeletedPersistentAnnotationIdsList shouldContain old.id
                gone.playersList.single { it.systemSeatNumber == 1 }.maxHandSize shouldBe 7
                gone.annotationsList
                    .single {
                        AnnotationType.LayeredEffectDestroyed in it.typeList && it.affectorId == old.affectorId
                    }.affectedIdsList shouldBe
                    listOf(old.detailInt("effect_id"))
            }
            val active =
                board.bridge
                    .projectionStateSnapshot()
                    .persistentAnnotations.activeAnnotations
            val other = rows.single { it.affectedIdsList == listOf(2) }
            active[other.id] shouldBe other
        }
    })
