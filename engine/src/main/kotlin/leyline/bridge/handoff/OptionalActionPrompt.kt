package leyline.bridge.handoff

import forge.game.card.Card

/**
 * The prompt of an `OptionalActionMessage` that states the optional action's own question.
 * [number] fills the count the prompt text names (`{2, Number}`) and [card] the other card it
 * names (`{2, CardId}`), either sent as its second parameter.
 */
data class OptionalActionPrompt(
    val promptId: Int,
    val number: Int? = null,
    val card: Card? = null,
)
