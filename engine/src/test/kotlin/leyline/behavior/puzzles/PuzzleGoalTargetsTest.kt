package leyline.behavior.puzzles

import forge.card.CardType
import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import leyline.UnitTag
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.readText

/**
 * Forge turns a puzzle's `Goal` and `Targets` into the goal trigger. It reads the
 * part of each target before the first `.` as a card type, so a bare card name
 * never matches, and it ignores `Targets` for goals outside its target-bearing
 * list. Either mistake leaves a goal that can never be met.
 */
class PuzzleGoalTargetsTest :
    FunSpec({
        tags(UnitTag)

        test("every puzzle goal reads its targets and names them by Forge type") {
            val root = Path.of(System.getProperty("leyline.content.root", "."))
            val puzzles =
                Files
                    .walk(root.resolve("data/puzzles"))
                    .use {
                        it
                            .filter { p ->
                                p.extension == "pzl"
                            }.toList()
                    }.map { it to it.readText() } +
                    listOf("test", "simClientTest", "forgeCatalogTest", "acceptanceTest")
                        .flatMap { sourceSet ->
                            Files.walk(root.resolve("engine/src/$sourceSet")).use { paths ->
                                paths.filter { it.extension == "pzl" || it.extension == "kt" }.toList()
                            }
                        }.flatMap { path -> puzzleTexts(path.readText(), kotlin = path.extension == "kt").map { path to it } }

            puzzles.flatMap { (path, text) -> goalProblems(text).map { "${root.relativize(path)}: $it" } }.shouldBeEmpty()
        }

        test("bare card names, mismatched goals and missing targets are reported") {
            assertSoftly {
                goalProblems("Goal:Play the Specified Permanent\nTargets:Grizzly Bears") shouldContainExactly
                    listOf("target Grizzly Bears is not a Forge type")
                goalProblems("Goal:Return Specified Creature\n targets : Card.namedGrizzly Bears") shouldContainExactly
                    listOf("goal 'Return Specified Creature' ignores Targets")
                goalProblems("Goal:Play the Specified Permanent") shouldContainExactly
                    listOf("goal 'Play the Specified Permanent' needs Targets")
                goalProblems("Goal:Destroy Specified Creatures\nTargets:Creature.OppCtrl,!Card.namedIsland").shouldBeEmpty()
            }
        }
    })

/** Forge goals that install a trigger from `Targets`; every other goal ignores it. */
private val TARGET_GOALS =
    setOf(
        "destroy specified permanents",
        "destroy specified creatures",
        "remove specified permanents from the battlefield",
        "kill specified creatures",
        "put the specified permanent on the battlefield",
        "play the specified permanent",
        "gain control of specified permanents",
    )

/** Goals Forge skips entirely, with an error, when `Targets` is absent. */
private val TARGET_REQUIRED_GOALS = setOf("put the specified permanent on the battlefield", "play the specified permanent")

private val NON_TYPE_RESTRICTIONS = setOf("Card", "card", "Permanent", "Spell", "Any")

/**
 * Subtype lists load with the card database, which this unit lane does not start. Basic land
 * types are listed here; write other subtypes under a core type, such as `Creature.Goblin`.
 */
private val BASIC_LAND_TYPES = setOf("Plains", "Island", "Swamp", "Mountain", "Forest")

private fun puzzleTexts(
    source: String,
    kotlin: Boolean,
): List<String> =
    if (!kotlin) {
        listOf(source)
    } else {
        Regex(
            "\"\"\"(.*?)\"\"\"",
            RegexOption.DOT_MATCHES_ALL,
        ).findAll(source).map { it.groupValues[1] }.filter { "[metadata]" in it }.toList()
    }

private fun goalProblems(text: String): List<String> {
    val metadata =
        text.lineSequence().map(String::trim).mapNotNull { line ->
            line.indexOf(':').takeIf { it > 0 }?.let { line.substring(0, it).trim().lowercase() to line.substring(it + 1).trim() }
        }
    val goal = metadata.firstOrNull { it.first == "goal" }?.second ?: return emptyList()
    val targets =
        metadata
            .filter { it.first == "targets" }
            .flatMap { it.second.split(',') }
            .map(String::trim)
            .toList()
    return buildList {
        if (targets.isNotEmpty() && goal.lowercase() !in TARGET_GOALS) add("goal '$goal' ignores Targets")
        if (targets.isEmpty() && goal.lowercase() in TARGET_REQUIRED_GOALS) add("goal '$goal' needs Targets")
        targets.filterNot { isForgeType(it.removePrefix("!").substringBefore('.')) }.forEach { add("target $it is not a Forge type") }
    }
}

private fun isForgeType(type: String): Boolean =
    type in NON_TYPE_RESTRICTIONS || CardType.isACardType(type) || CardType.isASupertype(type) || type in BASIC_LAND_TYPES
