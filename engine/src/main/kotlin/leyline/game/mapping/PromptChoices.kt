package leyline.game.mapping

import leyline.bridge.handoff.GraveyardExileFilter

/** Request-specific choices that depend on more than the ID alone. */
object PromptChoices {
    /**
     * Free-cast offers worded for one granting ability: Dreadhorde Arcanist's attack trigger, Daring
     * Waverider's enters trigger and Mad Wizard's Lair. Keyed by ability, because each wording names
     * that card's own restriction (its power, mana value 4, "one of them"), which no script parameter
     * separates from play effects worded otherwise.
     */
    private val FREE_CAST_BY_ABILITY =
        mapOf(
            133064 to PromptIds.FREE_CAST_ARCANIST,
            173876 to PromptIds.FREE_CAST_WAVERIDER,
            146081 to PromptIds.FREE_CAST_WIZARDS_LAIR,
        )

    /** The prompt of the offer to cast a card without paying its mana cost, granted by [abilityGrpId]. */
    fun freeCastOffer(abilityGrpId: Int): Int = FREE_CAST_BY_ABILITY[abilityGrpId] ?: PromptIds.FREE_CAST_FROM_REVEAL

    val LEARN = setOf(PromptIds.LEARN_LESSON_OR_DISCARD, PromptIds.LEARN_LESSON_ONLY, PromptIds.LEARN_DISCARD_ONLY)

    private val EXILE_CARDS =
        mapOf(
            1 to PromptIds.EXILE_ONE_CARD,
            2 to PromptIds.EXILE_TWO_CARDS,
            3 to PromptIds.EXILE_THREE_CARDS,
        )
    private val EXILE_OTHER_CARDS =
        mapOf(
            2 to PromptIds.EXILE_TWO_OTHER_CARDS,
            3 to PromptIds.EXILE_THREE_OTHER_CARDS,
            4 to PromptIds.EXILE_FOUR_OTHER_CARDS,
            5 to PromptIds.EXILE_FIVE_OTHER_CARDS,
            6 to PromptIds.EXILE_SIX_OTHER_CARDS,
            7 to PromptIds.EXILE_SEVEN_OTHER_CARDS,
            8 to PromptIds.EXILE_EIGHT_OTHER_CARDS,
        )

    private val EXILE_CREATURES =
        mapOf(
            1 to PromptIds.EXILE_ONE_CREATURE,
            3 to PromptIds.EXILE_THREE_CREATURES,
        )
    private val EXILE_OTHER_CREATURES = mapOf(1 to PromptIds.EXILE_ONE_OTHER_CREATURE)

    /** Variable payments (delve) and unsupported counts must not advertise a fixed amount. */
    fun graveyardExile(
        min: Int,
        max: Int,
        filter: GraveyardExileFilter?,
    ): Int {
        if (min != max) return PromptIds.CHOOSE_OPTIONS
        val prompts =
            when (filter) {
                GraveyardExileFilter.Card -> EXILE_CARDS
                GraveyardExileFilter.OtherCard -> EXILE_OTHER_CARDS
                GraveyardExileFilter.Creature -> EXILE_CREATURES
                GraveyardExileFilter.OtherCreature -> EXILE_OTHER_CREATURES
                null -> return PromptIds.CHOOSE_OPTIONS
            }
        return prompts[min] ?: PromptIds.CHOOSE_OPTIONS
    }
}
