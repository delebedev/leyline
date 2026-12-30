package leyline.bridge.interaction

import forge.game.card.Card
import leyline.bridge.handoff.OptionalActionPrompt

/** Argument bindings for the generated OptionalPromptCatalog. See ADR 0024. */
internal class CountedPrompt(
    private val fixed: Map<Int, Int>,
    private val variable: Int? = null,
) {
    /** A fixed-only question such as paying energy has no fallback for other amounts. */
    operator fun invoke(amount: Int): OptionalActionPrompt? {
        if (amount < 1) return null
        return fixed[amount]?.let { OptionalActionPrompt(it) }
            ?: variable?.let { OptionalActionPrompt(it, number = amount) }
    }
}

internal class RecipientPrompt(
    private val id: Int,
) {
    operator fun invoke(card: Card) = OptionalActionPrompt(id, card = card)
}

internal class SimplePrompt(
    private val id: Int,
) {
    operator fun invoke() = OptionalActionPrompt(id)
}
