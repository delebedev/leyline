package leyline.bridge.handoff

import forge.game.card.Card
import forge.game.spellability.SpellAbility
import wotc.mtgo.gre.external.messaging.Messages.CardMechanicType

/**
 * The prompt of an `OptionalActionMessage` that states the optional action's own question.
 * [number] fills the count the prompt text names (`{2, Number}`) and [card] the other card it
 * names (`{2, CardId}`), either sent as its second parameter.
 * [effectSource] binds the request to the resolving effect instead of the preview card.
 */
data class OptionalActionPrompt(
    val promptId: Int,
    val number: Int? = null,
    val card: Card? = null,
    val effectSource: SpellAbility? = null,
    val mechanicTypes: List<CardMechanicType> = emptyList(),
)
