package leyline.copilot

import leyline.bridge.types.SeatId
import leyline.game.snapshot.GsmSnapshot
import leyline.testkit.MatchFlowHarness
import leyline.testkit.TestCardRegistry
import wotc.mtgo.gre.external.messaging.Messages.ClientToGREMessage
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage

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
    return SnapshotConsult.consult(state(), prompt, 1, TestCardRegistry.repo, deckCards = deckCards).proposal
}

/** Seat 1's view of the running game, as a consult gets it. */
internal fun MatchFlowHarness.state(): GameStateMessage =
    StateMapper
        .buildFromSnapshot(GsmSnapshot.capture(game(), bridge, "consult", 0), 0, "consult", bridge, viewingSeatId = 1)
        .gsm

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
