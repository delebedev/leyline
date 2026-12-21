package leyline.bridge.interaction

import leyline.game.mapping.PromptIds

/** The `SearchReq` prompt, chosen from the search's `ChangeType` shape, never by card. */
object SearchShape {
    /**
     * The prompt naming what a search looks for, whether a typecycling ability, a tutor to hand
     * or a search onto the battlefield: one land type (an Island card, a basic Plains card), a basic
     * land card (every alternative is a basic land of some type), a creature card, or any card.
     * Narrower filters (a named card, a mana value) take the broadest of these that stays true.
     * A land type whose prompt is not known to be used for searches falls back to the same rule.
     */
    fun promptId(changeType: String?): Int {
        val alternatives = changeType?.split(',')?.map(String::trim).orEmpty()
        val type = alternatives.singleOrNull().orEmpty()
        val parts = type.split('.', '+')
        val typePrompt =
            parts
                .singleOrNull { it in LAND_TYPES && it != "Land" }
                ?.takeIf { parts.first() in LAND_TYPES || parts.first() == "Card" }
                ?.let { (if ("Basic" in parts) BASIC_LAND_TYPE_PROMPTS else LAND_TYPE_PROMPTS)[it] }
        return when {
            typePrompt != null -> typePrompt
            isBasicLandSearch(changeType) -> PromptIds.SEARCH_BASIC_LAND
            type == "Creature" || type.startsWith("Creature.") -> PromptIds.SEARCH_CREATURE
            else -> PromptIds.SEARCH_CARD
        }
    }

    /** True when every alternative the search accepts is a basic land, of any or of one land type. */
    fun isBasicLandSearch(changeType: String?): Boolean {
        val alternatives = changeType?.split(',')?.map(String::trim).orEmpty()
        return alternatives.isNotEmpty() && alternatives.all(::isBasicLand)
    }

    private fun isBasicLand(alternative: String): Boolean {
        val parts = alternative.split('.', '+')
        // Basic landcycling searches for `Basic`.
        return alternative == "Basic" || parts.first() in LAND_TYPES && "Basic" in parts.drop(1)
    }

    private val LAND_TYPES = setOf("Land", "Plains", "Island", "Swamp", "Mountain", "Forest", "Wastes")

    private val LAND_TYPE_PROMPTS =
        mapOf(
            "Island" to PromptIds.SEARCH_ISLAND,
            "Swamp" to PromptIds.SEARCH_SWAMP,
            "Mountain" to PromptIds.SEARCH_MOUNTAIN,
        )

    private val BASIC_LAND_TYPE_PROMPTS = mapOf("Plains" to PromptIds.SEARCH_BASIC_PLAINS)
}
