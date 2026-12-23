package leyline.bridge.coord

import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameStateType

/**
 * Names the previous state of every state one recipient is sent (protocol: Messages.prev-last-received).
 *
 * State IDs come from one counter for the whole match, and another seat's private prompt takes some of
 * them. Which state came before is therefore a fact of one recipient's delivered stream, so cut
 * materializers leave `prevGameStateId` unset and only this chain fills it in.
 */
internal class RecipientStateChain {
    private var lastGameStateId = 0

    /** Links [messages], which this recipient receives next and in this order. A `Full` state starts the chain over. */
    fun link(messages: List<GREToClientMessage>): List<GREToClientMessage> =
        messages.map { message ->
            if (!message.hasGameStateMessage()) return@map message
            val state = message.gameStateMessage
            val previous = if (state.type == GameStateType.Full) 0 else lastGameStateId
            lastGameStateId = state.gameStateId
            if (previous == 0) {
                message
            } else {
                message.toBuilder().apply { gameStateMessageBuilder.prevGameStateId = previous }.build()
            }
        }
}
