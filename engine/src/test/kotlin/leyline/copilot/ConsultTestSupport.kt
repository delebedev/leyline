package leyline.copilot

import leyline.bridge.types.SeatId
import leyline.game.snapshot.GsmSnapshot
import leyline.testkit.MatchFlowHarness
import leyline.testkit.TestCardRegistry
import wotc.mtgo.gre.external.messaging.Messages.ClientToGREMessage
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage

/**
 * Seat 1's consult on [prompt]: against the running game (`live`) or a board rebuilt from its state
 * (`snapshot`). Without [deckCards] the rebuilt libraries are five filler cards.
 */
internal fun MatchFlowHarness.consult(
    source: String,
    prompt: GREToClientMessage,
    deckCards: List<Int>? = null,
): CopilotProposal {
    if (source == "live") return CopilotProposalService(bridge, SeatId(1)).propose(prompt)
    val snapshot = GsmSnapshot.capture(game(), bridge, "consult", 0)
    val gsm = StateMapper.buildFromSnapshot(snapshot, 0, "consult", bridge, viewingSeatId = 1).gsm
    return SnapshotConsult.consult(gsm, prompt, 1, TestCardRegistry.repo, deckCards = deckCards).proposal
}

/** Sends the proposal's one response as it was encoded. */
internal fun MatchFlowHarness.deliver(proposal: CopilotProposal) {
    val bytes =
        proposal.responses
            .single()
            .chunked(2)
            .map { it.toInt(16).toByte() }
            .toByteArray()
    send(ClientToGREMessage.parseFrom(bytes))
    drainSink()
}
