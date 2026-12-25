package leyline.bridge.coord

import leyline.game.timer.SeatTimer
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameStage
import wotc.mtgo.gre.external.messaging.Messages.GameStateType

/**
 * Puts the running match's timers into the states one recipient is sent (protocol: stream/Timers).
 *
 * A `Full` state carries every timer; the last `Diff` of a batch carries the timers that changed since
 * the last ones this recipient received. At the end of the game the first final state does that, and the
 * one after it stops a clock that still ran.
 */
internal class RecipientTimers {
    private var sent = emptyList<SeatTimer>()

    fun stamp(
        messages: List<GREToClientMessage>,
        reading: ClockReading,
    ): List<GREToClientMessage> {
        val end = messages.indexOfFirst { it.gameStateMessage.gameInfo.stage == GameStage.GameOver }
        val last = messages.indexOfLast { it.hasGameStateMessage() }
        return messages.mapIndexed { index, message ->
            if (!message.hasGameStateMessage()) return@mapIndexed message
            val current = if (end in 0..<index) reading.timers.map { it.stop(reading.atMs) } else reading.timers
            val timers =
                when {
                    message.gameStateMessage.type == GameStateType.Full -> current
                    index == last || end in 0..index -> current - sent.toSet()
                    else -> emptyList()
                }
            if (timers.isNotEmpty()) sent = current
            message
                .toBuilder()
                .apply {
                    gameStateMessageBuilder.clearTimers().addAllTimers(timers.map { it.info(reading.atMs) })
                }.build()
        }
    }
}
