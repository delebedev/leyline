package leyline.game.data

import leyline.game.codes.KeywordGrpIds

/**
 * Evergreen keywords a card is printed with, by the ability id that carries them.
 * Each is a single shared ability row every printing references, so membership
 * is an integer test rather than a match against ability text. The rows are
 * [KeywordGrpIds]'s, named as cards print them ("Double strike").
 */
object EvergreenKeywords {
    /** Without Protection, whose shared row does not say what it protects from. */
    private val BY_ABILITY_ID: Map<Int, String> =
        KeywordGrpIds.nameById
            .filterValues { it != "Protection" }
            .mapValues { (_, name) -> name.lowercase().replaceFirstChar(Char::uppercase) }

    /** In ability id order. */
    fun of(card: CardData): List<String> {
        val ids = card.abilityIds.mapTo(mutableSetOf()) { it.first }
        return BY_ABILITY_ID.entries.filter { it.key in ids }.map { it.value }
    }

    fun fromAbilityId(abilityId: Int): String? = BY_ABILITY_ID[abilityId]
}
