package leyline.testkit

import leyline.bridge.handoff.PromptOptionGapRecord
import leyline.bridge.handoff.optionGaps
import leyline.bridge.types.SeatId
import leyline.game.state.GameBridge

/** Every prompt option gap the session's prompt bridges recorded, in seat order. */
fun GameBridge.promptOptionGaps(): List<PromptOptionGapRecord> = allSeatIds().sorted().flatMap { promptBridge(SeatId(it)).optionGaps }

/**
 * The failure for a session that hid or misfit a Forge option, or null when every option
 * was shown or dropped under a named rule. [cause] is a failure the session already hit; it
 * is attached so the gap, which usually explains it, is reported first.
 */
fun GameBridge.promptOptionGapFailure(cause: Throwable? = null): PromptOptionGapError? {
    if (cause is PromptOptionGapError) return null
    val gaps = promptOptionGaps()
    if (gaps.isEmpty()) return null
    val lines =
        gaps.joinToString("\n") { gap ->
            val dropped = gap.optionIndices.map { gap.options.getOrNull(it) }
            "  ${gap.gap} ${gap.promptType}/${gap.semantic} \"${gap.message}\" options=$dropped${gap.detail?.let { " ($it)" }.orEmpty()}"
        }
    return PromptOptionGapError("Prompt lost Forge options:\n$lines").apply { cause?.let(::addSuppressed) }
}

/** A session prompt hid or misfit Forge options. */
class PromptOptionGapError(
    message: String,
) : AssertionError(message)

/** Fails when any prompt of this session hid or misfit a Forge option. */
fun GameBridge.checkNoPromptOptionGaps() {
    promptOptionGapFailure()?.let { throw it }
}
