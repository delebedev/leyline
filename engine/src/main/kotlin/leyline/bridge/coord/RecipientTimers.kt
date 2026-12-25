package leyline.bridge.coord

import leyline.game.timer.SeatTimer
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameStateType

/**
 * Puts the running match's timers into the states one recipient is sent (protocol: stream/Timers).
 *
 * A `Full` state carries every timer; the last `Diff` of a batch carries the timers that changed since
 * the last ones this recipient received.
 */
internal class RecipientTimers {
    private var sent = emptyList<SeatTimer>()

    fun stamp(
        messages: List<GREToClientMessage>,
        reading: ClockReading,
    ): List<GREToClientMessage> {
        val last = messages.indexOfLast { it.hasGameStateMessage() }
        return messages.mapIndexed { index, message ->
            if (!message.hasGameStateMessage()) return@mapIndexed message
            val timers =
                when {
                    message.gameStateMessage.type == GameStateType.Full -> reading.timers
                    index == last -> reading.timers - sent.toSet()
                    else -> emptyList()
                }
            if (timers.isNotEmpty()) sent = reading.timers
            message
                .toBuilder()
                .apply {
                    gameStateMessageBuilder.clearTimers().addAllTimers(timers.map { it.info(reading.atMs) })
                }.build()
        }
    }
}
