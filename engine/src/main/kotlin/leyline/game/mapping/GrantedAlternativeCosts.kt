package leyline.game.mapping

import forge.game.card.Card
import forge.game.card.CardPlayOption
import forge.game.cost.Cost
import forge.game.cost.CostPayEnergy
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
 * Forge keeps the exact permission on a play option that pays life or energy instead of mana. For an `AlternativeCost` static
 * such as Dream Halls, recover the static from its applicability and the substituted cost.
 */
internal object GrantedAlternativeCosts {
    /** The granting static's ability row, or null when [sa] is not such an alternative cast. */
    fun abilityGrpId(
        sa: SpellAbility,
        player: Player,
        bridge: GameBridge,
    ): Int? {
        paymentGrant(sa, bridge.cardRepository)?.let { return grantAbilityGrpId(it, bridge.cardRepository) }
        val static = grantingStatic(sa, player) ?: return null
        val host = static.hostCard
        val registry = bridge.abilityRegistryFor(host, bridge.cardRepository.findByGrpId(bridge.resolveGrpId(host)))
        return registry?.forStaticAbility(static.definitionId)?.takeIf { it > 0 }
    }

    /**
     * A Forge permission that substitutes a life or energy payment for mana without granting a new casting zone, such
     * as Access Maze's life or Nissa, Worldsoul Speaker's eight energy (CR 118.9, 107.14).
     */
    fun resourceCostGrant(sa: SpellAbility): StaticAbility? = sa.mayPlayOption?.takeIf { sa.isSpell }?.let(::resourceCostGrant)

    /**
     * Another object's permission to cast this card from its hand without paying its mana cost, such
     * as Zaffai and the Tempests, when a catalog row identifies it. The permission is optional
     * (CR 118.9): the printed cast stays offered beside it, which matters for an X spell, whose X is
     * 0 when cast this way (CR 107.3b). Forge moves the spell to the stack before targets, so a spell
     * cast from the hand still counts. A grant with no row stays the card's primary cast, as before.
     */
    private fun freeHandCastRow(
        option: CardPlayOption,
        card: Card,
        cards: CardRepository,
    ): Int? {
        val fromHand = card.isInZone(ZoneType.Hand) || card.castFrom?.zoneType == ZoneType.Hand
        if (option.payManaCost != CardPlayOption.PayManaCost.NO || option.host == card || !fromHand) return null
        return grantAbilityGrpId(option.ability, cards)
    }

    fun freeHandCastRow(
        sa: SpellAbility,
        cards: CardRepository,
    ): Int? {
        val option = sa.mayPlayOption?.takeIf { sa.isSpell } ?: return null
        return freeHandCastRow(option, sa.hostCard ?: return null, cards)
    }

    private fun resourceCostGrant(option: CardPlayOption): StaticAbility? {
        val alternative = option.altManaCost ?: return null
        val replacesManaWithResource = alternative.costParts.any { it is CostPayLife || it is CostPayEnergy }
        return option.ability.takeIf { !option.grantsZonePermissions() && replacesManaWithResource }
    }

    /** A permission from another object that changes how [sa] is paid without a cast rail: life, energy, or no mana. */
    fun paymentGrant(
        sa: SpellAbility,
        cards: CardRepository,
    ): StaticAbility? {
        val option = sa.mayPlayOption?.takeIf { sa.isSpell } ?: return null
        return paymentGrant(option, sa.hostCard ?: return null, cards)
    }

    private fun paymentGrant(
        option: CardPlayOption,
        card: Card,
        cards: CardRepository,
    ): StaticAbility? = resourceCostGrant(option) ?: option.ability.takeIf { freeHandCastRow(option, card, cards) != null }

    /** Rows for the life- or energy-payment and free-cast permissions that Forge currently grants this card. */
    fun paymentGrantOfferRows(
        card: Card,
        player: Player,
        cards: CardRepository,
    ): Set<Int> =
        card.mayPlay(player).mapNotNullTo(mutableSetOf()) { option ->
            paymentGrant(option, card, cards)?.let { grantAbilityGrpId(it, cards) }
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
