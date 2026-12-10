package leyline.bridge.handoff

import forge.game.card.Card
import forge.game.spellability.SpellAbility

/** Blocking engine-thread shell contract for Convoke, Improvise, and Waterbend payment. */
interface ManaSourcePaymentRuntime {
    fun awaitPayment(
        request: PromptRequest,
        candidateHandles: List<Card>,
        timeoutMs: Long?,
        payingAbility: SpellAbility? = null,
    ): ManaSourcePaymentResult

    fun recordFinalPayment(value: FinalManaSourcePaymentValue)
}
