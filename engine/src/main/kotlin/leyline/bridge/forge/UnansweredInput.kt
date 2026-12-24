package leyline.bridge.forge

import forge.game.card.CardView
import forge.game.spellability.SpellAbility
import forge.gamemodes.match.input.Input
import forge.gamemodes.match.input.InputConfirm
import forge.gamemodes.match.input.InputPayMana
import forge.gamemodes.match.input.InputSelectManyBase
import forge.gamemodes.match.input.InputSelectStackItems
import forge.gamemodes.match.input.InputSelectTargets
import forge.util.Localizer
import leyline.FaultContainment
import java.util.concurrent.CountDownLatch

/**
 * Ends the wait when Forge opens a desktop input. No client can answer one, so without this the game
 * thread would wait for ever.
 *
 * Forge has shown the input by the time it waits: it named the card and set the Cancel button. When Cancel
 * is offered and declines, it is pressed and the game goes on; the player neither chose a card nor paid.
 * Otherwise the game ends with an error, because every other answer would be a guess at the player's choice.
 */
internal class UnansweredInput(
    private val waiting: () -> Input?,
    private val ability: () -> SpellAbility?,
) {
    private var card: CardView? = null
    private var cancelLabel: String? = null
    private var cancelEnabled = false

    fun shownFor(card: CardView?) {
        this.card = card
    }

    fun offers(
        cancelLabel: String,
        cancelEnabled: Boolean,
    ) {
        this.cancelLabel = cancelLabel
        this.cancelEnabled = cancelEnabled
    }

    fun await(done: CountDownLatch) {
        // Forge opens the latch itself when the game is over or the input finished while it was shown.
        if (done.count == 0L) return
        val input = waiting()
        val declinable = input?.takeIf(::declines)
        val sa = ability()
        val name = input?.let(::typeName) ?: "desktop input"
        val source = card?.name ?: sa?.hostCard?.name ?: "no card"
        val outcome = if (declinable != null) "it is declined" else "it cannot be declined, so the game ends"
        val fault = UnansweredInputException("Nobody can answer Forge's $name for $source (${sa?.description ?: "no ability"}); $outcome")
        FaultContainment.report(name, source, fault, outcome)
        if (declinable == null) throw fault
        declinable.selectButtonCancel()
        if (done.count != 0L) throw fault
    }

    /** Forge opens some inputs as anonymous subclasses, which have no name of their own. */
    private fun typeName(input: Input): String =
        generateSequence<Class<*>>(input.javaClass) { it.superclass }.first { !it.isAnonymousClass }.simpleName

    /**
     * Cancel is a refusal only here: it means "attack with all" on an attack and "end turn" on priority, and
     * Forge gives the button another label where it does something else, such as selecting all to proliferate.
     */
    private fun declines(input: Input): Boolean =
        cancelEnabled &&
            when (input) {
                is InputConfirm -> cancelLabel == Localizer.getInstance().getMessage("lblNo")
                is InputPayMana, is InputSelectManyBase<*>, is InputSelectTargets, is InputSelectStackItems ->
                    cancelLabel == Localizer.getInstance().getMessage("lblCancel")
                else -> false
            }
}

/** Forge asked through a desktop input, which no client can answer. */
class UnansweredInputException(
    message: String,
) : IllegalStateException(message)
