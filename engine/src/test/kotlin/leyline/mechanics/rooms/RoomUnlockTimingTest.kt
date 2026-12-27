package leyline.mechanics.rooms

import forge.card.CardStateName
import forge.game.phase.PhaseType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import leyline.testkit.haveManaCost
import leyline.tooling.headless.MatchFlowHarness
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.ActionsAvailableReq
import wotc.mtgo.gre.external.messaging.Messages.CardColor

private const val ANNEX = "Unholy Annex"
private const val RITUAL = "Dark Ritual"
private val DOOR_ACTIONS = setOf(ActionType.CastLeftRoom, ActionType.CastRightRoom)

class RoomUnlockTimingTest :
    SessionTest({
        session(
            "only unlocked doors contribute to a Room's colors",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Smoky Lounge // Misty Salon
                humanbattlefield=Mountain;Mountain;Mountain;Island;Island;Island;Island
                humanlibrary=Swamp;Swamp;Swamp
                ailibrary=Forest;Forest;Forest
                """.trimIndent(),
            fullControl = true,
        ) {
            submitAction(latestActions().actionsList.single { it.actionType == ActionType.CastLeftRoom })
            passUntilResolved()
            val room = human.battlefield.card("Smoky Lounge")
            val id = human.battlefield.iid(room)
            assertSoftly {
                room.color.hasRed().shouldBeTrue()
                room.color.hasBlue() shouldBe false
                accumulator.objects.getValue(id).colorList shouldBe listOf(CardColor.Red_a3b0)
            }

            submitAction(latestActions().actionsList.single { it.instanceId == id && it.actionType == ActionType.CastRightRoom })
            passUntilResolved()
            room.color.hasBlue().shouldBeTrue()
            accumulator.objects
                .getValue(id)
                .colorList
                .toSet() shouldBe setOf(CardColor.Red_a3b0, CardColor.Blue_a3b0)
        }

        // protocol: Rooms.unlock-timing
        session(
            "a Room's locked door is offered again once the stack clears in the controller's main phase",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Unholy Annex // Ritual Chamber;$RITUAL
                humanbattlefield=Swamp;Swamp;Swamp;Swamp;Swamp;Swamp;Swamp;Swamp;Swamp
                humanlibrary=Swamp;Swamp;Swamp
                ailibrary=Forest;Forest;Forest
                """.trimIndent(),
            fullControl = true,
        ) {
            val left = latestActions().actionsList.single { it.actionType == ActionType.CastLeftRoom }
            submitAction(left)
            passUntilResolved()
            val room = human.battlefield.card(ANNEX)
            val roomId = human.battlefield.iid(room)
            assertSoftly {
                room.unlockedRooms shouldBe setOf(CardStateName.LeftSplit)
                latestActions().actionsList.single { it.instanceId == roomId && it.actionType in DOOR_ACTIONS } should
                    haveManaCost(generic = 3, black = 2)
            }

            val cast = castSpellByName(RITUAL)
            assertSoftly {
                cast.shouldBeTrue()
                game().phaseHandler.playerTurn shouldBe human
                game().phaseHandler.phase shouldBe PhaseType.MAIN1
                game().stack.isEmpty shouldBe false
                latestActions().doorOffers(roomId).shouldBeEmpty()
            }
            passUntilResolved()

            val unlocked = latestActions().actionsList.single { it.instanceId == roomId && it.actionType in DOOR_ACTIONS }
            unlocked.actionType shouldBe ActionType.CastRightRoom
            submitAction(unlocked)
            assertSoftly {
                room.unlockedRooms shouldBe setOf(CardStateName.LeftSplit, CardStateName.RightSplit)
                human.battlefield.iid(room) shouldBe roomId
            }
            val resolved = passUntil(maxPasses = 8) { game().stack.isEmpty }
            assertSoftly {
                resolved.shouldBeTrue()
                human.battlefield.card("Demon Token").isToken shouldBe true
                latestActions().doorOffers(roomId).shouldBeEmpty()
            }
        }

        // protocol: Rooms.unlock-timing
        session(
            "a Room's payable locked door stays unavailable on the opponent's turn",
            puzzleFile = "data/puzzles/off-turn-door-unlock-offer.pzl",
            fullControl = true,
        ) {
            val room = human.battlefield.card(ANNEX)
            val roomId = human.battlefield.iid(room)
            val actions = latestActions()
            assertSoftly {
                game().phaseHandler.playerTurn shouldBe ai
                game().phaseHandler.phase shouldBe PhaseType.MAIN2
                game().stack.isEmpty shouldBe true
                room.unlockedRooms shouldBe setOf(CardStateName.LeftSplit)
                val ritualId = human.hand.iid(RITUAL)
                actions.actionsList.any { it.instanceId == ritualId && it.actionType == ActionType.Cast } shouldBe true
                actions.doorOffers(roomId).shouldBeEmpty()
            }
        }
    })

private fun MatchFlowHarness.latestActions(): ActionsAvailableReq = allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq

private fun ActionsAvailableReq.doorOffers(roomId: Int): List<Action> =
    (actionsList + inactiveActionsList).filter { it.instanceId == roomId && it.actionType in DOOR_ACTIONS }
