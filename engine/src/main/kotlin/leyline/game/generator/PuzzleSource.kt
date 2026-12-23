package leyline.game.generator

import forge.gamemodes.puzzle.Puzzle
import forge.util.FileSection
import leyline.bridge.bootstrap.ForgeCatalog
import leyline.config.PuzzleDefinition

/**
 * Loads Forge `.pzl` puzzles from text or a classpath resource.
 *
 * Lightweight: no DB dependency (unlike forge-web's PuzzleLoader which uses Exposed).
 * Parses via Forge's [FileSection.parseSections] and constructs a [Puzzle] object.
 */
object PuzzleSource {
    /** Keep raw puzzle identity and content independent of Forge. */
    fun definitionFromText(
        content: String,
        name: String = "inline",
    ): PuzzleDefinition = PuzzleDefinition(name, content)

    /** Parse a puzzle definition into Forge after localization is ready. */
    fun load(definition: PuzzleDefinition): Puzzle {
        ForgeCatalog.initializeLocalization()
        val sections = FileSection.parseSections(definition.content.lines())
        return TablePuzzle(sections, definition.identity, playerCount(sections))
    }

    internal fun playerCount(definition: PuzzleDefinition): Int = playerCount(FileSection.parseSections(definition.content.lines()))

    private fun playerCount(sections: Map<String, List<String>>): Int {
        val count =
            sections["metadata"]
                .orEmpty()
                .firstOrNull { it.substringBefore(':').trim().equals("Players", ignoreCase = true) }
                ?.substringAfter(':')
                ?.trim()
                ?.toInt() ?: 2
        require(count in 2..4) { "A puzzle must have between two and four seats" }
        return count
    }

    internal class TablePuzzle(
        sections: Map<String, List<String>>,
        identity: String,
        val playerCount: Int,
    ) : Puzzle(sections, identity, false)

    /** Parse a puzzle from raw `.pzl` content string. */
    fun loadFromText(
        content: String,
        name: String = "inline",
    ): Puzzle = load(definitionFromText(content, name))

    /** Create a definition from a classpath resource (normally a test-private fixture). */
    fun definitionFromResource(resourcePath: String): PuzzleDefinition {
        if (resourcePath.startsWith("data/puzzles/")) {
            return PuzzleLibrary.fromConfiguredContentRoot().require(resourcePath.removePrefix("data/puzzles/"))
        }
        val stream =
            PuzzleSource::class.java.classLoader.getResourceAsStream(resourcePath)
                ?: error("Puzzle resource not found: $resourcePath")
        val content = stream.bufferedReader().use { it.readText() }
        val name = resourcePath.substringAfterLast('/').removeSuffix(".pzl")
        return definitionFromText(content, name)
    }

    /** Load a puzzle from a classpath resource (e.g. test resources). */
    fun loadFromResource(resourcePath: String): Puzzle = load(definitionFromResource(resourcePath))

    /**
     * Extract metadata from `.pzl` content without constructing a full [Puzzle].
     * Useful for display/logging.
     */
    fun parseMetadata(content: String): PuzzleMetadata {
        val lines = content.lines()
        val sections = FileSection.parseSections(lines)
        val meta = sections["metadata"] ?: emptyList()
        var name: String? = null
        var goal: String? = null
        var turns: Int? = null
        var difficulty: String? = null
        var description: String? = null
        for (line in meta) {
            val parts = line.split(":", limit = 2)
            if (parts.size < 2) continue
            when (parts[0].trim().lowercase()) {
                "name" -> name = parts[1].trim()
                "goal" -> goal = parts[1].trim()
                "turns" -> turns = parts[1].trim().toIntOrNull()
                "difficulty" -> difficulty = parts[1].trim().ifBlank { null }
                "description" -> description = parts[1].trim().ifBlank { null }
            }
        }
        return PuzzleMetadata(
            name = name ?: "Unknown Puzzle",
            goal = goal,
            turns = turns,
            difficulty = difficulty,
            description = description,
        )
    }

    /**
     * Names of the cards marked `IsCommander` in a puzzle's `[state]`, per side,
     * without constructing a [Puzzle]: the match-created push needs them before the game exists.
     */
    fun commanderNames(content: String): PuzzleCommanders {
        val state = FileSection.parseSections(content.lines())["state"].orEmpty()

        fun side(prefix: String) =
            state
                .filter { it.trim().startsWith(prefix, ignoreCase = true) && "=" in it }
                .flatMap { it.substringAfter('=').split(';') }
                .map { entry -> entry.split('|').map(String::trim) }
                .filter { parts -> parts.drop(1).any { it.equals("IsCommander", ignoreCase = true) } }
                .map { it.first() }
        return PuzzleCommanders(human = side("human"), ai = side("ai"))
    }

    data class PuzzleCommanders(
        val human: List<String>,
        val ai: List<String>,
    )

    data class PuzzleMetadata(
        val name: String,
        val goal: String?,
        val turns: Int?,
        val difficulty: String?,
        val description: String? = null,
    )
}
