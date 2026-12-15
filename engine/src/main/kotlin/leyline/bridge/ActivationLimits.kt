package leyline.bridge

import forge.game.ability.AbilityUtils
import forge.game.card.Card
import forge.game.spellability.SpellAbility
import forge.game.staticability.StaticAbilityNumLoyaltyAct

/** Forge's scripted per-turn ceiling, for activation display fields. */
internal fun SpellAbility.perTurnActivationLimit(): Int? =
    restrictions.limitToCheck?.let { AbilityUtils.calculateAmount(hostCard, it, this) }

/** Display the shared allowance using Forge's use count and reported grants. */
internal fun Card.displayLoyaltyActivationsRemaining(): Int? {
    val used = planeswalkerAbilityActivated
    val doubled = StaticAbilityNumLoyaltyAct.limitIncrease(this)
    val additional =
        spellAbilities
            .asSequence()
            .filter { it.isPwAbility }
            .maxOfOrNull { StaticAbilityNumLoyaltyAct.additionalActivations(this, it) } ?: 0
    // Forge tracks which allowance covered the second use. If doubling appeared after
    // that use, overlapping grants do not give a reliable object-level display count.
    if (doubled && additional > 0 && used >= 2 && !planeswalkerActivationLimitUsed()) return null
    val allowance = (if (doubled) 2 else 1) + additional
    return (allowance - used).takeIf { it > 0 }
}
