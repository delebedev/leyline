package leyline.game.data

/**
 * Rules text of a spell or activated ability line whose script carries no description.
 * [forgeText] is the description Forge writes while it builds the line (a keyword action:
 * Adapt, Monstrosity, Bolster, Support, Populate), from [ForgeAbilityDescriptions], followed
 * by the line's described subabilities, as on Forge's stack. A line Forge leaves undescribed
 * reads as its described subabilities joined, and a spell line
 * without one as the card's rules text: for a permanent spell only the paragraph about
 * casting it (an additional cost), else its first.
 *
 * [variables] resolves the face's SVars; returns null when the line has a description
 * of its own or is not a spell or activated ability.
 */
internal fun composedAbilityText(
    params: Map<String, String>,
    variables: Map<String, String>,
    printedText: String,
    forgeText: String?,
): String? {
    if (!needsComposedText(params)) return null
    val subabilities = subabilityDescription(params, variables)
    if (forgeText != null) return listOfNotNull(forgeText, subabilities).joinToString(" ")
    return subabilities ?: spellText(params, printedText)
}

/** A spell or activated ability line whose script carries no description of its own. */
internal fun needsComposedText(params: Map<String, String>): Boolean =
    DESCRIPTION_KEYS.none(params::containsKey) && listOf("AB", "SP").any(params::containsKey)

private val DESCRIPTION_KEYS = listOf("SpellDescription", "TriggerDescription", "Description")

private fun subabilityDescription(
    params: Map<String, String>,
    variables: Map<String, String>,
): String? =
    generateSequence(params) { variables[it["SubAbility"]]?.let(::parseParams) }
        .drop(1)
        .take(MAX_CHAIN)
        .mapNotNull { it["SpellDescription"] }
        .toList()
        .takeIf { it.isNotEmpty() }
        ?.joinToString(" ")

private fun spellText(
    params: Map<String, String>,
    printedText: String,
): String? {
    if (!params.containsKey("SP") || printedText.isBlank()) return null
    if (params["SP"]?.startsWith("Permanent") != true) return printedText
    val paragraphs = printedText.split("\\n", "\n").map(String::trim).filter(String::isNotEmpty)
    return paragraphs.firstOrNull { "this spell" in it } ?: paragraphs.firstOrNull()
}

private const val MAX_CHAIN = 16
