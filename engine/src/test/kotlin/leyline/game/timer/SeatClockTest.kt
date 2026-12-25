package leyline.game.timer

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import leyline.UnitTag

class SeatClockTest :
    FunSpec({
        tags(UnitTag)

        val clock = SeatClock.inactivityOnly(2)

        fun SeatClock.elapsed(nowMs: Long) = timers.single().elapsedMs(nowMs)

        test("only an open request uses time, and an answer gives all of it back") {
            val asked = clock.requested(1_000)
            val replaced = asked.requested(5_000)
            val answered = replaced.answered()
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
    })
