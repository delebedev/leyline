package leyline.behavior.cards

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldNotContainAnyOf
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.testkit.SessionTest
import leyline.tooling.headless.ClientAccumulator
import leyline.tooling.headless.MatchFlowHarness
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameStateUpdate
import wotc.mtgo.gre.external.messaging.Messages.Step
import forge.game.zone.ZoneType as ForgeZoneType

/**
 * Emrakul, the Promised End lets its caster control the opponent during the opponent's
 * next turn (CR 723); the opponent then takes an extra turn on their own.
 */
class EmrakulTurnControlTest :
    SessionTest({
        session(
            "the controlling player sees and plays the controlled player's hand until control ends",
            // Keep a response available so that the client gets priority on the extra turn.
            puzzle = PUZZLE.replace("humanhand=Emrakul, the Promised End", "humanhand=Emrakul, the Promised End;Gut Shot"),
        ) {
            val bearsIid = ai.hand.iid("Grizzly Bears")
            val mountainIid = ai.hand.iid("Mountain")
            val unplayedIid = ai.hand.iid("Colossal Dreadmaw")
            castSpellByName("Emrakul, the Promised End").shouldBeTrue()
            if (allMessages.lastOrNull()?.hasSelectTargetsReq() == true) selectTargets(listOf(OPPONENT_SEAT))

            // Controlled turn: the controller is offered the controlled player's plays (CR 723.5).
            passUntil(maxPasses = 40) { turn() == 2 && offeredDuringTurn(2).contains(bearsIid) }.shouldBeTrue()
            val firstControlledRequest =
                allMessages.firstOrNull { it.hasActionsAvailableReq() && activeSeatAt(it) == OPPONENT_SEAT }.shouldNotBeNull()
            // The controlling seat must receive a decision state on either player's turn.
            val ownRequest = allMessages.first { it.hasActionsAvailableReq() && activeSeatAt(it) == HUMAN_SEAT }
            for (request in listOf(ownRequest, firstControlledRequest)) {
                val state = allMessages.takeWhile { it !== request }.last().gameStateMessage
                assertSoftly {
                    state.gameStateId shouldBe request.gameStateId
                    state.pendingMessageCount shouldBe 1
                    state.update shouldBe GameStateUpdate.SendAndRecord
                }
            }
            val seenAtRequest =
                ClientAccumulator().apply { processAll(allMessages.takeWhile { it !== firstControlledRequest }) }.objects
            assertSoftly {
                turn() shouldBe 2
                seenAtRequest[bearsIid].shouldNotBeNull().grpId shouldNotBe 0
                seenAtRequest[mountainIid].shouldNotBeNull().grpId shouldNotBe 0
                seenAtRequest[unplayedIid].shouldNotBeNull().grpId shouldNotBe 0
                offeredDuringTurn(2) shouldContainAll listOf(bearsIid, mountainIid)
            }

            playLand("Mountain").shouldBeTrue()
            val castBears =
                latestActions()
                    .firstOrNull { it.actionType == ActionType.Cast && cardByIid(it.instanceId)?.name == "Grizzly Bears" }
                    .shouldNotBeNull()
            submitAction(castBears)
            passUntilResolved()

            // The spells are the controlled player's: their cards, their battlefield (CR 723.3, 723.5a).
            val aiBattlefield = ai.getZone(ForgeZoneType.Battlefield).cards
            assertSoftly {
                aiBattlefield.map { it.name } shouldContainAll listOf("Mountain", "Grizzly Bears")
                aiBattlefield.first { it.name == "Grizzly Bears" }.controller shouldBe ai
                human
                    .getZone(ForgeZoneType.Battlefield)
                    .cards
                    .map { it.name }
                    .toSet() shouldBe setOf("Forest", "Emrakul, the Promised End")
            }

            // Extra turn: control has ended, so the hand is hidden and nothing of the opponent's is offered.
            passUntil(maxPasses = 60) { turn() == 3 && offeredDuringTurn(3).contains(human.hand.iid("Gut Shot")) }.shouldBeTrue()
            val handNow = ai.getZone(ForgeZoneType.Hand).cards.map { bridge.instanceId(it) }
            val seenAfter = ClientAccumulator().apply { processAll(allMessages) }.objects
            assertSoftly {
                turn() shouldBe 3
                offeredDuringTurn(3) shouldContainAll listOf(human.hand.iid("Gut Shot"))
                ai.hand.iid("Colossal Dreadmaw") shouldBe unplayedIid
                seenAfter[unplayedIid].shouldNotBeNull().grpId shouldBe 0
                offeredDuringTurn(3) shouldNotContainAnyOf handNow
            }
        }

        session(
            "the controlling player is offered the controlled player's commander",
            puzzle = COMMANDER_PUZZLE,
        ) {
            val commander = ai.commanders.single()
            castSpellByName("Emrakul, the Promised End").shouldBeTrue()
            if (allMessages.lastOrNull()?.hasSelectTargetsReq() == true) selectTargets(listOf(OPPONENT_SEAT))

            passUntil(maxPasses = 40) { turn() == 2 && offeredDuringTurn(2).contains(bridge.instanceId(commander)) }.shouldBeTrue()
            val castCommander =
                latestActions()
                    .firstOrNull { it.actionType == ActionType.Cast && it.instanceId == bridge.instanceId(commander) }
                    .shouldNotBeNull()
            submitAction(castCommander)
            passUntilResolved()

            ai
                .getZone(ForgeZoneType.Battlefield)
                .cards
                .single { it.name == commander.name }
                .controller shouldBe ai
        }

        session(
            "the controlling player sees the top library card the controlled player may look at",
            puzzle = LOOK_AT_TOP_PUZZLE,
        ) {
            fun topCardSeen(messages: List<GREToClientMessage>): Boolean {
                val top = ai.getZone(ForgeZoneType.Library).cards.first()
                return (ClientAccumulator().apply { processAll(messages) }.objects[bridge.instanceId(top)]?.grpId ?: 0) != 0
            }
            topCardSeen(allMessages) shouldBe false
            castSpellByName("Emrakul, the Promised End").shouldBeTrue()
            if (allMessages.lastOrNull()?.hasSelectTargetsReq() == true) selectTargets(listOf(OPPONENT_SEAT))

            passUntil(maxPasses = 40) { turn() == 2 && phase() == "MAIN1" && allMessages.last().hasActionsAvailableReq() }.shouldBeTrue()
            topCardSeen(allMessages) shouldBe true
        }

        session(
            "the controlling player stops seeing that top card once control ends",
            // Keep a response available so that the client gets priority on the extra turn.
            puzzle = LOOK_AT_TOP_PUZZLE.replace("humanhand=Emrakul, the Promised End", "humanhand=Emrakul, the Promised End;Gut Shot"),
        ) {
            castSpellByName("Emrakul, the Promised End").shouldBeTrue()
            if (allMessages.lastOrNull()?.hasSelectTargetsReq() == true) selectTargets(listOf(OPPONENT_SEAT))
            passUntil(maxPasses = 40) { turn() == 2 && phase() == "MAIN1" && allMessages.last().hasActionsAvailableReq() }.shouldBeTrue()
            val topIid = bridge.instanceId(ai.getZone(ForgeZoneType.Library).cards.first())
            val controlledTurnEnd = allMessages.size
            passUntil(maxPasses = 40) { turn() == 3 }.shouldBeTrue()
            // The controlled player draws the top card in turn 3's draw step; check the states before it.
            val beforeDraw =
                allMessages.takeWhile {
                    val info = it.gameStateMessage.turnInfo
                    !(info.turnNumber == 3 && info.step == Step.Draw_a2cb)
                }
            assertSoftly {
                ClientAccumulator().apply { processAll(allMessages.take(controlledTurnEnd)) }.objects[topIid]?.grpId shouldNotBe 0
                beforeDraw.size shouldNotBe allMessages.size
                // protocol: IdentityAndZones.look-withdrawn
                ClientAccumulator().apply { processAll(beforeDraw) }.objects[topIid]?.grpId shouldBe 0
            }
        }
    }) {
    private companion object {
        val PUZZLE =
            """
            [metadata]
            Name:Emrakul turn control
            Goal:Survive
            Turns:5

            [state]
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanhand=Emrakul, the Promised End
            humanbattlefield=Forest;Forest;Forest;Forest;Forest;Forest;Forest;Forest;Forest;Forest;Forest;Forest;Forest
            humanlibrary=Forest;Forest;Forest
            aihand=Mountain;Grizzly Bears;Colossal Dreadmaw
            aibattlefield=Forest;Forest
            ailibrary=Island;Island;Island
            """.trimIndent()

        val COMMANDER_PUZZLE =
            PUZZLE
                .replace("aihand=Mountain;Grizzly Bears;Colossal Dreadmaw", "aihand=Island")
                .replace("ailibrary=Island;Island;Island", "ailibrary=Island;Island;Island\naicommand=Ayula, Queen Among Bears|IsCommander")

        val LOOK_AT_TOP_PUZZLE = PUZZLE.replace("aibattlefield=Forest;Forest", "aibattlefield=Forest;Forest;Bolas's Citadel")

        fun MatchFlowHarness.activeSeatAt(message: GREToClientMessage): Int {
            var activeSeat = 0
            for (m in allMessages) {
                if (m.hasGameStateMessage() && m.gameStateMessage.hasTurnInfo()) {
                    m.gameStateMessage.turnInfo.activePlayer
                        .takeIf { it != 0 }
                        ?.let { activeSeat = it }
                }
                if (m === message) break
            }
            return activeSeat
        }

        fun MatchFlowHarness.offeredDuringTurn(turnNumber: Int): List<Int> {
            var turn = 0
            return allMessages
                .filter { m ->
                    if (m.hasGameStateMessage() && m.gameStateMessage.turnInfo.turnNumber != 0) {
                        turn = m.gameStateMessage.turnInfo.turnNumber
                    }
                    turn == turnNumber && m.hasActionsAvailableReq()
                }.flatMap { it.actionsAvailableReq.actionsList.map { action -> action.instanceId } }
        }

        fun MatchFlowHarness.latestActions(): List<Action> =
            allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq.actionsList
    }
}
