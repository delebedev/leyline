package leyline.bridge.coord

import forge.game.spellability.SpellAbility
import leyline.bridge.handoff.NumericInputGate

/**
 * One player's side of a life-bidding auction (Pain's Reward, Mages' Contest, Illicit Auction).
 * Forge asks whether to top the high bid, then the raise; the raise prompt names the life bid
 * and the high bid it tops.
 */
class LifeBidding(
    private val staticChoices: StaticChoiceCoordinator,
    private val numericInputGate: NumericInputGate,
) {
    private var toppedBid: Int? = null

    fun confirm(
        sa: SpellAbility,
        message: String,
        bid: Int,
        holdsBid: Boolean,
    ): Boolean =
        staticChoices.confirmBid(sa, message, bid, holdsBid).also { tops ->
            toppedBid = if (tops) bid else null
        }

    /**
     * The opening bid, or the raise over the high bid this player just chose to top. A raise
     * that times out answers 0, which Forge takes as declining to bid: the high bid stands.
     */
    fun chooseNumber(
        sa: SpellAbility,
        min: Int,
        max: Int,
    ): Int {
        val high = toppedBid.also { toppedBid = null }
        return numericInputGate.await(
            sourceCard = sa.hostCard,
            min = min,
            max = max,
            defaultOnTimeout = if (high != null) 0 else min,
            logContext = "lifeBid",
            instruction = high?.let { "Life bid: raise the high bid of $it life by" } ?: "Life bid: choose the opening bid",
        )
    }
}
