package leyline.behavior.puzzles

import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import leyline.bridge.bootstrap.GameBootstrap
import leyline.testkit.SessionTest
import leyline.testkit.TestCardRegistry

/** A `Card.named` goal target matches the permanent, so meeting the goal wins the puzzle. */
class PuzzleGoalWinTest :
    SessionTest({

        beforeSpec {
            GameBootstrap.initializeCardDatabase(quiet = true)
            TestCardRegistry.ensureRegistered()
        }

        session(
            "playing the specified permanent wins the puzzle",
            puzzleFile = "data/puzzles/llanowar-elves-mana.pzl",
        ) {
            castSpellByName("Grizzly Bears").shouldBeTrue()
            passUntil(maxPasses = 8) { isGameOver() }

            human.outcome?.hasWon() shouldBe true
        }
    })
