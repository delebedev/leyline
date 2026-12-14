package leyline.session.actions

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import leyline.session.combat.COMBAT_DECK
import leyline.testkit.SessionTest
import leyline.testkit.after
import leyline.testkit.allGameObjects
import leyline.testkit.annotationsOfType
import leyline.testkit.detailInt
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GameStateUpdate

/**
 * Land play keeps the acting player at priority. The state delta and the next
 * priority prompt should stay in one bundle so the client sees an
 * ACTIONS_AVAILABLE lane for the actor-perspective LAND_PLAY frame.
 */
class LandPlayLaneShapeTest :
    SessionTest({
        // protocol: UserActionTaken.seat-affector
        session(
            "an opponent land play credits the opponent in the viewer's stream",
            puzzle = """
                ActivePlayer=AI
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                aihand=Forest
                humanhand=Burst Lightning
                humanbattlefield=Mountain
                humanlibrary=Mountain;Mountain;Mountain
                ailibrary=Forest;Forest;Forest
                """,
            turns = 3,
        ) {
            val landIid = instanceIdOf("Forest", ai)
            val play =
                allMessages.annotationsOfType(AnnotationType.UserActionTaken).single {
                    it.detailInt("actionType") == ActionType.Play_add3.number
                }

            assertSoftly {
                play.affectorId shouldBe 2
                play.affectedIdsList shouldBe listOf(landIid)
                allMessages.allGameObjects().last { it.instanceId == landIid }.controllerSeatId shouldBe 2
            }
        }

        session(
            "post-LAND_PLAY SendAndRecord GSM is immediately followed by ActionsAvailableReq",
            fullControl = true,
            deckList = COMBAT_DECK,
        ) {
            advanceToMain1()

            val produced = after { playLand().shouldBeTrue() }.messages

            // Find the first post-land SendAndRecord GSM.
            val firstSarIndex =
                produced.indexOfFirst {
                    it.hasGameStateMessage() &&
                        it.gameStateMessage.update == GameStateUpdate.SendAndRecord
                }
            firstSarIndex shouldBeGreaterThan -1
            val landGsm = produced[firstSarIndex].gameStateMessage

            // Lane assertion: ACTIONS_AVAILABLE is represented by the AAR
            // immediately following the land-play GSM.
            val successor = produced.getOrNull(firstSarIndex + 1)
            val immediateIsAar = successor?.hasActionsAvailableReq() == true
            assertSoftly {
                immediateIsAar.shouldBeTrue()
                successor?.gameStateId shouldBe landGsm.gameStateId
                landGsm.pendingMessageCount shouldBe 1
            }
        }
    })
