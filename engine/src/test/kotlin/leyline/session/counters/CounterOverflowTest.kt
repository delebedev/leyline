package leyline.session.counters

import forge.game.card.CounterEnumType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest

class CounterOverflowTest :
    SessionTest({
        session(
            "doubling a counter pile stops at 9999 and the game continues",
            fullControl = true,
            puzzle =
                """
                [state]
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Forest
                humanbattlefield=Mossborn Hydra|Counters:P1P1=6000
                humanlibrary=Island;Island;Island
                ailibrary=Forest;Forest;Forest
                """.trimIndent(),
        ) {
            playLand("Forest").shouldBeTrue()
            passUntil(maxPasses = 5) { bridge.getGame()!!.stack.isEmpty }
            val hydra = human.battlefield.card("Mossborn Hydra")

            assertSoftly {
                hydra.getCounters(CounterEnumType.P1P1) shouldBe 9999
                hydra.netPower shouldBe 9999
                bridge.getGame()!!.isGameOver shouldBe false
            }
        }
    })
