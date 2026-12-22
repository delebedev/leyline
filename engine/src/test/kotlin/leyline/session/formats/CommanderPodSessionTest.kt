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
    })
