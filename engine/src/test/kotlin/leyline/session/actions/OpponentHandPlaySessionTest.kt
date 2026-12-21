package leyline.session.actions

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import wotc.mtgo.gre.external.messaging.Messages.ActionType

class OpponentHandPlaySessionTest :
    SessionTest({
        val senTriplets = """
            [metadata]
            Name:Sen Triplets
            Goal:Survive
            Turns:6
            Difficulty:Tutorial
            Description:Cast a card from the opponent's hand.

            [state]
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            removesummoningsickness=true
            humanbattlefield=Sen Triplets;Telepathy;Forest;Forest;Forest;Forest
            humanhand=Llanowar Elves
            humanlibrary=Island;Island;Island
            aihand=Grizzly Bears;Runeclaw Bear;Mountain
            ailibrary=Island;Island;Island
            """

        fun leyline.tooling.headless.MatchFlowHarness.offered() =
            allMessages
                .lastOrNull { it.hasActionsAvailableReq() }
                ?.actionsAvailableReq
                ?.actionsList
                .orEmpty()

        session("Sen Triplets offers the opponent's hand and casts from it", puzzle = senTriplets) {
            val bears = ai.hand.iid("Grizzly Bears")
            // Without the permission (the hand is only revealed), no action, active or inactive, names a card in the opponent's hand.
            val aiHand = ai.getZone(ZoneType.Hand).cards.map(bridge::instanceId)
            passUntil(maxPasses = 40) { turn() == 3 && pendingPrompt()?.hasSelectTargetsReq() == true }
            val unpermitted = allMessages.filter { it.hasActionsAvailableReq() }.map { it.actionsAvailableReq }
            unpermitted.size shouldBeGreaterThan 0
            unpermitted.flatMap { it.actionsList + it.inactiveActionsList }.filter { it.instanceId in aiHand } shouldBe emptyList()
            selectTargets(listOf(2))
            passUntil(maxPasses = 10) { phase() == "MAIN1" }
            val land = bridge.instanceId(ai.getZone(ZoneType.Hand).cards.first { it.isLand })

            assertSoftly {
                turn() shouldBe 3
                phase() shouldBe "MAIN1"
                offered().count { it.actionType == ActionType.Cast && it.instanceId == bears } shouldBe 1
                offered().count { it.actionType == ActionType.Cast && it.instanceId == ai.hand.iid("Runeclaw Bear") } shouldBe 1
                offered().count { it.actionType == ActionType.Play_add3 && it.instanceId == land } shouldBe 1
            }

            submitAction(offered().single { it.actionType == ActionType.Cast && it.instanceId == bears })
            passUntilResolved()

            val cast = human.battlefield.card("Grizzly Bears")
            assertSoftly {
                cast.controller shouldBe human
                cast.owner shouldBe ai
            }
        }
    })
