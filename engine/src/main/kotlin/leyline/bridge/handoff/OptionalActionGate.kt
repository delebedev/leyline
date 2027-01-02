package leyline.bridge.handoff

import forge.game.card.Card
import forge.game.player.PlayerController
import leyline.bridge.types.ForgeCardId

/**
 * Narrow access surface exposed by [PlayerController] to coordinators and helpers.
 *
 * Coordinators receive an `OwnerContext` rather than a full [PlayerController]
 * reference. A full reference would let any coordinator reach any override, any
 * private helper, any PCHuman-inherited method — and the boundary would erode
 * within two refactors. Keeping the surface narrow is a compile-time fence: if a
 * coordinator needs a field or callback not on this interface, that is a signal
 * to discuss adding it rather than to widen access.
 *
 * Grows one field at a time, driven by actual coordinator need. Do not
 * pre-populate with fields a coordinator might want someday.
 *
 * See the [PlayerController] class KDoc for the state-ownership rules that
 * decide what belongs here vs. on the class vs. on [InteractivePromptBridge].
 */
interface OwnerContext {
    /** Invoke the `onStateChanged` callback so the session layer can ship updated state. */
    fun notifyStateChanged()
}

/** A yes/no question as Forge put it, ready to put to another controller of the same player. */
typealias ForgeQuestion = (PlayerController) -> Boolean

/**
 * Publishes coordinator-owned optional interaction values for the override
 * sites that share it (`confirmAction`, `confirmTrigger`,
 * `confirmReplacementEffect`, `playSaFromPlayEffect`, `payCostToPreventEffect`).
 *
 * Threading: [await] runs on the Forge engine thread. It blocks that thread
 * until the Netty session thread completes the future via
 * [leyline.match.OptionalActionHandler.onOptionalActionResp].
 */
class OptionalActionGate(
    private val actionBridge: GameActionBridge?,
    private val interactionRuntime: BlockingInteractionRuntime,
    /** False when the host has no prompt failsafe: the prompt then waits for the player. */
    private val promptDeadlines: Boolean,
) {
    /** Forge's question behind the prompt that is open now; null when none is open or the site names none. */
    @Volatile
    var openQuestion: ForgeQuestion? = null
        private set

    /**
     * Post a pending optional-action prompt, block the engine thread until the
     * client responds or the action timeout elapses, and return the accept/decline
     * decision.
     *
     * @param hostCard the card the prompt is about (null when unknown)
     * @param forceSnapshotBeforePrompt when true, the coordinator emits a full
     *   GSM before the prompt — needed for mid-resolution prompts where the
     *   client has not yet seen the pre-prompt state transition
     * @param defaultOnTimeout the value to return if the future times out (true for
     *   sites where auto-accepting is the safe fallback, false where auto-declining is)
     * @param logContext human-readable tag for timeout log lines (e.g. the override name)
     * @param sourceAbilityForgeId the resolving stack ability that owns the optional effect,
     *   when the effect belongs to one
     * @param question what Forge asked, for an automated answer
     * @param prompt the action's own question; null sends the request without a prompt
     */
    @Suppress("UnusedParameter")
    fun await(
        hostCard: Card?,
        forceSnapshotBeforePrompt: Boolean = false,
        defaultOnTimeout: Boolean,
        logContext: String,
        prompt: OptionalActionPrompt? = null,
        commanderReturn: CommanderReturnPromptContext? = null,
        freeCast: BlockingInteraction.FreeCast? = null,
        etbPayLifeReplacement: Boolean = false,
        sourceAbilityForgeId: Int? = null,
        question: ForgeQuestion? = null,
    ): Boolean {
        if (hostCard == null) return true
        openQuestion = question
        return try {
            publish(
                hostCard,
                defaultOnTimeout,
                BlockingInteraction.Optional(
                    sourceId = ForgeCardId((prompt?.effectSource?.hostCard ?: hostCard).id),
                    forceSnapshotBeforePrompt = forceSnapshotBeforePrompt,
                    customPromptId = prompt?.promptId,
                    promptNumber = prompt?.number,
                    promptCardId = prompt?.card?.let { ForgeCardId(it.id) },
                    commanderReturn = commanderReturn,
                    freeCast = freeCast,
                    etbPayLifeReplacement = etbPayLifeReplacement,
                    sourceAbilityForgeId = sourceAbilityForgeId,
                    mechanicTypes = prompt?.mechanicTypes.orEmpty(),
                ),
            )
        } finally {
            openQuestion = null
        }
    }

    /** Runs [ask], a prompt another owner publishes, with [question] open for an automated answer. */
    fun <T> asking(
        question: ForgeQuestion,
        ask: () -> T,
    ): T {
        openQuestion = question
        return try {
            ask()
        } finally {
            openQuestion = null
        }
    }

    private fun publish(
        hostCard: Card,
        defaultOnTimeout: Boolean,
        interaction: BlockingInteraction.Optional,
    ): Boolean =
        interactionRuntime.awaitOptional(
            interaction,
            sourceCard = hostCard,
            timeoutMs = blockingPromptTimeout(promptDeadlines, actionBridge?.getTimeoutMs(), BLOCKING_PROMPT_FALLBACK_TIMEOUT_MS),
            defaultOnTimeout = defaultOnTimeout,
        )
}
