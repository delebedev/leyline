package leyline.bridge.forge

import forge.ai.ComputerUtilMana
import forge.card.mana.ManaCost
import forge.card.mana.ManaCostShard
import forge.game.card.Card
import forge.game.card.CardCollection
import forge.game.card.CardCollectionView
import forge.game.player.Player
import forge.game.spellability.SpellAbility
import forge.game.staticability.StaticAbilityManaRestriction
import leyline.bridge.NonInteractiveScope.Policy

/**
 * Deterministic answers for Forge payment callbacks inside a
 * [leyline.bridge.NonInteractiveScope].
 *
 * QUIET answers "nothing chosen" so cost calculation returns the cost after
 * state-derived modifications only. BEST_EFFORT answers the maximum legal
 * reduction so payability probes see the best case the board allows.
 *
 * BEST_EFFORT chooses the largest deterministic sacrifice reduction for
 * Offering and Emerge. The caller restores Forge's temporary payment state
 * after the probe.
 */
internal object NonInteractiveAnswers {
    fun cardsForConvokeOrImprovise(
        policy: Policy,
        sa: SpellAbility,
        player: Player,
        manaCost: ManaCost,
        untappedCards: CardCollectionView,
        artifacts: Boolean,
        maxReduction: Int?,
    ): Map<Card, ManaCostShard> =
        when (policy) {
            Policy.QUIET -> emptyMap()
            Policy.BEST_EFFORT -> {
                // Forge's test payment does not tap the cards chosen here, so a chosen mana source
                // would pay twice: once tapped for the reduction and once for its mana. Forge's own AI
                // answer leaves mana sources out for the same reason, then picks with the function used
                // here. A source whose mana this spell can't spend (Myr Reservoir) pays only by tapping
                // for the reduction, so it stays: Myr Reservoir's mana is only for Myr, and Hogaak forbids
                // spending mana from cards on it, so a Llanowar Elves pays Hogaak only by convoking. A mana
                // ability can make its mana on a sub-ability (Victory Chimes chooses a player first), so
                // every mana part counts.
                val sources =
                    ComputerUtilMana
                        .getAvailableManaSources(player, true)
                        .filter { source ->
                            !StaticAbilityManaRestriction.manaRestriction(sa, source) &&
                                source.manaAbilities.any { ability -> ability.allManaParts.any { it.meetsManaRestrictions(sa) } }
                        }.toSet()
                val candidates = untappedCards.filterNot { it in sources }
                if (artifacts) {
                    val cap = minOf(manaCost.genericCost, maxReduction ?: Int.MAX_VALUE)
                    candidates.take(cap).associateWith { ManaCostShard.GENERIC }
                } else {
                    ComputerUtilMana.getConvokeOrImproviseFromList(manaCost, candidates.toMutableList(), false, true)
                }
            }
        }

    fun cardsToDelve(
        policy: Policy,
        genericAmount: Int,
        grave: CardCollection,
    ): CardCollectionView =
        when (policy) {
            Policy.QUIET -> CardCollection()
            Policy.BEST_EFFORT -> CardCollection(grave.take(genericAmount))
        }

    fun permanentsToSacrifice(
        policy: Policy,
        sa: SpellAbility?,
        validTargets: CardCollectionView,
    ): CardCollectionView {
        if (policy == Policy.QUIET || sa == null) return CardCollection()
        val reductionValue: (Card) -> Int =
            when {
                sa.isEmerge -> { card -> card.getCMC() }
                sa.isOffering -> { card -> card.manaCost?.cmc ?: 0 }
                else -> return CardCollection()
            }
        val choice =
            validTargets
                .minWithOrNull(compareByDescending(reductionValue).thenBy { it.id })
                ?: return CardCollection()
        return CardCollection(choice)
    }

    fun numberForCostReduction(
        policy: Policy,
        min: Int,
        max: Int,
    ): Int =
        when (policy) {
            Policy.QUIET -> min
            Policy.BEST_EFFORT -> max
        }
}
