package leyline.copilot

import forge.game.card.Card
import forge.game.player.Player
import forge.game.player.PlayerView
import leyline.bridge.types.SeatId
import leyline.game.state.GameBridge
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage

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
     * Placement answers an "as this enters, choose a card name" replacement with an inert name.
     * The snapshot does not carry the chosen name, so the hydrated permanent names nothing rather
     * than a guess that would apply its effect to the wrong card.
     */
    fun clearSetupNamedCards(cards: Collection<Card>) {
        for (card in cards) {
            if (card.hasNamedCard()) card.setNamedCards(mutableListOf())
        }
    }
}
