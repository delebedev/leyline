package leyline.behavior.puzzles

import forge.card.CardType
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import leyline.bridge.bootstrap.GameBootstrap
import leyline.testkit.SessionTest
import leyline.testkit.TestCardRegistry
import java.nio.file.Path
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readLines

/**
 * A puzzle's `Targets` value becomes the `ValidCard` filter of its goal trigger.
 * Forge reads the part before the first `.` as a card type, so a bare card name
 * never matches and the goal can only end in the turn-limit loss.
 */
class PuzzleGoalTargetsTest :
    SessionTest({

        beforeSpec {
            GameBootstrap.initializeCardDatabase(quiet = true)
            TestCardRegistry.ensureRegistered()
        }

        test("every puzzle goal target names a Forge type, not a card") {
            val bareNames =
                Path
                    .of(System.getProperty("leyline.content.root", "."), "data/puzzles")
                    .listDirectoryEntries("*.pzl")
                    .sorted()
                    .flatMap { file ->
                        file
                            .readLines()
                            .filter { it.startsWith("Targets:") }
                            .flatMap { it.removePrefix("Targets:").split(',') }
                            .map(String::trim)
                            .filterNot { isForgeType(it.removePrefix("!").substringBefore('.')) }
                            .map { "${file.fileName}: $it" }
                    }
            bareNames.shouldBeEmpty()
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

private fun isForgeType(type: String): Boolean =
    type in setOf("Card", "card", "Permanent", "Spell", "Any") || CardType.isACardType(type) || CardType.isASubType(type)
