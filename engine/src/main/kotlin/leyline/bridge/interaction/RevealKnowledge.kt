package leyline.bridge.interaction

import forge.game.card.Card
import forge.game.card.CardView
import forge.game.player.Player
import forge.game.zone.ZoneType

/**
 * The player who already knows a revealed card, which is the seat its reveal is filed under.
 * A permanent can be face down under another player's control, and then only its controller
 * may look at it; in every other zone the card's owner is that player.
 */
object RevealKnowledge {
    fun knower(
        card: Card,
        zone: ZoneType,
    ): Player = if (zone == ZoneType.Battlefield) card.controller else card.owner

    /** As above for a card view; null when the view names no player. */
    fun knowerId(
        card: CardView,
        zone: ZoneType,
    ): Int? = (if (zone == ZoneType.Battlefield) card.controller else card.owner)?.id
}
