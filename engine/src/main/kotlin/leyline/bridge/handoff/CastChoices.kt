package leyline.bridge.handoff

import leyline.bridge.types.SelectedAdditionalCost

/**
 * What the player chose for one cast. It travels with the submitted cast and ends with it, so a
 * cancelled cast leaves nothing for a later cast of the same card.
 */
data class CastChoices(
    /** The client row of the spell face the player submitted. */
    val spellGrpId: Int? = null,
    /** The ability row of the optional cost the player accepted. */
    val additionalCostGrpId: Int? = null,
    val selectedCost: SelectedAdditionalCost? = null,
    /** Selected while the graveyard grant is still live, before Forge moves the spell. */
    val flashbackGrpId: Int? = null,
    /** Binary keyword costs answered for this cast, keyed by Forge's keyword name. */
    val keywordCostAnswers: Map<String, Boolean> = emptyMap(),
)

/** The choices of the cast one seat is making. Engine thread only. */
internal class ActiveCast {
    private var choices: CastChoices? = null

    val flashbackGrpId: Int? get() = choices?.flashbackGrpId

    /** Forge may ask more than once during cost preparation. */
    fun keywordCostAnswer(keywordName: String): Boolean? = choices?.keywordCostAnswers?.get(keywordName)

    /** Runs [cast] with its own [choices]; a cast made inside it has its own. */
    fun <T> during(
        choices: CastChoices,
        cast: () -> T,
    ): T {
        val enclosing = this.choices
        this.choices = choices
        return try {
            cast()
        } finally {
            this.choices = enclosing
        }
    }

    fun chooseAdditionalCost(abilityGrpId: Int) {
        choices = choices?.copy(additionalCostGrpId = abilityGrpId)
    }

    /** The choices of the spell just cast; the triggers and copies that follow it get none. */
    fun take(): CastChoices? = choices.also { choices = null }
}
