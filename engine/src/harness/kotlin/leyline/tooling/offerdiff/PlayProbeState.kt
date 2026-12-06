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
 * the board's own entries for that key, so library companions are on top.
 */
internal data class PlayProbeState(
    val card: String,
    val zone: ZoneType,
    /** Puzzle modifiers on the card under test, such as `Counters:STORAGE=2`. */
    val cardTags: List<String> = emptyList(),
    val companions: List<Pair<String, List<String>>> = emptyList(),
) {
    /**
     * The zone column of a gap key: the zone, then the state's modifiers and
     * companions, so two states of one card in one zone keep apart.
     */
    val zoneLabel: String
        get() {
            val extras =
                listOfNotNull(cardTags.takeIf { it.isNotEmpty() }?.let { "self=${it.joinToString("+")}" }) +
                    companions.map { (key, entries) -> "$key=${entries.joinToString(";").replace('|', '+')}" }
            return if (extras.isEmpty()) zone.name else "${zone.name} with ${extras.joinToString(", ")}"
        }

    /** The card-pool board for this state, with the card's modifiers and the companions added. */
    fun puzzle(counters: String?): String {
        val spec = (listOf(card) + cardTags).joinToString("|")
        val lines = CardPoolOfferDiff.puzzle(spec, zone, counters).lines().toMutableList()
        for ((key, entries) in companions) {
            val index = lines.indexOfFirst { it.startsWith("$key=") }
            if (index >= 0) {
                val existing = lines[index].substringAfter('=')
                lines[index] = "$key=" + (entries + existing.split(';').filter { it.isNotBlank() }).joinToString(";")
            } else {
                lines += "$key=${entries.joinToString(";")}"
            }
        }
        return lines.joinToString("\n")
    }

    companion object {
        private const val FIELD = "::"

        /**
         * Reads a states file: one state per line, `<card>[|<modifier>...] :: <zone> [:: <key>=<entry>;<entry>]...`.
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
                    val companions =
                        fields.drop(2).map { field ->
                            val key = field.substringBefore('=', "").trim()
                            require(key.matches(PUZZLE_KEY)) { "companion needs <puzzle key>=<cards>: $field" }
                            key to
                                field
                                    .substringAfter('=')
                                    .split(';')
                                    .map { it.trim() }
                                    .filter { it.isNotEmpty() }
                        }
                    PlayProbeState(spec.first(), zone, spec.drop(1), companions)
                }

        private val PUZZLE_KEY = Regex("(human|ai)(hand|battlefield|graveyard|exile|library|command)")
    }
}
