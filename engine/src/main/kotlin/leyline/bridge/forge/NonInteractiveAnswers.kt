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
 * Offering and Emerge, or, inside [atSomeSacrificeReduction], each candidate in
 * turn. The caller restores Forge's temporary payment state after the probe.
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
                // may be chosen, but tapping one for the reduction can lose mana: it reduces one symbol and may
                // make more (Palladium Myr makes two). The answer first leaves out the sources whose mana the
                // spell can spend, as Forge's own AI answer does. While the rest is unpayable, it adds them one at
                // a time from Forge's pick for the rest, coloured symbols first: Avacyn's Pilgrim's {W} doesn't
                // pay a green symbol, but convoking it does, and a Signet with no mana for its {1} pays a generic
                // only by Improvise. Myr Reservoir's mana is only for Myr, and Hogaak forbids spending mana from
                // cards on it, so such a source pays only by tapping for the reduction and is never left out. A
                // mana ability can make its mana on a sub-ability (Victory Chimes chooses a player first), so
                // every mana part counts.
                val sources =
                    ComputerUtilMana
                        .getAvailableManaSources(player, true)
                        .filter { source ->
                            !StaticAbilityManaRestriction.manaRestriction(sa, source) &&
                                source.manaAbilities.any { ability -> ability.allManaParts.any { it.meetsManaRestrictions(sa) } }
                        }.toSet()
                val (spendable, others) = untappedCards.partition { it in sources }

                fun choose(
                    candidates: List<Card>,
                    cost: ManaCost,
                    reduced: Int,
                ): Map<Card, ManaCostShard> =
                    if (artifacts) {
                        val cap = minOf(cost.genericCost, (maxReduction ?: Int.MAX_VALUE) - reduced)
                        candidates.take(cap).associateWith { ManaCostShard.GENERIC }
                    } else {
                        ComputerUtilMana.getConvokeOrImproviseFromList(cost, candidates.toMutableList(), false, true)
                    }

                val chosen = choose(others, manaCost, 0)
                if (spendable.isEmpty() || restIsPayable(chosen, sa, player, manaCost)) {
                    chosen
                } else {
                    choose(spendable, rest(chosen, manaCost).toManaCost(), chosen.size)
                        .entries
                        .sortedBy { it.value == ManaCostShard.GENERIC }
                        .fold(chosen) { picked, (card, shard) ->
                            if (restIsPayable(picked, sa, player, manaCost)) picked else picked + (card to shard)
                        }
                }
            }
        }

    private fun rest(
        chosen: Map<Card, ManaCostShard>,
        manaCost: ManaCost,
    ): ManaCostBeingPaid =
        ManaCostBeingPaid(manaCost).apply {
            chosen.forEach { (card, shard) ->
                decreaseShard(shard, 1)
                addTappedToReduce(card)
            }
        }

    private fun restIsPayable(
        chosen: Map<Card, ManaCostShard>,
        sa: SpellAbility,
        player: Player,
        manaCost: ManaCost,
    ): Boolean = ComputerUtilMana.canPayManaCost(rest(chosen, manaCost), sa, player, false)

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
        val search = sacrificeSearch.get()
        if (search != null && search.candidates.isEmpty()) search.candidates.addAll(validTargets)
        search?.forced?.takeIf { it in validTargets }?.let { return CardCollection(it) }
        val choice =
            validTargets
                .minWithOrNull(compareByDescending(reductionValue).thenBy { it.id })
                ?: return CardCollection()
        if (search != null && search.largest == null) search.largest = choice
        return CardCollection(choice)
    }

    private class SacrificeSearch {
        val candidates = mutableListOf<Card>()
        var largest: Card? = null
        var forced: Card? = null
    }

    private val sacrificeSearch = ThreadLocal<SacrificeSearch?>()

    /**
     * Runs [probe], whose sacrifice reduction (Emerge, Offering) sacrifices the permanent that
     * reduces the cost most, then, while it refuses, with each other permanent the reduction could
     * sacrifice, when the largest was a mana source. That sacrifice can take a source the rest of the cost needs: Gilded
     * Lotus sacrificed for Crabomination's Emerge leaves no mana for its {B}{B}. [probe] restores
     * the payment state it changes.
     */
    fun atSomeSacrificeReduction(probe: () -> Boolean): Boolean {
        val previous = sacrificeSearch.get()
        val search = SacrificeSearch()
        sacrificeSearch.set(search)
        try {
            if (probe()) return true
            // Sacrificing less helps only when the largest reduction took a mana source.
            if (search.largest?.manaAbilities?.isNotEmpty() != true) return false
            return search.candidates.filter { it != search.largest }.any { candidate ->
                search.forced = candidate
                probe()
            }
        } finally {
            sacrificeSearch.set(previous)
        }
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
