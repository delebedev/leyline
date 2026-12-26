package leyline.bridge.coord

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import leyline.game.timer.SeatClock
import wotc.mtgo.gre.external.messaging.Messages.*

class RecipientTimersTest :
    FunSpec({
        tags(UnitTag)

        val states =
            (1..3).map { id ->
                GREToClientMessage
                    .newBuilder()
                    .setGameStateMessage(GameStateMessage.newBuilder().setType(GameStateType.Diff).setGameStateId(id))
                    .build()
            }
        val request = GREToClientMessage.newBuilder().setActionsAvailableReq(ActionsAvailableReq.getDefaultInstance()).build()

        test("inactivity changes ride only the last Diff before the request") {
            val reading = ClockReading(0, SeatClock.inactivityOnly(1).requested(0).timers)
            RecipientTimers().stamp(states + request, reading).map { it.gameStateMessage.timersCount } shouldBe listOf(0, 0, 1, 0)
        }

        test("turn clocks show the reset and the next delay on their respective states") {
            val clock = SeatClock.turnClocks(1)
            val reading =
                ClockReading(
                    0,
                    clock.requested(0, TimerType.ActivePlayer).timers,
                    atStates = mapOf(1 to clock.extended(TimerType.ActivePlayer, 7).timers, 2 to clock.timers),
                    turnClocks = true,
                )
            RecipientTimers().stamp(states + request, reading).map { it.gameStateMessage.timersList.map { t -> t.durationSec } } shouldBe
                listOf(listOf(120, 145, 68, 45, 2, 150), listOf(61), listOf(2), emptyList())
        }
    })
