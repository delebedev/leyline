package leyline.game.data

import forge.StaticData
import forge.game.ability.AbilityFactory
import forge.game.card.Card

/**
 * Rules text of a spell or activated ability line whose script carries no description.
 * Forge writes the description of a keyword action (Adapt, Monstrosity, Bolster, Support,
 * Populate) while it builds the ability, so the line is built on [host] and Forge's own
 * `SpellDescription` is taken. A line Forge leaves undescribed reads as its first
 * described subabilities joined, and a spell line without one as the card's rules text: for a
 * permanent spell only the paragraph about casting it (an additional cost), else its first.
 *
 * [variables] resolves the face's SVars; returns null when the line has a description
 * of its own or is not a spell or activated ability.
 */
internal fun composedAbilityText(
    raw: String,
    params: Map<String, String>,
    variables: Map<String, String>,
    printedText: String,
    host: () -> Card?,
): String? {
    if (DESCRIPTION_KEYS.any(params::containsKey) || listOf("AB", "SP").none(params::containsKey)) return null
    return forgeDescription(raw, host())
        ?: subabilityDescription(params, variables)
        ?: spellText(params, printedText)
}

/** A card with no game for [name]'s printing, to build its abilities on; null when Forge cannot make one. */
internal fun catalogHost(name: String): Card? =
    try {
        Card.fromPaperCard(StaticData.instance().commonCards.getCard(name), null)
    } catch (_: Exception) {
        null
    }

private val DESCRIPTION_KEYS = listOf("SpellDescription", "TriggerDescription", "Description")

private fun forgeDescription(
    raw: String,
    host: Card?,
): String? =
    host?.let {
        try {
            AbilityFactory.getAbility(raw, it).getParam("SpellDescription")
        } catch (_: Exception) {
            null
        }
    }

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
