package leyline.behavior.cards

import forge.game.card.CounterType
import forge.game.zone.ZoneType
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest

/**
 * Bristly Bill, Spine Sower: "{3}{G}{G}: Double the number of +1/+1 counters on each creature you
 * control." Doubling a creature with hundreds of millions of counters must cost about as much as
 * doubling one with a few: no step may do work per counter added. Work per counter takes tens of
 * seconds at 2^29, so the bound is generous and still fails clearly when the cost grows with the count.
 */
class CounterDoublingScaleTest :
    SessionTest({
        val start = 1 shl 29

        session(
            "doubling a creature with 2^29 +1/+1 counters does no work per counter",
            fullControl = true,
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Bristly Bill, Spine Sower;Mossborn Hydra|Counters:P1P1=$start;Forest;Forest;Forest;Forest;Forest
                humanlibrary=Forest;Forest;Forest
                ailibrary=Forest;Forest;Forest
            """,
        ) {
            val hydra = human.getZone(ZoneType.Battlefield).cards.single { it.name == "Mossborn Hydra" }
            val started = System.nanoTime()
            activateAbility("Bristly Bill, Spine Sower").shouldBeTrue()
            passUntil(maxPasses = 10) { game().stack.isEmpty }.shouldBeTrue()
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            hydra.getCounters(CounterType.getType("P1P1")) shouldBe start * 2
            elapsedMs shouldBeLessThan 5_000L
        }
    })
