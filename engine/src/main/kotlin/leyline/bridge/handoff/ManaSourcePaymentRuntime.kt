package leyline.bridge.handoff

import forge.game.card.Card
import forge.game.player.Player
import forge.game.spellability.SpellAbility

/** Blocking engine-thread shell contract for Convoke, Improvise, Waterbend and optional mana payment. */
interface ManaSourcePaymentRuntime {
    fun awaitPayment(
        request: PromptRequest,
        candidateHandles: List<Card>,
        timeoutMs: Long?,
        payingAbility: SpellAbility? = null,
        payer: Player? = payingAbility?.activatingPlayer,
    ): ManaSourcePaymentResult

    fun recordFinalPayment(value: FinalManaSourcePaymentValue)

    /** The Forge ids of the permanents already chosen for the open payment; Forge has not tapped them yet. */
    fun chosenPermanents(): Set<Int> = emptySet()
}
