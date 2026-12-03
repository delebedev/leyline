package leyline.copilot

import com.google.common.eventbus.Subscribe
import forge.game.Game
import forge.game.event.GameEventCardChangeZone
import forge.game.event.GameEventZone
import forge.game.replacement.ReplacementEffect
import forge.game.replacement.ReplacementLayer
import forge.game.replacement.ReplacementType
import forge.game.zone.ZoneType
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Forge's puzzle placement moves each permanent onto the battlefield as a game action, so the
 * entry replacements of permanents placed earlier apply to every permanent placed after them:
 * "exile it instead" removes them from the board. The snapshot already shows where each
 * permanent is, so while placement runs, placed permanents' entry replacements that stop an
 * entry, change its controller or do anything else in the last layer stay suppressed. That
 * last layer includes "enters tapped" and "enters with counters"; placement sets tap state and
 * counters from the snapshot after each entry either way. Copy and transform replacements stay
 * active: they shape how the permanent enters, as the snapshot shows it. A permanent's own
 * "as this enters" replacements still apply to it, because it is not on the battlefield until
 * it has entered.
 *
 * Placement adds each permanent to a zone before moving it, so every placement step posts a
 * zone event first. The listener leaves the game's event bus on [release].
 */
internal class PlacedReplacementSuppression private constructor(
    private val game: Game,
) {
    private val suppressed: MutableSet<ReplacementEffect> = Collections.newSetFromMap(IdentityHashMap())
    private var released = false

    // The event bus logs and swallows a subscriber's exception; it is kept for [release] to return.
    private var failure: Throwable? = null

    // The event bus dispatches on the parameter type; the event itself is not read.
    @Suppress("UnusedParameter")
    @Subscribe
    fun onZone(event: GameEventZone) = suppressPlaced()

    @Suppress("UnusedParameter")
    @Subscribe
    fun onZoneChange(event: GameEventCardChangeZone) = suppressPlaced()

    @Suppress("TooGenericExceptionCaught") // Any failure here leaves placement running replacements unseen.
    private fun suppressPlaced() {
        try {
            for (card in game.getCardsIn(ZoneType.Battlefield)) {
                for (effect in card.replacementEffects.filter(::isSuppressible)) {
                    // An effect this tracks is suppressed again if anything switched it back on.
                    if (effect in suppressed || (!effect.isSuppressed && suppressed.add(effect))) effect.isSuppressed = true
                }
            }
        } catch (t: Throwable) {
            failure = failure ?: t
        }
    }

    /**
     * Stop suppressing and restore every replacement effect this suppressed. Returns the failure
     * suppression met, if any, so placement that ran with replacements live is not trusted.
     * Safe to call twice; only the first call returns the failure.
     */
    fun release(): Throwable? {
        if (released) return null
        released = true
        game.unsubscribeFromEvents(this)
        suppressed.forEach { it.isSuppressed = false }
        suppressed.clear()
        return failure
    }

    companion object {
        private val SUPPRESSED_LAYERS = setOf(ReplacementLayer.CantHappen, ReplacementLayer.Control, ReplacementLayer.Other)

        private fun isSuppressible(effect: ReplacementEffect): Boolean =
            effect.mode == ReplacementType.Moved && effect.layer in SUPPRESSED_LAYERS

        fun register(game: Game): PlacedReplacementSuppression = PlacedReplacementSuppression(game).also { game.subscribeToEvents(it) }
    }
}
