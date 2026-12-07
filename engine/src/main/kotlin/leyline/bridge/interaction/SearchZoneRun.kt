package leyline.bridge.interaction

import forge.game.player.PlayerActionConfirmMode
import forge.game.spellability.SpellAbility
import forge.game.zone.ZoneType

/**
 * Answers the rest of Forge's question run for one search over the library and alternative
 * zones, from the zones the player chose once.
 *
 * Forge asks whether to search the library, then about each alternative zone in
 * `OriginAlternative$` order until the remaining zones are settled (it may stop before the
 * last one), then, when the search is optional, whether to search the zones it settled on.
 * Answering each alternative-zone question with "is it chosen" and the optional question
 * with "is any zone chosen" makes Forge search exactly the chosen zones.
 *
 * One run per controller; it is owned and used on the engine thread.
 */
internal class SearchZoneRun {
    private var ability: SpellAbility? = null
    private val alternativeAnswers = ArrayDeque<Boolean>()
    private var optionalAnswer: Boolean? = null

    /** Starts the run for [sa] and returns the answer to its first question, about the library. */
    fun start(
        sa: SpellAbility,
        plan: ConfirmActionPlan.SearchZones,
        chosen: Set<ZoneType>,
    ): Boolean {
        ability = sa
        alternativeAnswers.clear()
        alternativeAnswers.addAll(plan.alternatives.map { it in chosen })
        optionalAnswer = chosen.isNotEmpty().takeIf { plan.optional }
        return ZoneType.Library in chosen
    }

    /**
     * The answer to a later question of the run of [sa], or null when it is not part of one.
     * The library question opens a new run, so a run never outlives the resolution that
     * started it, even when Forge resolves the same ability object again.
     */
    fun answer(
        sa: SpellAbility?,
        mode: PlayerActionConfirmMode?,
        message: String?,
    ): Boolean? {
        if (sa == null || sa !== ability || ForgeMessages.isSearchLibrary(message)) return null
        return if (mode == PlayerActionConfirmMode.ChangeZoneFromAltSource) {
            alternativeAnswers.removeFirstOrNull()
        } else if (mode == PlayerActionConfirmMode.ChangeZoneGeneral) {
            optionalAnswer.also { ability = null }
        } else {
            null
        }
    }
}
