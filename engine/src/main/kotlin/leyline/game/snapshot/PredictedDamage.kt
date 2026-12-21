package leyline.game.snapshot

import forge.game.ability.AbilityUtils
import forge.game.ability.ApiType
import forge.game.spellability.SpellAbility
import leyline.game.data.AbilityInfo
import leyline.game.data.CardRepository

/**
 * The damage a stack object's `PredictedDirectDamage` row shows.
 *
 * The client card database marks the abilities that get the row (`NumericAid`
 * [AbilityInfo.NUMERIC_AID_DAMAGE]): for a spell, one of its spell-effect
 * abilities; for an ability on the stack, that ability. The amount is Forge's
 * own `NumDmg` evaluation for the first damage effect in the ability chain that
 * will apply: its Forge conditions hold and, when it targets, it has targets.
 */
object PredictedDamage {
    private const val SPELL_EFFECT_CATEGORY = 4
    private val damageApis = setOf(ApiType.DealDamage, ApiType.DamageAll)

    fun of(
        sa: SpellAbility?,
        isSpell: Boolean,
        abilityGrpId: Int,
        sourceCardGrpId: Int,
        cards: CardRepository,
    ): Int? {
        if (sa == null || !predicts(isSpell, abilityGrpId, sourceCardGrpId, cards)) return null
        var current: SpellAbility? = sa
        while (current != null) {
            if (current.api in damageApis && current.hasParam("NumDmg") && applies(current)) {
                return AbilityUtils.calculateAmount(current.hostCard, current.getParam("NumDmg"), current)
            }
            current = current.subAbility
        }
        return null
    }

    private fun applies(sa: SpellAbility): Boolean = sa.metConditions() && (!sa.usesTargeting() || !sa.targets.isEmpty())

    private fun predicts(
        isSpell: Boolean,
        abilityGrpId: Int,
        sourceCardGrpId: Int,
        cards: CardRepository,
    ): Boolean {
        if (!isSpell) return cards.findAbilityInfo(abilityGrpId)?.numericAid == AbilityInfo.NUMERIC_AID_DAMAGE
        val card = cards.findByGrpId(sourceCardGrpId) ?: return false
        return card.abilityIds.any { (id, _) ->
            cards.findAbilityInfo(id)?.let {
                it.category == SPELL_EFFECT_CATEGORY && it.numericAid == AbilityInfo.NUMERIC_AID_DAMAGE
            } == true
        }
    }
}
