package leyline.copilot

import forge.game.card.Card
import forge.game.player.Player
import forge.game.player.PlayerView
import forge.game.zone.ZoneType
import leyline.bridge.types.SeatId
import leyline.game.state.GameBridge
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.ZoneType as WireZoneType

/**
 * Undo what Forge's puzzle placement does to a snapshot board beyond placing it: placement runs
 * as game actions, so permanents placed first take part in what is placed after them.
 */
internal object SnapshotPlacementCorrections {
    private val PLAYER_LIFE =
        Player::class.java
            .getDeclaredField("life")
            .apply { isAccessible = true }
    private val PLAYER_VIEW_UPDATE_LIFE =
        PlayerView::class.java
            .getDeclaredMethod("updateLife", Player::class.java)
            .apply { isAccessible = true }

    /**
     * Forge sets each puzzle player's life as a life change, one player after the other, so a
     * permanent already placed for the first player can replace the second player's loss (a
     * doubler can take them below zero and end the game when the state settles). The snapshot's
     * totals are the truth: write them without running life-change replacements.
     */
    fun restoreLifeTotals(
        gsm: GameStateMessage,
        bridge: GameBridge,
    ) {
        for (info in gsm.playersList) {
            val player = bridge.getPlayer(SeatId(info.systemSeatNumber)) ?: continue
            if (player.life == info.lifeTotal) continue
            PLAYER_LIFE.setInt(player, info.lifeTotal)
            PLAYER_VIEW_UPDATE_LIFE.invoke(player.view, player)
        }
    }

    /**
     * Hands are placed before the battlefield, so a permanent placed later can take a card from one as it
     * enters: Mox Diamond discards a land. Put each card of the snapshot's hands back where it was. Filler for a
     * shown card has no source id, so it is known by its name in the graveyard.
     */
    fun restoreHands(
        gsm: GameStateMessage,
        cardsBySourceId: Map<Int, Card>,
        bridge: GameBridge,
    ) {
        val game = bridge.getGame() ?: return
        for (zone in gsm.zonesList.filter { it.type == WireZoneType.Hand }) {
            val hand = bridge.getPlayer(SeatId(zone.ownerSeatId))?.getZone(ZoneType.Hand) ?: continue
            for (card in zone.objectInstanceIdsList.mapNotNull { cardsBySourceId[it] }.filter { it !in hand.cards }) {
                // A zone change leaves a copy of the card with the same id in the new zone.
                game.cardsInGame.firstOrNull { it.id == card.id }?.let { it.zone.remove(it) }
                hand.add(card)
            }
            val bound = cardsBySourceId.values.mapTo(mutableSetOf()) { it.id }

            fun unboundFiller(cards: Iterable<Card>) = cards.filter { it.name == SnapshotLibrary.FILLER_CARD && it.id !in bound }
            val missing = zone.objectInstanceIdsList.count { it !in cardsBySourceId } - unboundFiller(hand.cards).size
            for (card in unboundFiller(hand.player.getZone(ZoneType.Graveyard).cards).take(missing.coerceAtLeast(0))) {
                card.zone.remove(card)
                hand.add(card)
            }
        }
    }

    /**
     * Placement answers an "as this enters, choose a card name" replacement with an inert name.
     * The snapshot does not carry the chosen name, so the hydrated permanent names nothing rather
     * than a guess that would apply its effect to the wrong card. Returns the source ids cleared.
     */
    fun clearSetupNamedCards(cardsBySourceId: Map<Int, Card>): List<Int> =
        cardsBySourceId
            .filterValues { it.hasNamedCard() }
            .onEach { (_, card) -> card.setNamedCards(mutableListOf()) }
            .keys
            .sorted()

    /** A permanent that names nothing restricts nothing: decisions it constrains are approximated. */
    fun namedCardFidelity(clearedIds: List<Int>): SnapshotFidelityFeature =
        SnapshotFidelityFeature(
            feature = "named_card",
            status = if (clearedIds.isEmpty()) "carried" else "approximated",
            count = clearedIds.size,
            detail = clearedIds.takeIf { it.isNotEmpty() }?.let { "the chosen card name is not carried; these permanents name nothing" },
            instanceIds = clearedIds,
        )
}
