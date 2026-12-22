package leyline.session.formats

import io.kotest.matchers.shouldBe
import leyline.bridge.types.SeatId
import leyline.testkit.SessionTest

class CommanderPodSessionTest :
    SessionTest({
        session(
            "eliminating a middle seat leaves the surviving seats available as targets",
            puzzleFile = "data/puzzles/commander-pod-combat.pzl",
            fullControl = true,
        ) {
            val third = checkNotNull(bridge.getPlayer(SeatId(3)))
            val fourth = checkNotNull(bridge.getPlayer(SeatId(4)))
            third.life shouldBe 2
            fourth.life shouldBe 3
            castSpellByName("Shock") shouldBe true
            selectTargets(listOf(3))
            passUntilResolved()
            third.hasLost() shouldBe true
            game().isGameOver shouldBe false
            bridge.cutCoordinator.committedGameOverOutcome() shouldBe null

            castSpellByName("Lightning Bolt") shouldBe true
            selectTargets(listOf(4))
            passUntilResolved()
            fourth.hasLost() shouldBe true
            bridge.getPlayer(SeatId(2))?.life shouldBe 4
        }
        session(
            "eliminating the human ends the solo session with no invented table winner",
            puzzle = """
                [metadata]
                Name:Human elimination
                Players:4
                Goal:Win
                Turns:3
                HideGoal:true

                [state]
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=2
                AILife=40
                p2life=40
                p3life=40
                humanhand=Shock
                humanbattlefield=Mountain
                humanlibrary=Mountain
                ailibrary=Island
                p2library=Forest
                p3library=Plains
            """.trimIndent(),
            fullControl = true,
        ) {
            castSpellByName("Shock") shouldBe true
            selectTargets(listOf(1))
            passUntilResolved()
            val result = allMessages.last { it.hasIntermissionReq() }.intermissionReq.result
            result.result shouldBe wotc.mtgo.gre.external.messaging.Messages.ResultType.WinLoss
            result.winningTeamId shouldBe 0
        }
    })
