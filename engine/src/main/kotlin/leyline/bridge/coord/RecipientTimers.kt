package leyline.bridge.coord

import leyline.game.timer.SeatClock
import leyline.game.timer.SeatTimer
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameStage
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.GameStateType

/**
 * Puts the running match's timers into the states one recipient is sent (protocol: stream/Timers).
 *
 * A `Full` state carries every timer, a `Diff` the timers that changed since the last ones this recipient
 * received. At the end of the game the first final state does that, and the one after it stops a clock that
 * still ran. With turn clocks the players name their timers and the game its timeout policy.
 */
internal class RecipientTimers {
    private var sent = emptyList<SeatTimer>()

    fun stamp(
        messages: List<GREToClientMessage>,
        reading: ClockReading,
    ): List<GREToClientMessage> {
        val end = messages.indexOfFirst { it.gameStateMessage.gameInfo.stage == GameStage.GameOver }
        return messages.mapIndexed { index, message ->
            if (message.hasTimerStateMessage()) {
                val seat = message.timerStateMessage.seatId
                sent = sent.filter { it.seat != seat } + reading.timers.filter { it.seat == seat }
            }
            if (!message.hasGameStateMessage()) return@mapIndexed message
            val state = message.gameStateMessage
            val current =
                when {
                    end in 0..<index -> reading.timers.map { it.stop(reading.atMs) }
                    index == end -> reading.timers
                    else -> reading.atStates[state.gameStateId] ?: reading.timers
                }
            val timers =
                when {
                    state.type == GameStateType.Full -> current
                    index < end -> emptyList()
                    else -> current - sent.toSet()
                }
            if (timers.isNotEmpty()) sent = current
            message
                .toBuilder()
                .apply {
                    gameStateMessageBuilder.clearTimers().addAllTimers(timers.map { it.info(reading.atMs) })
                    if (reading.turnClocks) gameStateMessageBuilder.describeTurnClocks(reading)
                }.build()
        }
    }

    private fun GameStateMessage.Builder.describeTurnClocks(reading: ClockReading) {
        playersBuilderList.forEach { player ->
            player.clearTimerIds().addAllTimerIds(reading.timers.filter { it.seat == player.systemSeatNumber }.map { it.id })
        }
        if (hasGameInfo()) {
            gameInfoBuilder
                .setMaxTimeoutCount(SeatClock.MAX_TIMEOUTS)
                .setMaxPipCount(SeatClock.MAX_PIPS)
                .setTimeoutDurationSec(SeatClock.TIMEOUT_SEC)
        }
    }
}
