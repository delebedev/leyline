package leyline.tooling.offerdiff

import forge.game.zone.ZoneType

/**
 * One seeded state of the play probe: the card under test in one zone of the
 * card-pool board ([CardPoolOfferDiff.puzzle]), with optional puzzle modifiers on
 * that card and companion cards added to other puzzle zones.
 *
 * Companions put a copy source, a token or a granting effect on the board with
 * the card under test. Each is a puzzle key and its entries in puzzle card syntax,
 * such as `humanbattlefield` to `Craw Wurm` or `T:the_blackjack`. They go before
 * the board's own entries for that key, so library companions are on top. A
 * `first=<card>` field names a companion whose first offered play is taken and
 * settled before the card under test's plays.
 */
internal data class PlayProbeState(
    val card: String,
    val zone: ZoneType,
    /** Puzzle modifiers on the card under test, such as `Counters:STORAGE=2`. */
    val cardTags: List<String> = emptyList(),
    val companions: List<Pair<String, List<String>>> = emptyList(),
    /**
     * Companions whose first offered play is taken and settled, in order, before
     * the card under test's plays: a granting effect that must resolve first.
     */
    val first: List<String> = emptyList(),
) {
    /**
     * The zone column of a gap key: the zone, then the state's modifiers and
     * companions, so two states of one card in one zone keep apart.
     */
    val zoneLabel: String
        get() {
            val extras =
                listOfNotNull(cardTags.takeIf { it.isNotEmpty() }?.let { "self=${it.joinToString("+")}" }) +
                    companions.map { (key, entries) -> "$key=${entries.joinToString(";").replace('|', '+')}" } +
                    first.map { "first=$it" }
            return if (extras.isEmpty()) zone.name else "${zone.name} with ${extras.joinToString(", ")}"
        }

    /** The card-pool board for this state, with the card's modifiers and the companions added. */
    fun puzzle(counters: Map<String, Int> = emptyMap()): String {
        val spec = (listOf(card) + cardTags).joinToString("|")
        val lines =
            CardPoolOfferDiff
                .puzzle(spec, zone, counters)
                .lines()
                // The puzzle goal ends the game after its last turn. A row plays into its next own turn and may take
                // a follow-up there, so the limit stays well clear of every row.
                .map { if (it.startsWith("Turns:")) "Turns:$TURNS" else it }
                .toMutableList()
        for ((key, entries) in companions) {
            val index = lines.indexOfFirst { it.startsWith("$key=") }
            if (index >= 0) {
                val existing = lines[index].substringAfter('=')
                lines[index] = "$key=" + (entries + existing.split(';').filter { it.isNotBlank() }).joinToString(";")
            } else {
                lines += "$key=${entries.joinToString(";")}"
            }
        }
        // A play that draws or mills several cards must not deck either player.
        for (key in LIBRARIES) {
            val index = lines.indexOfFirst { it.startsWith("$key=") }
            val entries = if (index >= 0) lines[index].substringAfter('=').split(';').filter { it.isNotBlank() } else emptyList()
            val padded = "$key=" + (entries + List((LIBRARY_SIZE - entries.size).coerceAtLeast(0)) { "Island" }).joinToString(";")
            if (index >= 0) lines[index] = padded else lines += padded
        }
        return lines.joinToString("\n")
    }

    companion object {
        private const val FIELD = "::"
        private const val TURNS = 20
        private const val LIBRARY_SIZE = 20
        private val LIBRARIES = listOf("humanlibrary", "ailibrary")

        /**
         * Reads a states file: one state per line,
         * `<card>[|<modifier>...] :: <zone> [:: <key>=<entry>;<entry>]... [:: first=<card>]...`.
         * Blank lines and lines starting with `#` are skipped.
         */
        fun parse(lines: List<String>): List<PlayProbeState> =
            lines
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .map { line ->
                    val fields = line.split(FIELD).map { it.trim() }
                    require(fields.size >= 2) { "state needs a card and a zone: $line" }
                    val spec = fields[0].split('|').map { it.trim() }
                    val zone =
                        CardPoolOfferDiff.DEFAULT_ZONES.firstOrNull { it.name.equals(fields[1], ignoreCase = true) }
                            ?: throw IllegalArgumentException("unsupported zone ${fields[1]}: $line")
                    val (firstFields, companionFields) = fields.drop(2).partition { it.startsWith("first=") }
                    val companions =
                        companionFields.map { field ->
                            val key = field.substringBefore('=', "").trim()
                            require(key.matches(PUZZLE_KEY)) { "companion needs <puzzle key>=<cards>: $field" }
                            key to
                                field
                                    .substringAfter('=')
                                    .split(';')
                                    .map { it.trim() }
                                    .filter { it.isNotEmpty() }
                        }
                    PlayProbeState(spec.first(), zone, spec.drop(1), companions, firstFields.map { it.substringAfter('=').trim() })
                }

        private val PUZZLE_KEY = Regex("(human|ai)(hand|battlefield|graveyard|exile|library|command)")
    }
}
