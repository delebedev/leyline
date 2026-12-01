package leyline.mechanics.additionalcost

internal const val TITANIA = "Titania, Rugged Rumbler"

/** [titaniaPuzzle] as a full puzzle file, for boards loaded through the puzzle parser. */
internal fun titaniaPuzzleFile(
    zone: String,
    hand: String = "Grizzly Bears",
    battlefield: String = "Forest;Forest;Forest;Forest;Forest",
    commanderCasts: Int = 0,
    counters: String = "",
): String =
    "[metadata]\nName:Additional-cost choice\nGoal:Win\nTurns:3\n[state]\n" +
        titaniaPuzzle(zone, hand, battlefield, commanderCasts, counters)

/**
 * Titania, whose additional cost is "discard a card or pay {2}", in [zone] (a puzzle zone name such as
 * `command`), with [hand] and [battlefield] as `;`-separated card lists and [counters] as player counters.
 */
internal fun titaniaPuzzle(
    zone: String,
    hand: String = "Grizzly Bears",
    battlefield: String = "Forest;Forest;Forest;Forest;Forest",
    commanderCasts: Int = 0,
    counters: String = "",
): String {
    val marker =
        when {
            zone != "command" -> ""
            commanderCasts > 0 -> "|IsCommander|CommanderCast:$commanderCasts"
            else -> "|IsCommander"
        }
    val handCards = (if (zone == "hand") listOf(TITANIA) else emptyList()) + listOfNotNull(hand.ifEmpty { null })
    val handLine = if (handCards.isEmpty()) "" else "humanhand=${handCards.joinToString(";")}"
    return """
        ActivePlayer=Human
        ActivePhase=Main1
        HumanLife=40
        AILife=40
        ${if (counters.isEmpty()) "" else "humancounters=$counters"}
        human$zone=$TITANIA$marker
        $handLine
        humanbattlefield=$battlefield
        humanlibrary=Forest;Forest;Forest
        ailibrary=Island;Island;Island
        """.trimIndent()
}
