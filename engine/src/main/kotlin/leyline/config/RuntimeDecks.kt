package leyline.config

import kotlinx.serialization.Serializable
import leyline.domain.deck.DeckSource
import java.util.concurrent.ConcurrentHashMap

const val TEAM_COMMANDER = "commander-2hg"
const val ARCHENEMY_COMMANDER = "commander-archenemy"

@Serializable
data class RuntimeMatchConfig(
    val matchId: String,
    /** Seat 1 (human) deck override; realized via [leyline.bridge.bootstrap.DeckLoader]. */
    val seat1: DeckSource? = null,
    /** Seat 2 (AI) deck override; realized via [leyline.bridge.bootstrap.DeckLoader]. */
    val seat2: DeckSource? = null,
    /** Forge variant for a runtime-started match; null keeps the configured default. */
    val gameVariant: String? = null,
    /** Per-match random seed; null keeps the process setting. */
    val seed: Long? = null,
    /** Configured puzzle identity. This is never a filesystem path. */
    val puzzle: String? = null,
    /** Inline challenge definition, resolved before the match loading seam. */
    val puzzleDefinition: PuzzleDefinition? = null,
    /** Seats 1 and 2 are people. Hosts that seat more people name them in [people]. */
    val humanVsHuman: Boolean = false,
    /** Decks of seats 3 and 4 of a Commander table, played or watched. Their seats are AI unless [people] names them. */
    val additionalAiDecks: List<DeckSource> = emptyList(),
    /**
     * Seats played by people; the rest are AI. When anyone plays, seat 1 does. Empty is a game only the AI plays,
     * which the client on seat 1 watches.
     */
    val people: Set<Int> = if (humanVsHuman) setOf(1, 2) else setOf(1),
) {
    init {
        require(seed == null || seed >= 0) { "seed must be non-negative, got $seed" }
        val isPuzzle = puzzle != null || puzzleDefinition != null
        val everySeatHasADeck = seat1 != null && seat2 != null && !isPuzzle
        require(additionalAiDecks.size <= 2) { "A match supports at most four seats" }
        require(
            (people.isEmpty() || 1 in people) && people.all { it in 1..(2 + additionalAiDecks.size) } && (!humanVsHuman || 2 in people),
        ) {
            "People $people do not fit the seats of this match"
        }
        require(people.isNotEmpty() || !isPuzzle) { "A puzzle needs someone to play it" }
        require(people.size <= 1 || everySeatHasADeck) {
            "Matches between people require a deck for every seat and cannot be puzzles"
        }
        val variant = gameVariant?.trim()?.lowercase()
        require(variant != TEAM_COMMANDER || additionalAiDecks.size == 2) { "Two-Headed Giant needs four decks" }
        if (variant == ARCHENEMY_COMMANDER) {
            require(everySeatHasADeck && additionalAiDecks.size == 2) { "Archenemy Commander needs four decks" }
            require(1 in people && 4 !in people) { "Archenemy Commander needs at least one human hero and an AI boss" }
        }
        val multiplayerCommander = variant in setOf("commander", TEAM_COMMANDER, ARCHENEMY_COMMANDER)
        require(additionalAiDecks.isEmpty() || (everySeatHasADeck && multiplayerCommander)) {
            "Additional decks require a Commander match with a deck for every seat"
        }
        require(puzzle == null || puzzleDefinition == null) { "puzzle and puzzleDefinition are mutually exclusive" }
        val identity = puzzle?.trim()?.removeSuffix(".pzl")
        require(
            identity == null ||
                (
                    identity.isNotEmpty() &&
                        identity != "." &&
                        identity != ".." &&
                        '/' !in identity &&
                        '\\' !in identity
                ),
        ) { "puzzle must be a configured-root identity, not a filesystem path: $puzzle" }
    }
}

@Serializable
data class RuntimeMatchLaunchResponse(
    val matchId: String,
    val wireMatchId: String,
    val accepted: Boolean,
    val config: RuntimeMatchConfig,
)

class RuntimeMatchConfigRegistry {
    private val configs = ConcurrentHashMap<String, RuntimeMatchConfig>()

    fun configure(config: RuntimeMatchConfig): RuntimeMatchLaunchResponse {
        val stored = put(config)
        return RuntimeMatchLaunchResponse(
            matchId = stored.matchId,
            wireMatchId = stored.matchId,
            accepted = true,
            config = stored,
        )
    }

    fun put(config: RuntimeMatchConfig): RuntimeMatchConfig {
        val matchId = config.matchId.trim()
        require(matchId.isNotEmpty()) { "matchId is required" }
        val normalized =
            config.copy(
                matchId = matchId,
                seat1 = config.seat1.normalized(),
                seat2 = config.seat2.normalized(),
                additionalAiDecks = config.additionalAiDecks.map { requireNotNull(it.normalized()) { "Additional AI deck is blank" } },
                gameVariant = config.gameVariant?.trim()?.takeIf { it.isNotEmpty() },
                puzzle = config.puzzle?.trim()?.takeIf { it.isNotEmpty() },
            )
        configs[matchId] = normalized
        return normalized
    }

    /** Trims [DeckSource.ForgeText]; blank-after-trim normalizes to null, same as a blank string field. */
    private fun DeckSource?.normalized(): DeckSource? =
        when (this) {
            is DeckSource.ForgeText -> text.trim().takeIf { it.isNotEmpty() }?.let { DeckSource.ForgeText(it) }
            is DeckSource.Cards -> this
            null -> null
        }

    fun get(matchId: String): RuntimeMatchConfig? = configs[matchId]

    fun remove(matchId: String): RuntimeMatchConfig? = configs.remove(matchId)

    fun clear() = configs.clear()
}
