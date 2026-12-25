package leyline.bridge.handoff

import leyline.bridge.types.AskingAbility

class StaticChoiceInteractionTimeoutException : RuntimeException("Static-choice interaction timed out")

/** The player cancelled a static choice that allowed it. */
class StaticChoiceCancelledException : RuntimeException(null, null, false, false)

/** Blocking engine-thread shell contract for static enum SelectN prompts. */
interface StaticChoiceInteractionRuntime {
    /** Indices of [request]'s options the published request would let the player choose. */
    fun shownOptions(request: PromptRequest): List<Int>

    fun awaitSelection(
        request: PromptRequest,
        timeoutMs: Long?,
    ): List<Int>

    /** Takes [trigger] off the stack its question was shown with: it was asked for modes and none was chosen. */
    fun retireUnchosen(trigger: AskingAbility.BeingPutOnStack)
}
