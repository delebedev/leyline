package leyline.bridge.handoff

import forge.game.card.CardCollectionView
import forge.game.spellability.SpellAbility
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.SeatId

/**
 * Publishes the pile a player chose (CR 700.3) as one object `ChoiceResult` row per card in
 * it, or a `-1` row for an empty pile, so the player who separated the piles sees the choice.
 * The rows name [sa]'s card as their source.
 */
fun InteractivePromptBridge.recordChosenPile(
    sa: SpellAbility,
    pile1: CardCollectionView,
    pile2: CardCollectionView,
    pile1Chosen: Boolean,
    chooserSeatId: SeatId,
) {
    val source = sa.hostCard?.id?.takeIf { it > 0 } ?: return
    val resolver = forgeIidResolver ?: return
    val chosen = if (pile1Chosen) pile1 else pile2
    chosen.map { resolver(ForgeCardId(it.id)).value }.ifEmpty { listOf(-1) }.forEach { value ->
        journal.record(PromptSideEffect.ChoiceResult(ForgeCardId(source), chooserSeatId, value, sentiment = 1))
    }
}
