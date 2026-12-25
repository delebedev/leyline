package leyline.copilot

import forge.card.GamePieceType
import forge.game.card.Card
import forge.game.player.Player
import forge.game.zone.ZoneType
import leyline.bridge.getAllCastableAbilities
import leyline.bridge.types.ManaColorMapping
import leyline.game.mapping.CastDisplayCost
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.ManaRequirement

/**
 * The permission to play cards from exile. The state does not say which effect gave it, but the prompt offers the
 * play, so [restore] gives the offered cards Forge's own permission, at the cost the offer names. A card that cannot
 * be given that cost stays unplayable, and an exiled card without an offer is left alone.
 */
internal object SnapshotExilePlays {
    data class Result(
        val restoredIds: Set<Int> = emptySet(),
        val lostIds: List<Int> = emptyList(),
    )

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
        val (restored, lost) = offers.keys.partition { id -> offers.getValue(id).all { grant(player, cards.getValue(id), it) } }
        return Result(restored.toSet(), lost)
    }

    fun fidelity(result: Result) =
        SnapshotFidelityFeature(
            "exile_plays",
            if (result.lostIds.isEmpty()) "carried" else "approximated",
            result.restoredIds.size + result.lostIds.size,
            result.lostIds.takeIf { it.isNotEmpty() }?.let { "offered plays from exile whose cost could not be rebuilt" },
            instanceIds = result.lostIds,
        )

    /** Tries the card's own cost, then no cost, then the offered cost in its place, until [card] is played as [offer] says. */
    private fun grant(
        player: Player,
        card: Card,
        offer: Action,
    ): Boolean {
        if (isPlayableAs(offer, card, player)) return true
        val costs =
            listOfNotNull("", " | MayPlayWithoutManaCost$ True", alternativeCost(offer.manaCostList)?.let { " | MayPlayAltManaCost$ $it" })
        return costs.any { cost ->
            val effect = permission(player, card, offer, cost)
            val playable = isPlayableAs(offer, card, player)
            if (!playable) {
                player.game.action.ceaseToExist(effect, true)
                player.game.action.checkStaticAbilities(false)
            }
            playable
        }
    }

    private fun permission(
        player: Player,
        card: Card,
        offer: Action,
        cost: String,
    ): Card {
        val game = player.game
        // On an adventure, only the creature may be cast.
        val face = if (offer.actionType == ActionType.CastAdventure) "" else "+nonAdventure"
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

    private fun isPlayableAs(
        offer: Action,
        card: Card,
        player: Player,
    ): Boolean {
        if (card.mayPlay(player).isEmpty()) return false
        return offer.actionType in LAND_PLAYS ||
            getAllCastableAbilities(card, player, checkTiming = false).any {
                it.mayPlay != null && signature(CastDisplayCost.requirements(it, player, null)) == signature(offer.manaCostList)
            }
    }

    private fun alternativeCost(offered: List<ManaRequirement>): String? {
        val shards = offered.map { (ManaColorMapping.shardForRequirement(it.colorList) ?: return null) to it.count }
        return ManaColorMapping.manaCostOf(shards).takeUnless { it.isNoCost }?.shortString
    }

    private fun signature(cost: List<ManaRequirement>): Map<List<Int>, Int> =
        cost
            .filter { it.count > 0 }
            .groupBy { requirement -> requirement.colorList.map { it.number }.sorted() }
            .mapValues { (_, same) -> same.sumOf { it.count } }

    private val LAND_PLAYS = setOf(ActionType.Play_add3, ActionType.PlayMdfc)
}
