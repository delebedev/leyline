package leyline.testkit

import leyline.bridge.handoff.PromptOptionGap
import leyline.bridge.handoff.PromptOptionGapRecord
import leyline.bridge.handoff.droppedOptionGapCount
import leyline.bridge.handoff.optionGaps
import leyline.bridge.types.SeatId
import leyline.game.state.GameBridge

/** Every prompt option gap the session's prompt bridges recorded, in seat order. */
fun GameBridge.promptOptionGaps(): List<PromptOptionGapRecord> = allSeatIds().sorted().flatMap { promptBridge(SeatId(it)).optionGaps }

/** Gaps the session's prompt bridges evicted by their cap, unseen by [promptOptionGaps]. */
fun GameBridge.droppedPromptOptionGaps(): Int = allSeatIds().sumOf { promptBridge(SeatId(it)).droppedOptionGapCount }

/**
 * The failure for a session that hid or misfit a Forge option outside [expected], or evicted
 * gaps it can no longer judge; null otherwise. [cause] is a failure the session already hit;
 * it is attached so the gap, which usually explains it, is reported first.
 */
fun GameBridge.promptOptionGapFailure(
    cause: Throwable? = null,
    expected: Set<PromptOptionGap> = emptySet(),
): PromptOptionGapError? {
    if (cause is PromptOptionGapError) return null
    val gaps = promptOptionGaps().filter { it.gap !in expected }
    val dropped = droppedPromptOptionGaps()
    if (gaps.isEmpty() && dropped == 0) return null
    val overflow = if (dropped > 0) "\n  $dropped earlier gaps evicted by the history cap" else ""
    val lines =
        gaps.joinToString("\n") { gap ->
            val dropped = gap.optionIndices.map { gap.options.getOrNull(it) }
            "  ${gap.gap} ${gap.promptType}/${gap.semantic} \"${gap.message}\" options=$dropped${gap.detail?.let { " ($it)" }.orEmpty()}"
        }
    return PromptOptionGapError("Prompt lost Forge options:\n$lines$overflow").apply { cause?.let(::addSuppressed) }
}

/** A session prompt hid or misfit Forge options. */
class PromptOptionGapError(
    message: String,
) : AssertionError(message)

/** Fails when any prompt of this session hid or misfit a Forge option. */
fun GameBridge.checkNoPromptOptionGaps() {
    promptOptionGapFailure()?.let { throw it }
}
