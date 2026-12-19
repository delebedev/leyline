package leyline.bridge.interaction

import forge.game.card.Card
import forge.game.replacement.ReplaceDraw
import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import leyline.UnitTag

class OptionalReplacementRunTest :
    FunSpec({
        tags(UnitTag)

        fun choices() = (1..3).map { ReplaceDraw(mapOf("Optional" to "True"), Card(it, null), true) }

        test("a pick confirms only the chosen effect and only once") {
            val effects = choices()
            val run = OptionalReplacementRun()
            assertSoftly {
                run.start(effects, effects[1]) shouldBe effects[1]
                run.confirm(effects[0]) shouldBe null
                run.confirm(effects[1]) shouldBe true
                run.confirm(effects[1]) shouldBe null
            }
        }

        test("a partial decline expires when Forge unwinds before offering the remaining effects again") {
            val offered = choices().toMutableList()
            val run = OptionalReplacementRun()
            val first = run.start(offered, null)
            offered.remove(first)
            first.setHasRun(true)
            run.confirm(first) shouldBe false
            run.resume(offered) shouldBe offered.first()

            first.setHasRun(false)
            run.resume(offered) shouldBe null
            run.confirm(offered.first()) shouldBe null
        }

        test("a different offer retires the decline even while the first chain is live") {
            val (first, second, other) = choices()
            val run = OptionalReplacementRun()
            run.start(listOf(first, second), null)
            first.setHasRun(true)
            assertSoftly {
                run.confirm(first) shouldBe false
                run.resume(listOf(second, other)) shouldBe null
                run.confirm(second) shouldBe null
            }
        }
    })
