package leyline.copilot

import com.google.common.eventbus.Subscribe
import forge.game.Game
import forge.game.card.Card
import forge.game.event.GameEventCardChangeZone

/**
 * Power/toughness carried onto a card off the battlefield holds only while the card
 * stays in that zone. Forge keeps the same card object, boosts included, when a card
 * moves onto the battlefield, so the delta is removed as soon as the card changes zone.
 * The listener leaves the game's event bus once no bound delta remains; until then
 * the bus and this listener belong to the same [Game] and go with it.
 */
internal class ZoneBoundPowerToughness private constructor(
    private val game: Game,
) {
    private val timestampsByCardId = mutableMapOf<Int, Long>()

    fun add(
        card: Card,
        power: Int,
        toughness: Int,
    ) {
        val timestamp = game.nextTimestamp
        card.addPTBoost(power, toughness, timestamp, 0L)
        timestampsByCardId[card.id] = timestamp
    }

    @Subscribe
    fun onZoneChange(event: GameEventCardChangeZone) {
        val timestamp = timestampsByCardId.remove(event.card().id) ?: return
        game.findById(event.card().id)?.removePTBoost(timestamp, 0L)
        if (timestampsByCardId.isEmpty()) game.unsubscribeFromEvents(this)
    }

    companion object {
        fun register(game: Game): ZoneBoundPowerToughness = ZoneBoundPowerToughness(game).also(game::subscribeToEvents)
    }
}
