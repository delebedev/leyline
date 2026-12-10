package leyline.bridge.forge

import forge.ai.ComputerUtilMana
import forge.card.mana.ManaCost
import forge.card.mana.ManaCostShard
import forge.game.card.Card
import forge.game.card.CardCollection
import forge.game.card.CardCollectionView
import forge.game.mana.ManaCostBeingPaid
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
                // Forge's test payment leaves out the mana abilities of the cards chosen here, so a mana source
                // may be chosen. Tapping one for the reduction can still lose mana (a source whose mana the spell
                // can spend may make more than the one symbol it reduces), so the answer first leaves those
                // sources out, as Forge's own AI answer does, and takes them, last, only when the rest is then
                // unpayable: Avacyn's Pilgrim's {W} doesn't pay the green symbol left. Myr Reservoir's mana is only
                // for Myr, and Hogaak forbids spending mana from cards on it, so such a source pays only by
                // tapping for the reduction and is never left out. A mana ability can make its mana on a
                // sub-ability (Victory Chimes chooses a player first), so every mana part counts.
                val sources =
                    ComputerUtilMana
                        .getAvailableManaSources(player, true)
                        .filter { source ->
                            !StaticAbilityManaRestriction.manaRestriction(sa, source) &&
                                source.manaAbilities.any { ability -> ability.allManaParts.any { it.meetsManaRestrictions(sa) } }
                        }.toSet()
                val (spendable, others) = untappedCards.partition { it in sources }

                fun choose(candidates: List<Card>): Map<Card, ManaCostShard> =
                    if (artifacts) {
                        val cap = minOf(manaCost.genericCost, maxReduction ?: Int.MAX_VALUE)
                        candidates.take(cap).associateWith { ManaCostShard.GENERIC }
                    } else {
                        ComputerUtilMana.getConvokeOrImproviseFromList(manaCost, candidates.toMutableList(), false, true)
                    }

                val withoutSpendable = choose(others)
                if (spendable.isEmpty() || restIsPayable(withoutSpendable, sa, player, manaCost)) {
                    withoutSpendable
                } else {
                    choose(others + spendable)
                }
            }
        }

    private fun restIsPayable(
        chosen: Map<Card, ManaCostShard>,
        sa: SpellAbility,
        player: Player,
        manaCost: ManaCost,
    ): Boolean {
        val rest = ManaCostBeingPaid(manaCost)
        chosen.forEach { (card, shard) ->
            rest.decreaseShard(shard, 1)
            rest.addTappedToReduce(card)
        }
        return ComputerUtilMana.canPayManaCost(rest, sa, player, false)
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
