package leyline.game.mapping

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import leyline.game.codes.DetailKeys
import leyline.testkit.*
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GameStateType

class HandLimitSessionTest :
    SessionTest({
        session(
            "playing and destroying Reliquary Tower changes the hand limit in the same updates",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Reliquary Tower;Demolish
                humanbattlefield=Mountain;Mountain;Mountain;Mountain
                humanlibrary=Mountain;Mountain;Mountain
                ailibrary=Forest;Forest;Forest
                """,
            fullControl = true,
        ) {
            val played = after { playLand("Reliquary Tower") shouldBe true }.messages
            val source = instanceIdOf("Reliquary Tower")
            val row = played.persistentAnnotationsOfType(AnnotationType.MiscContinuousEffect).single()
            row.affectorId shouldBe source
            val start = played.gameStateMessages().single { row in it.persistentAnnotationsList }
            start.playersList.single { it.systemSeatNumber == 1 }.maxHandSize shouldBe Int.MAX_VALUE
            val destroyed =
                after {
                    castSpellByName("Demolish") shouldBe true
                    selectTargetsIterative(listOf(source))
                    submitTargets()
                    passUntilResolved()
                }.messages
            destroyed.deletedPersistentAnnotationIds() shouldContain row.id
            val end = destroyed.gameStateMessages().single { row.id in it.diffDeletedPersistentAnnotationIdsList }
            end.playersList.single { it.systemSeatNumber == 1 }.maxHandSize shouldBe 7
        }

        for (opponentLimit in listOf(false, true)) {
            val permanent = if (opponentLimit) "Jin-Gitaxias, Core Augur" else "The Ten Rings"
            val removal = if (opponentLimit) "Murder" else "Disenchant"
            val seat = if (opponentLimit) OPPONENT_SEAT else HUMAN_SEAT
            val maximum = if (opponentLimit) 0 else 10
            val lands = List(if (opponentLimit) 7 else 10) { if (opponentLimit) "Swamp" else "Plains" }.joinToString(";")
            session(
                "$permanent publishes the affected seat's finite limit until it leaves",
                puzzle = """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanhand=${if (opponentLimit) "Zombify" else permanent};$removal;Forest
                    humanbattlefield=$lands
                    humangraveyard=${if (opponentLimit) permanent else ""}
                    humanlibrary=Forest;Forest;Forest
                    ailibrary=Forest;Forest;Forest
                    """,
                fullControl = true,
            ) {
                val defaultLimits = mapOf(HUMAN_SEAT to 7, OPPONENT_SEAT to 7)
                val expectedLimits = defaultLimits + (seat to maximum)
                val land = human.hand.iid("Forest")

                fun landOffers() =
                    accumulator.actions!!
                        .actionsList
                        .filter { it.actionType == ActionType.Play_add3 }
                        .map { it.instanceId }
                val initial = accumulator.players.mapValues { it.value.maxHandSize }
                assertSoftly {
                    initial shouldBe defaultLimits
                    landOffers() shouldBe listOf(land)
                }
                val entered =
                    after {
                        if (opponentLimit) {
                            castSpellByName("Zombify") shouldBe true
                            selectTargetsIterative(listOf(human.graveyard.iid(permanent)))
                            submitTargets()
                            passUntilResolved()
                        } else {
                            resolveSpell(permanent) shouldBe true
                        }
                    }.messages
                val source = human.battlefield.iid(permanent)
                // Establish that Forge applied the rule before looking for its explanatory row.
                assertSoftly {
                    mapOf(HUMAN_SEAT to human.maxHandSize, OPPONENT_SEAT to ai.maxHandSize) shouldBe expectedLimits
                    accumulator.players.mapValues { it.value.maxHandSize } shouldBe expectedLimits
                    landOffers() shouldBe listOf(land)
                }
                val row =
                    checkNotNull(entered.persistentAnnotationsOfType(AnnotationType.MiscContinuousEffect).singleOrNull()) {
                        "Expected one hand-limit row for $permanent on seat $seat"
                    }
                val birth = entered.gameStateMessages().single { row in it.persistentAnnotationsList }
                val effect = row.detailInt(DetailKeys.EFFECT_ID)
                // protocol: MiscContinuousEffect.hand-size-layered, MiscContinuousEffect.persistent, MiscContinuousEffect.hand-size-finite
                assertSoftly {
                    row.typeList shouldBe listOf(AnnotationType.MiscContinuousEffect, AnnotationType.LayeredEffect)
                    row.affectorId shouldBe source
                    row.affectedIdsList shouldBe listOf(seat)
                    row.detailInt(DetailKeys.MAX_HAND_SIZE) shouldBe maximum
                    birth.playersList.single { it.systemSeatNumber == seat }.maxHandSize shouldBe maximum
                    birth.annotationsList
                        .single {
                            AnnotationType.LayeredEffectCreated in it.typeList && it.affectorId == source
                        }.affectedIdsList shouldBe listOf(effect)
                }
                val full = after { reconnectLocalSeat() }.messages.gameStateMessages().first { it.type == GameStateType.Full }
                full.persistentAnnotationsList.filter { AnnotationType.MiscContinuousEffect in it.typeList } shouldBe listOf(row)

                val destroyed =
                    after {
                        castSpellByName(removal) shouldBe true
                        selectTargetsIterative(listOf(source))
                        submitTargets()
                        passUntilResolved()
                    }.messages
                val end = destroyed.gameStateMessages().single { row.id in it.diffDeletedPersistentAnnotationIdsList }
                assertSoftly {
                    end.playersList.single { it.systemSeatNumber == seat }.maxHandSize shouldBe 7
                    accumulator.players.mapValues { it.value.maxHandSize } shouldBe defaultLimits
                    landOffers() shouldBe listOf(land)
                }
            }
        }
    })
