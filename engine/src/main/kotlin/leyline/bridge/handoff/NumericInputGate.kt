package leyline.bridge.handoff

import forge.game.card.Card
import forge.game.player.PlayerController
import leyline.bridge.types.ForgeCardId

/** A request for a number as Forge put it, ready to put to another controller of the same player. */
typealias ForgeAmountQuestion = (PlayerController) -> Int?

/**
 * Publishes coordinator-owned numeric interactions for integer ranges,
 * announced amounts, and repeatable keyword costs.
 *
 * Mirrors [OptionalActionGate] — a `Cost$ X` triggered/activated ability lands in
 * Forge's `PlayerController.chooseNumber`, the override publishes the value and blocks
 * until the response handler submits the answer.
 *
 * Threading: [await] runs on the Forge engine thread. It blocks until the Netty
 * session thread completes the future via the response handler. On timeout, returns
 * [defaultOnTimeout] (`0` is the conventional default — payment of 0 is always safe).
 */
class NumericInputGate(
    private val actionBridge: GameActionBridge?,
    private val interactionRuntime: BlockingInteractionRuntime,
    /** False when the host has no prompt failsafe: the prompt then waits for the player. */
    private val promptDeadlines: Boolean,
) {
    /** Forge's question behind the number that is open now; null when none is open or the site names none. */
    @Volatile
    var openQuestion: ForgeAmountQuestion? = null
        private set

    @Suppress("UnusedParameter")
    fun await(
        sourceCard: Card?,
        min: Int,
        max: Int,
        defaultOnTimeout: Int,
        logContext: String,
        instruction: String? = null,
        sourceAbilityIds: List<Int> = emptyList(),
        genericXReduction: Int? = null,
        question: ForgeAmountQuestion? = null,
    ): Int {
        if (sourceCard == null) return min
        openQuestion = question
        return try {
            interactionRuntime.awaitNumeric(
                BlockingInteraction.Numeric(
                    sourceId = ForgeCardId(sourceCard.id),
                    min = min,
                    max = max,
                    defaultValue = defaultOnTimeout,
                    instruction = instruction,
                    sourceAbilityIds = sourceAbilityIds,
                    genericXReduction = genericXReduction,
                ),
                timeoutMs = blockingPromptTimeout(promptDeadlines, actionBridge?.getTimeoutMs(), BLOCKING_PROMPT_FALLBACK_TIMEOUT_MS),
            )
        } finally {
            openQuestion = null
        }
    }
}
