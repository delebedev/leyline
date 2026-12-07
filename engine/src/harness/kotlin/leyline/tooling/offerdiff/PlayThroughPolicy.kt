package leyline.tooling.offerdiff

import leyline.copilot.DefaultDecisions
import leyline.copilot.SimDecision
import leyline.tooling.headless.MatchFlowHarness
import leyline.tooling.simclient.ActionAttemptLedger
import leyline.tooling.simclient.ActivePrompt
import leyline.tooling.simclient.GreedyPromptPolicy
import leyline.tooling.simclient.SimPromptResponse
import leyline.tooling.simclient.SimPromptResponseValue
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.OptionContext
import wotc.mtgo.gre.external.messaging.Messages.SelectAction
import wotc.mtgo.gre.external.messaging.Messages.SelectionListType

/**
 * The greedy policy's first legal answer from the request alone, with three
 * changes that answer what the request states in full:
 * - a selection that allows none takes its first option, since choosing nothing
 *   exercises nothing, as declining an optional action would;
 * - a cost selection (a payment that allows none, such as "discard two cards")
 *   takes as many as it allows, since the cost is paid in full or not at all;
 * - a static list sent without ids, such as odd or even, takes the list's own
 *   default ([DefaultDecisions.staticListFallback]).
 *
 * [variant] above 0 takes another legal answer, for a row whose first answers
 * changed nothing: targets, selections and numbers each take their [variant]th
 * alternative (see [alternative]). [varied] tells whether any answer differed
 * from the first legal one, so a row with nothing to vary is not retried again.
 */
internal class PlayThroughPolicy(
    harness: MatchFlowHarness,
    private val variant: Int = 0,
) : GreedyPromptPolicy(harness) {
    var varied: Boolean = false
        private set

    override fun respondToPrompt(
        prompt: ActivePrompt,
        attempts: ActionAttemptLedger,
    ): SimPromptResponse {
        val first = firstAnswer(prompt) ?: super.respondToPrompt(prompt, attempts)
        if (variant == 0) return first
        val other = alternative(prompt, (first.value as? SimPromptResponseValue.Decision)?.decision) ?: return first
        varied = true
        return SimPromptResponse(other)
    }

    private fun firstAnswer(prompt: ActivePrompt): SimPromptResponse? {
        if (prompt.type != GREMessageType.SelectNreq) return null
        val req = prompt.msg.selectNReq
        DefaultDecisions.staticListFallback(prompt.msg)?.let { return SimPromptResponse(SimDecision.SelectN(it)) }
        if (req.minSel > 0 || req.maxSel <= 0 || req.idsCount == 0) return null
        val count = if (req.optionContext == OptionContext.Payment) req.maxSel else 1
        return SimPromptResponse(SimDecision.SelectN(req.idsList.take(count)))
    }

    /**
     * The [variant]th other legal answer, or null when the request has none:
     * - a number counts down from the first answer to the minimum, then up from it;
     * - targets and selections take as many as allowed when that is more than
     *   the first answer, then the first answer's count starting one option later
     *   each time.
     */
    private fun alternative(
        prompt: ActivePrompt,
        first: SimDecision?,
    ): SimDecision? =
        when (first) {
            is SimDecision.NumericInput -> {
                val req = prompt.msg.numericInputReq
                val values = (first.value - 1 downTo req.minValue) + (first.value + 1..req.maxValue.coerceAtMost(first.value + MAX_ABOVE))
                values.getOrNull(variant - 1)?.let { SimDecision.NumericInput(it) }
            }
            is SimDecision.SelectN -> {
                val req = prompt.msg.selectNReq
                if (req.listType == SelectionListType.Static && req.idsCount == 0) {
                    null
                } else {
                    shifted(
                        req.idsList,
                        first.selectedInstanceIds.size,
                        req.maxSel,
                    )?.let { SimDecision.SelectN(it) }?.takeIf { it != first }
                }
            }
            is SimDecision.SelectTargets -> {
                val chosen =
                    prompt.msg.selectTargetsReq.targetsList.associate { selection ->
                        val legal =
                            selection.targetsList
                                .filter { it.legalAction == SelectAction.Select_a1ad && it.targetInstanceId != 0 }
                                .map { it.targetInstanceId }
                        val count = first.targetGroups[selection.targetIdx]?.size ?: 0
                        selection.targetIdx to
                            (shifted(legal, count, selection.maxTargets) ?: first.targetGroups[selection.targetIdx].orEmpty())
                    }
                SimDecision.SelectTargets(chosen).takeIf { it != first }
            }
            else -> null
        }

    /**
     * The [variant]th other choice of [count] from [options]: all [max] first
     * when that is more, then the same count starting one option later each time.
     */
    private fun shifted(
        options: List<Int>,
        count: Int,
        max: Int,
    ): List<Int>? {
        if (options.size < 2 || count == 0) return null
        val fullest = options.take(if (max > 0) max else options.size).takeIf { it.size > count }
        val rotations = (1 until options.size).map { start -> (options.drop(start) + options.take(start)).take(count) }
        return (listOfNotNull(fullest) + rotations).getOrNull(variant - 1)
    }

    private companion object {
        /** How far above the first answer a number is tried. */
        const val MAX_ABOVE = 2
    }
}
