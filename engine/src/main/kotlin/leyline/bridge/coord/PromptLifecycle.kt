package leyline.bridge.coord

import leyline.bridge.types.SeatId
import leyline.game.PendingPromptCut
import leyline.game.bundle.PROMPT_GRE_TYPES
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage

/** Common lifecycle owned by the match prompt-runtime inventory. */
internal interface PromptLifecycle {
    fun current(): Any?

    fun terminate(cause: Throwable)

    fun reset()
}

/** A prompt lifecycle that can report its read-only terminal-cut candidate. */
internal interface PromptTerminalCutOwner : PromptLifecycle {
    fun terminalCutCandidateLocked(): PromptTerminalCutCandidate?
}

internal data class PromptTerminalCutCandidate(
    val priority: PromptTerminalPriority,
    val cut: PendingPromptCut<*>,
)

/**
 * The request a pending prompt waits on, which a reconnect re-sends under a fresh msgId and
 * game state. [bindLocked] moves the prompt's correlation to that copy, given with the whole
 * reconnect batch, so only an answer to the copy resolves the prompt.
 */
internal class PromptReconnectHorizon(
    val priority: PromptTerminalPriority,
    val request: GREToClientMessage,
    val bindLocked: (resent: GREToClientMessage, batch: List<GREToClientMessage>) -> Unit,
)

/** A prompt lifecycle whose pending request survives a reconnect. */
internal interface PromptReconnectOwner {
    /** Called under the feed lock; null when nothing is awaiting the player's answer. */
    fun reconnectHorizonLocked(): PromptReconnectHorizon?
}

/** The request message among a prompt's published [messages] for [seatId]. */
internal fun promptRequest(
    messages: List<GREToClientMessage>,
    seatId: SeatId,
): GREToClientMessage? =
    messages.lastOrNull { message ->
        message.type in PROMPT_GRE_TYPES && (message.systemSeatIdsCount == 0 || seatId.value in message.systemSeatIdsList)
    }

/** Inner prompt cuts take precedence over the outer windows that led to them. */
internal enum class PromptTerminalPriority {
    OneShotPayCosts,
    ManaSourcePayment,
    Search,
    Replacement,
    Distribution,
    Order,
    Grouping,
    CardSelect,
    StaticChoice,
    ModalChoice,
    ResolutionCastCost,
    RevealChoice,
    Blocking,
    Targeting,
    DeferredCast,
}
