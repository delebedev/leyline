package leyline.game.mapping

import forge.game.card.Card
import forge.game.card.CardPlayOption
import forge.game.cost.Cost
import forge.game.cost.CostPayLife
import forge.game.player.Player
import forge.game.spellability.OptionalCost
import forge.game.spellability.SpellAbility
import forge.game.staticability.StaticAbility
import forge.game.staticability.StaticAbilityMode
import forge.game.zone.ZoneType
import leyline.game.data.CardRepository
import leyline.game.state.GameBridge

/**
 * The granting object's ability row identifies an alternative cast as `alternativeGrpId`.
 * Forge keeps the exact permission on a life-cost play option. For an `AlternativeCost` static
 * such as Dream Halls, recover the static from its applicability and the substituted cost.
 */
internal object GrantedAlternativeCosts {
    /** The granting static's ability row, or null when [sa] is not such an alternative cast. */
    fun abilityGrpId(
        sa: SpellAbility,
        player: Player,
        bridge: GameBridge,
    ): Int? {
        (lifeCostGrant(sa) ?: freeHandCastGrant(sa))?.let { return grantAbilityGrpId(it, bridge.cardRepository) }
        val static = grantingStatic(sa, player) ?: return null
        val host = static.hostCard
        val registry = bridge.abilityRegistryFor(host, bridge.cardRepository.findByGrpId(bridge.resolveGrpId(host)))
        return registry?.forStaticAbility(static.definitionId)?.takeIf { it > 0 }
    }

    /** A Forge permission that substitutes life for mana without granting a new casting zone. */
    fun lifeCostGrant(sa: SpellAbility): StaticAbility? = sa.mayPlayOption?.takeIf { sa.isSpell }?.let(::lifeCostGrant)

    /**
     * Another object's permission to cast this card from its hand without paying its mana cost, such
     * as Zaffai and the Tempests. The permission is optional (CR 118.9): the printed cast stays offered
     * beside it, which matters for an X spell, whose X is 0 when cast this way (CR 107.3b).
     */
    fun freeHandCastGrant(sa: SpellAbility): StaticAbility? {
        val option = sa.mayPlayOption?.takeIf { sa.isSpell } ?: return null
        return freeHandCastGrant(option, sa.hostCard ?: return null)
    }

    private fun freeHandCastGrant(
        option: CardPlayOption,
        card: Card,
    ): StaticAbility? =
        option.ability.takeIf {
            option.payManaCost == CardPlayOption.PayManaCost.NO && option.host != card && card.isInZone(ZoneType.Hand)
        }

    private fun lifeCostGrant(option: CardPlayOption): StaticAbility? {
        val alternative = option.altManaCost ?: return null
        val replacesManaWithLife = alternative.costParts.any { it is CostPayLife }
        return option.ability.takeIf { !option.grantsZonePermissions() && replacesManaWithLife }
    }

    /** A permission from another object that changes how [sa] is paid without a cast rail: life, or no mana. */
    fun paymentGrant(sa: SpellAbility): StaticAbility? = lifeCostGrant(sa) ?: freeHandCastGrant(sa)

    /** Rows for the life-payment and free-cast permissions that Forge currently grants this card. */
    fun paymentGrantOfferRows(
        card: Card,
        player: Player,
        cards: CardRepository,
    ): Set<Int> =
        card.mayPlay(player).mapNotNullTo(mutableSetOf()) { option ->
            (lifeCostGrant(option) ?: freeHandCastGrant(option, card))?.let { grantAbilityGrpId(it, cards) }
        }

    /** Require an exact catalog row from the declaring face, including for a Room with two distinct doors. */
    fun grantAbilityGrpId(
        static: StaticAbility,
        cards: CardRepository,
    ): Int? {
        val face = static.cardState?.name?.let(cards::findGrpIdByNameAnyFace) ?: return null
        val description = static.getOriginalParam("Description")?.takeIf { it.isNotBlank() } ?: return null
        return cards
            .findByGrpId(face)
            ?.abilityIds
            ?.map { it.first }
            ?.singleOrNull { cards.findAbilityLocalization(it)?.text == description }
    }

    /** The static on another object whose cost Forge substituted into [sa]. */
    fun grantingStatic(
        sa: SpellAbility,
        player: Player,
    ): StaticAbility? {
        if (!sa.isSpell || sa.isBasicSpell || sa.alternativeCost != null || sa.isOptionalCostPaid(OptionalCost.AltCost)) {
            return null
        }
        val card = sa.hostCard ?: return null
        val paid = sa.payCosts?.toSimpleString() ?: return null
        val basicSpells = card.spells.filter { it.isBasicSpell }
        if (basicSpells.isEmpty()) return null
        return card.game
            .getCardsIn(ZoneType.STATIC_ABILITIES_SOURCE_ZONES)
            .asSequence()
            .filter { it != card }
            .flatMap { it.staticAbilities.orEmpty().asSequence() }
            .filter { it.checkMode(StaticAbilityMode.AlternativeCost) }
            .firstOrNull { static ->
                basicSpells.any { basic -> applies(static, basic, card, player) && substitutedCost(static, basic, card) == paid }
            }
    }

    private fun applies(
        static: StaticAbility,
        basic: SpellAbility,
        card: Card,
        player: Player,
    ): Boolean =
        static.matchesValidParam("ValidSA", basic) &&
            static.matchesValidParam("ValidCard", card) &&
            static.matchesValidParam("ValidPlayer", player) &&
            static.checkConditions()

    private fun substitutedCost(
        static: StaticAbility,
        basic: SpellAbility,
        card: Card,
    ): String? {
        val template = static.getParam("Cost")?.replace("ConvertedManaCost", card.cmc.toString()) ?: return null
        val cost = basic.payCosts?.copyWithNoMana() ?: return null
        cost.add(Cost(template, false))
        return cost.toSimpleString()
    }
}
