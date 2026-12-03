package leyline.copilot

import com.google.common.eventbus.Subscribe
import forge.game.Game
import forge.game.event.GameEventCardChangeZone
import forge.game.event.GameEventZone
import forge.game.replacement.ReplacementEffect
import forge.game.zone.ZoneType
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Forge's puzzle placement moves each permanent onto the battlefield as a game action, so the
 * replacement effects of permanents placed earlier apply to every permanent placed after them:
 * "exile it instead" removes them from the board. The snapshot already shows each permanent as
 * it ended up, so the replacement effects of placed permanents stay suppressed until placement
 * ends. A permanent's own "as this enters" replacements still apply to it, because it is not
 * on the battlefield until it has entered.
 *
 * Placement adds each permanent to a zone before moving it, so every placement step posts a
 * zone event first. The listener leaves the game's event bus on [release].
 */
internal class PlacedReplacementSuppression private constructor(
    private val game: Game,
) {
    private val suppressed: MutableSet<ReplacementEffect> = Collections.newSetFromMap(IdentityHashMap())
    private var released = false

    // The event bus dispatches on the parameter type; the event itself is not read.
    @Suppress("UnusedParameter")
    @Subscribe
    fun onZone(event: GameEventZone) = suppressPlaced()

    @Suppress("UnusedParameter")
    @Subscribe
    fun onZoneChange(event: GameEventCardChangeZone) = suppressPlaced()

    private fun suppressPlaced() {
        for (card in game.getCardsIn(ZoneType.Battlefield)) {
            for (effect in card.replacementEffects) {
                if (!effect.isSuppressed && suppressed.add(effect)) effect.isSuppressed = true
            }
        }
    }

    /** Stop suppressing and restore every replacement effect this suppressed. Safe to call twice. */
    fun release() {
        if (released) return
        released = true
        game.unsubscribeFromEvents(this)
        suppressed.forEach { it.isSuppressed = false }
        suppressed.clear()
    }

    companion object {
        fun register(game: Game): PlacedReplacementSuppression = PlacedReplacementSuppression(game).also { game.subscribeToEvents(it) }
    }
}
