package leyline.game.mapping

import forge.game.zone.ZoneType
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import leyline.tooling.headless.MatchFlowHarness
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType

private fun board(hand: String) =
    """
    [metadata]
    Name:Linked face off turn
    Goal:Survive
    Turns:5
    Difficulty:Easy
    Description:An instant linked face cast on the opponent's turn

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20
    humanhand=$hand
    humanbattlefield=Mountain;Mountain;Plains;Plains
    humanlibrary=Island;Island;Island;Island
    aibattlefield=Grizzly Bears
    ailibrary=Forest;Forest;Forest;Forest;Forest;Forest
    """.trimIndent()

/** An instant Adventure or modal back face offered on the opponent's turn is cast and resolves there. */
class LinkedFaceOffTurnCastTest :
    SessionTest({

        fun MatchFlowHarness.opponentTurnAction(type: ActionType): Action {
            var found: Action? = null
            passUntil(maxPasses = 12) {
                found =
                    if (isAiTurn()) {
                        allMessages
                            .lastOrNull { it.hasActionsAvailableReq() }
                            ?.actionsAvailableReq
                            ?.actionsList
                            ?.firstOrNull { it.actionType == type }
                    } else {
                        null
                    }
                found != null
            }
            return found ?: error("no $type offered on the opponent's turn")
        }

        session("Stomp is cast on the opponent's turn", forgeCatalog = true, puzzle = board("Bonecrusher Giant")) {
            submitAction(opponentTurnAction(ActionType.CastAdventure))
            selectTargets(listOf(bridge.instanceId(ai.getZone(ZoneType.Battlefield).cards.single { it.name == "Grizzly Bears" })))
            passUntilResolved()
            human
                .getZone(ZoneType.Exile)
                .cards
                .single()
                .isOnAdventure shouldBe true
            ai.getZone(ZoneType.Graveyard).cards.map { it.name } shouldBe listOf("Grizzly Bears")
        }

        session("Revel in Silence is cast on the opponent's turn", forgeCatalog = true, puzzle = board("Flamescroll Celebrant")) {
            submitAction(opponentTurnAction(ActionType.CastMdfc))
            passUntilResolved()
            human.getZone(ZoneType.Exile).cards.map { it.name } shouldBe listOf("Flamescroll Celebrant")
        }
    })
