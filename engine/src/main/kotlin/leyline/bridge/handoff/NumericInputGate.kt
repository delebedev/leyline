package leyline.bridge.handoff

import forge.game.spellability.SpellAbility
import forge.game.trigger.WrappedAbility
import leyline.bridge.types.ForgeCardId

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
    /** [source] is the spell or ability asking; a non-spell ability is named as the request's source. */
    @Suppress("UnusedParameter")
    fun await(
        source: SpellAbility?,
        min: Int,
        max: Int,
        defaultOnTimeout: Int,
        logContext: String,
        instruction: String? = null,
    ): Int {
        val sourceCard = source?.hostCard ?: return min
        return interactionRuntime.awaitNumeric(
            BlockingInteraction.Numeric(
                sourceId = ForgeCardId(sourceCard.id),
                min = min,
                max = max,
                defaultValue = defaultOnTimeout,
                instruction = instruction,
                sourceAbilityIds = if (source.isSpell) emptyList() else stackAbilityIds(source),
            ),
            timeoutMs = blockingPromptTimeout(promptDeadlines, actionBridge?.getTimeoutMs(), BLOCKING_PROMPT_FALLBACK_TIMEOUT_MS),
        )
    }

    /**
     * A trigger resolves on the stack as a [WrappedAbility] with its own ID, while one still being
     * put there is reserved under the ID of the ability it wraps. The wrapper, if any, comes first.
     */
    private fun stackAbilityIds(source: SpellAbility): List<Int> {
        val root = source.rootAbility
        val wrapper =
            root.hostCard
                ?.game
                ?.stack
                ?.firstOrNull { (it.spellAbility as? WrappedAbility)?.wrappedAbility === root }
                ?.spellAbility
                ?.id
        return listOfNotNull(wrapper, root.id).filter { it > 0 }.distinct()
    }
}
