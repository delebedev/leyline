package leyline.bridge

import forge.game.GameActionUtil
import forge.game.card.Card
import forge.game.player.Player
import forge.game.spellability.SpellAbility

/**
 * The castable abilities of a card whose additional cost is a choice, such as "discard a card or pay {2}",
 * grouped by the way each reaches the stack. Forge lists one ability per option and way; each way is offered
 * as one Cast, and the option is chosen after the cast is submitted.
 *
 * A way is the cast's face, alternative cost and cast permission. Options of different ways never stand in
 * for each other: choosing one must not cast through another permission than the offer showed.
 */
internal class AdditionalCostChoices private constructor(
    private val ways: List<Way>,
) {
    /**
     * One way to cast the card. [shown] is the way's ability before any option, so the offer's cost leaves out
     * the optional mana even when only the mana option is left. [submitted] is the option with the least mana the
     * player can execute now, or the least-mana option when none can be.
     */
    class Way(
        val options: List<SpellAbility>,
        val shown: SpellAbility,
        val submitted: SpellAbility,
    ) {
        val isPrinted: Boolean get() = submitted.alternativeCost == null && submitted.mayPlay == null
    }

    fun wayOf(sa: SpellAbility): Way? = ways.firstOrNull { way -> way.options.any { it === sa } }

    /** Every option a single Cast of its way stands for: all but each way's [Way.submitted]. */
    val folded: List<SpellAbility> get() = ways.flatMap { way -> way.options.filter { it !== way.submitted } }

    /**
     * [folded], plus every way that only adds a cast permission: a card in the hand is cast through its printed
     * way, whose Cast stands for those options too.
     */
    val foldedInHand: List<SpellAbility>
        get() = folded + ways.filter { !it.isPrinted && it.submitted.alternativeCost == null }.map { it.submitted }

    companion object {
        private val NONE = AdditionalCostChoices(emptyList())

        fun of(
            card: Card,
            castable: List<SpellAbility>,
            player: Player,
        ): AdditionalCostChoices {
            if (!hasAdditionalCostChoice(card)) return NONE
            val bases =
                card.spells.filter { it.isSpell }.flatMap { base ->
                    base.setActivatingPlayer(player)
                    listOf(base) + GameActionUtil.getAlternativeCosts(base, player, false)
                }
            val ways =
                castable
                    .filter { it.isSpell && !it.isCastFaceDown }
                    .groupBy(::wayKey)
                    .entries
                    .map { (key, options) ->
                        val cheapest = options.minBy(::manaValue)
                        val submitted = options.filter { ActionAvailability.canExecute(it, player) }.minByOrNull(::manaValue) ?: cheapest
                        Way(options, bases.firstOrNull { wayKey(it) == key } ?: cheapest, submitted)
                    }
            return AdditionalCostChoices(ways)
        }

        /** The options a post-submit choice offers for [submitted]: those of its own way. */
        fun promptOptions(
            submitted: SpellAbility,
            candidates: List<SpellAbility>,
        ): List<SpellAbility> = candidates.filter { it.isSpell && wayKey(it) == wayKey(submitted) }

        private fun wayKey(sa: SpellAbility): List<Any?> = listOf(sa.cardStateName, sa.definitionId, sa.alternativeCost, sa.mayPlay)

        private fun manaValue(sa: SpellAbility): Int = sa.payCosts?.totalMana?.cmc ?: Int.MAX_VALUE
    }
}
