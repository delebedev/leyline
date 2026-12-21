package leyline.bridge.interaction

import forge.game.spellability.SpellAbility
import leyline.game.mapping.PromptIds

/**
 * Discriminator for `SearchReq` picker layout selection — different
 * `promptId` values drive different client picker UIs, and the
 * discriminator is purely SA-shape, not card-text.
 */
object SearchShape {
    /**
     * True when the SA is a typecycling/landcycling/basiccycling-shape
     * library search — `AB$ ChangeZone | Origin$ Library | Destination$
     * Hand | ChangeType$ <type>` with the type narrower than `Card`.
     *
     * Picker layout: highlight every valid candidate face-up, click-to-pick
     * (no separate Submit). Driven by `PromptIds.SEARCH_TYPECYCLING`.
     *
     * Generic library tutors (Diabolic Tutor, Sylvan Ranger) — wider
     * `ChangeType` or no type filter — fall through to `promptId`.
     */
    fun isTypeCycling(sa: SpellAbility?): Boolean {
        if (sa == null) return false
        if (!sa.hasParam("Origin") || sa.getParam("Origin") != "Library") return false
        if (!sa.hasParam("Destination") || sa.getParam("Destination") != "Hand") return false
        if (!sa.hasParam("ChangeType")) return false
        return sa.getParam("ChangeType") != "Card"
    }

    /**
     * The prompt naming what a search other than typecycling looks for: a basic land
     * card (every alternative is a basic land of some type), a creature card, or any card.
     * Narrower filters (a named card, a mana value) take the broadest of these that stays true.
     */
    fun promptId(changeType: String?): Int {
        val alternatives = changeType?.split(',')?.map(String::trim).orEmpty()
        val type = alternatives.singleOrNull().orEmpty()
        return when {
            alternatives.isNotEmpty() && alternatives.all(::isBasicLand) -> PromptIds.SEARCH_BASIC_LAND
            type == "Creature" || type.startsWith("Creature.") -> PromptIds.SEARCH_CREATURE
            else -> PromptIds.SEARCH_CARD
        }
    }

    private fun isBasicLand(alternative: String): Boolean {
        val parts = alternative.split('.', '+')
        return parts.first() in LAND_TYPES && "Basic" in parts.drop(1)
    }

    private val LAND_TYPES = setOf("Land", "Plains", "Island", "Swamp", "Mountain", "Forest", "Wastes")
}
