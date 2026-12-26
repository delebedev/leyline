package leyline.game.timer

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import wotc.mtgo.gre.external.messaging.Messages.TimerType

class SeatClockTest :
    FunSpec({
        tags(UnitTag)

        val clock = SeatClock.inactivityOnly(2)

        fun SeatClock.elapsed(nowMs: Long) = timers.single().elapsedMs(nowMs)

        test("only an open request uses time, and an answer gives all of it back") {
            val asked = clock.requested(1_000)
            val replaced = asked.requested(5_000)
            val answered = replaced.answered(6_000)
            assertSoftly {
                clock.elapsed(1_000) shouldBe 0
                asked.elapsed(5_000) shouldBe 4_000
                replaced.elapsed(6_000) shouldBe 5_000
                answered shouldBe clock
                answered.elapsed(9_000) shouldBe 0
            }
        }

        test("a withdrawn request keeps the time it used") {
            val withdrawn = clock.requested(1_000).withdrawn(4_000)
            assertSoftly {
                withdrawn.elapsed(9_000) shouldBe 3_000
                withdrawn.requested(10_000).elapsed(12_000) shouldBe 5_000
            }
        }

        test("a timer never shows more than its duration") {
            clock
                .requested(0)
                .timers
                .single()
                .info(2_000_000)
                .elapsedSec shouldBe 1020
        }

        val turns = SeatClock.turnClocks(2)

        fun SeatClock.used(nowMs: Long) = timers.associate { it.type to it.elapsedMs(nowMs) }.filterValues { it > 0 }

        fun SeatClock.running() = timers.filter { it.runningSinceMs != null }.map { it.type }.toSet()

        test("a first request starts the delay, and the turn clock runs from the moment the delay ends") {
            val asked = turns.requested(1_000, TimerType.ActivePlayer)
            val late = asked.at(3_500)
            assertSoftly {
                // protocol: Timers.delay-first
                asked.running() shouldBe setOf(TimerType.Delay_a5e2)
                asked.at(2_999) shouldBe asked
                asked.delayEndsAtMs() shouldBe 3_000
                late.running() shouldBe setOf(TimerType.ActivePlayer, TimerType.Inactivity_a5e2)
                late.used(3_500) shouldBe mapOf(TimerType.ActivePlayer to 500L, TimerType.Inactivity_a5e2 to 500L)
            }
        }

        test("an answer within two seconds uses no turn time") {
            turns
                .requested(0, TimerType.ActivePlayer)
                .answered(1_999)
                .used(9_000)
                .keys shouldBe setOf(TimerType.Delay_a5e2)
        }

        test("while the seat keeps being asked there is no new delay, and Inactivity counts only the last request") {
            val again = turns.requested(0, TimerType.NonActivePlayer).answered(5_000).requested(6_000, TimerType.NonActivePlayer)
            // protocol: Timers.inactivity-reset
            again.used(10_000) shouldBe mapOf(TimerType.NonActivePlayer to 7_000L, TimerType.Inactivity_a5e2 to 4_000L)
        }

        test("after somebody else had priority the next request has a new delay, and the turn's time stays used") {
            val answered = turns.requested(0, TimerType.NonActivePlayer).answered(5_000)
            val again = answered.priorityLeft().requested(9_000, TimerType.NonActivePlayer)
            assertSoftly {
                again.running() shouldBe setOf(TimerType.Delay_a5e2)
                again.used(10_000) shouldBe mapOf(TimerType.NonActivePlayer to 3_000L, TimerType.Delay_a5e2 to 1_000L)
                again.turnBegan().used(10_000) shouldBe emptyMap()
            }
        }

        test("before the first turn one clock without a delay measures every choice") {
            val second = turns.requested(0, TimerType.Prologue).answered(10_000).requested(20_000, TimerType.Prologue)
            second.used(25_000) shouldBe mapOf(TimerType.Prologue to 15_000L, TimerType.Inactivity_a5e2 to 5_000L)
        }
    })
