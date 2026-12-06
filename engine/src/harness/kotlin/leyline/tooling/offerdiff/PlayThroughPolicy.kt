package leyline.tooling.offerdiff

import leyline.copilot.SimDecision
import leyline.tooling.headless.MatchFlowHarness
import leyline.tooling.simclient.ActionAttemptLedger
import leyline.tooling.simclient.ActivePrompt
import leyline.tooling.simclient.GreedyPromptPolicy
import leyline.tooling.simclient.SimPromptResponse
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType

/**
 * The greedy policy's first legal answer from the request alone, except that a
 * selection that allows none takes its first option: choosing nothing exercises
 * nothing, as declining an optional action would.
 */
internal class PlayThroughPolicy(
    harness: MatchFlowHarness,
) : GreedyPromptPolicy(harness) {
    override fun respondToPrompt(
        prompt: ActivePrompt,
        attempts: ActionAttemptLedger,
    ): SimPromptResponse = takeOneWhenNoneRequired(prompt) ?: super.respondToPrompt(prompt, attempts)

    private fun takeOneWhenNoneRequired(prompt: ActivePrompt): SimPromptResponse? {
        if (prompt.type != GREMessageType.SelectNreq) return null
        val req = prompt.msg.selectNReq
        if (req.minSel > 0 || req.maxSel <= 0 || req.idsCount == 0) return null
        return SimPromptResponse(SimDecision.SelectN(req.idsList.take(1)))
    }
}
