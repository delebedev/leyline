package leyline.copilot

import forge.card.GamePieceType
import forge.game.card.Card
import forge.game.player.Player
import forge.game.spellability.SpellAbility
import forge.game.zone.ZoneType
import leyline.bridge.ActionManaCosts
import leyline.bridge.getAllCastableAbilities
import leyline.bridge.types.ManaColorMapping
import leyline.game.data.KeywordAbilityIds
import leyline.game.mapping.CastDisplayCost
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage

/**
 * The permission to play cards from exile. The state does not say which effect gave it, but the prompt offers the
 * play, so [restore] gives the offered cards Forge's own permission, at the cost the offer names. A card that cannot
 * be given that cost stays unplayable, and an exiled card without an offer is left alone.
 */
internal object SnapshotExilePlays {
    /** The cards that may be played as offered, and those of all offered cards whose play is not fully there. */
    data class Result(
        val restoredIds: Set<Int> = emptySet(),
        val lostIds: Set<Int> = emptySet(),
    )

    private enum class Grant { AsOffered, Unpayable, None }

    fun restore(
        player: Player,
        cards: Map<Int, Card>,
        prompt: GREToClientMessage?,
    ): Result {
        val offers =
            prompt
                ?.actionsAvailableReq
                ?.actionsList
                .orEmpty()
                .filter { it.actionType.isCopilotCastOffer() || it.actionType in LAND_PLAYS }
                .filter { cards[it.instanceId]?.isInZone(ZoneType.Exile) == true }
                .groupBy { it.instanceId }
        val grants = offers.mapValues { (id, plays) -> plays.map { grant(player, cards.getValue(id), it) } }
        return Result(
            restoredIds = grants.filterValues { Grant.None !in it }.keys,
            lostIds = grants.filterValues { all -> all.any { it != Grant.AsOffered } }.keys,
        )
    }

    fun fidelity(result: Result) =
        SnapshotFidelityFeature(
            "exile_plays",
            if (result.lostIds.isEmpty()) "carried" else "approximated",
            (result.restoredIds + result.lostIds).size,
            result.lostIds.takeIf { it.isNotEmpty() }?.let { "offered plays from exile whose cost could not be rebuilt or paid" },
            instanceIds = result.lostIds.sorted(),
        )

    /**
     * Tries the card's own cost, then no cost, then another cost in its place, until [card] is played as [offer] says.
     * An offer with an auto-tap solution can be paid for, so where this board cannot, the permission lets any mana pay.
     * The other offers are casts that the player cannot pay for now, or that floating mana pays for. Where enough mana
     * floats but does not pay on this board, the offer does not say which of the two it is.
     */
    private fun grant(
        player: Player,
        card: Card,
        offer: Action,
    ): Grant {
        if (offer.actionType in LAND_PLAYS) {
            if (card.mayPlay(player).isEmpty()) permission(player, card, offer, "")
            return if (card.mayPlay(player).isEmpty()) Grant.None else Grant.AsOffered
        }

        val solved = offer.hasAutoTapSolution()
        val mayBePayable = solved || offer.manaCostList.sumOf { it.count } <= player.manaPool.totalMana()

        fun asOffered(casts: List<SpellAbility>) = casts.any { !mayBePayable || isPayable(it) }
        val present = offeredCasts(offer, card, player)
        if (asOffered(present)) return Grant.AsOffered
        val costs = listOfNotNull("", " | MayPlayWithoutManaCost$ True", alternativeCost(offer)?.let { " | MayPlayAltManaCost$ $it" })
        for (cost in costs) {
            val plain = permission(player, card, offer, cost)
            val casts = offeredCasts(offer, card, player).filter { it.mayPlay.hostCard == plain }
            if (asOffered(casts)) return Grant.AsOffered
            if (casts.isNotEmpty() && !solved) return Grant.Unpayable
            remove(plain)
            if (casts.isEmpty()) continue
            val anyMana = permission(player, card, offer, "$cost | MayPlayIgnoreType$ True")
            if (asOffered(offeredCasts(offer, card, player))) return Grant.AsOffered
            remove(anyMana)
            permission(player, card, offer, cost)
            return Grant.Unpayable
        }
        return if (present.isEmpty()) Grant.None else Grant.Unpayable
    }

    private fun permission(
        player: Player,
        card: Card,
        offer: Action,
        cost: String,
    ): Card {
        val game = player.game
        val face =
            when (offer.actionType) {
                in LAND_PLAYS -> ""
                ActionType.CastAdventure -> "+nonLand+Adventure"
                ActionType.CastOmen -> "+nonLand+Omen"
                // On an adventure, only the creature may be cast.
                else -> "+nonLand+nonAdventure+nonOmen"
            }
        val effect = Card(game.nextCardId(), game)
        effect.name = "Play from exile"
        effect.owner = player
        effect.gamePieceType = GamePieceType.EFFECT
        effect.addRemembered(card)
        effect.addStaticAbility(
            "Mode$ Continuous | MayPlay$ True$cost | EffectZone$ Command | Affected$ Card.IsRemembered$face" +
                " | AffectedZone$ Exile | Description$ You may play the card.",
        )
        game.action.moveToCommand(effect, null)
        game.action.checkStaticAbilities(false)
        return effect
    }

    private fun remove(effect: Card) {
        effect.game.action.ceaseToExist(effect, true)
        effect.game.action.checkStaticAbilities(false)
    }

    /** The permitted casts of the face [offer] names, at the cost it names. */
    private fun offeredCasts(
        offer: Action,
        card: Card,
        player: Player,
    ): List<SpellAbility> =
        getAllCastableAbilities(card, player, checkTiming = false).filter {
            it.mayPlay != null &&
                it.isAdventure == (offer.actionType == ActionType.CastAdventure) &&
                it.isOmen == (offer.actionType == ActionType.CastOmen) &&
                CastDisplayCost.requirements(it, player, null).manaSignature() == offer.manaCostList.manaSignature()
        }

    private fun isPayable(cast: SpellAbility): Boolean = ActionManaCosts.canPayManaCost(cast, cast.activatingPlayer)

    /**
     * The cost to pay in place of the printed one. Airbend's is known; another is taken from the offer, which shows
     * it after discounts and taxes.
     */
    private fun alternativeCost(offer: Action): String? {
        if (offer.alternativeGrpId == KeywordAbilityIds.AIRBEND) return "2"
        val shards = offer.manaCostList.map { (ManaColorMapping.shardForRequirement(it.colorList) ?: return null) to it.count }
        return ManaColorMapping.manaCostOf(shards).takeUnless { it.isNoCost }?.shortString
    }

    private val LAND_PLAYS = setOf(ActionType.Play_add3, ActionType.PlayMdfc)
}
