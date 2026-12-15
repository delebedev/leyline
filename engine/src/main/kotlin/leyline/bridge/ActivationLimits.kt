package leyline.bridge

import forge.game.ability.AbilityUtils
import forge.game.card.Card
import forge.game.spellability.SpellAbility
import forge.game.staticability.StaticAbilityNumLoyaltyAct

/** Forge's scripted per-turn ceiling, for activation display fields. */
internal fun SpellAbility.perTurnActivationLimit(): Int? =
    restrictions.limitToCheck?.let { AbilityUtils.calculateAmount(hostCard, it, this) }

/** One row per planeswalker. A grant can apply to just one of its loyalty abilities. */
internal fun Card.displayLoyaltyActivationsRemaining(): Int? =
    spellAbilities
        .maxOfOrNull { StaticAbilityNumLoyaltyAct.remainingActivations(this, it) }
        ?.takeIf { it > 0 }
