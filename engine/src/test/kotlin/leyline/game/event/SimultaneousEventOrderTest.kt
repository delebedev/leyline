package leyline.game.event

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.SeatId

class SimultaneousEventOrderTest :
    FunSpec({
        tags(UnitTag)

        fun counters(type: String) = GameEvent.CountersChanged(ForgeCardId(7), type, 0, 1)

        val lifelink = GameEvent.LifeChanged(SeatId(1), 20, 21)

        test("counters put on one card together come in counter type order") {
            val events = listOf(counters("P1P1"), counters("FLYING"), lifelink, counters("STUN"), counters("LOYALTY"))

            SimultaneousEventOrder.canonical(events) shouldBe
                listOf(counters("FLYING"), counters("P1P1"), lifelink, counters("LOYALTY"), counters("STUN"))
        }
    })
