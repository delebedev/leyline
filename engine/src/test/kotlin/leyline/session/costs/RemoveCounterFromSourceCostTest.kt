package leyline.session.costs

import forge.game.card.CounterEnumType
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest

/** Activated abilities whose cost removes counters of any kind from the source itself. */
class RemoveCounterFromSourceCostTest :
    SessionTest({
        val board =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=Moonlit Lamenter|Counters:M1M1=1;Reaping Willow|Counters:M1M1=2;Loch Mare|Counters:M1M1=3;Plains;Plains;Island;Island;Island;Swamp
            humangraveyard=Grizzly Bears
            humanlibrary=Island;Island;Island
            ailibrary=Forest;Forest
            aibattlefield=Grizzly Bears
            """.trimIndent()

        session("Moonlit Lamenter removes its counter and draws", puzzle = board) {
            val lamenter = human.battlefield.card("Moonlit Lamenter")

            activateAbility("Moonlit Lamenter") shouldBe true
            passUntil(maxPasses = 10) { game().stack.isEmpty && human.getZone(ZoneType.Hand).size() == 1 }

            assertSoftly {
                lamenter.getCounters(CounterEnumType.M1M1) shouldBe 0
                human.getZone(ZoneType.Hand).size() shouldBe 1
            }
        }

        session("Loch Mare removes one counter and draws", puzzle = board) {
            val mare = human.battlefield.card("Loch Mare")

            activateAbility("Loch Mare", 0) shouldBe true
            passUntil(maxPasses = 10) { game().stack.isEmpty && human.getZone(ZoneType.Hand).size() == 1 }

            assertSoftly {
                mare.getCounters(CounterEnumType.M1M1) shouldBe 2
                human.getZone(ZoneType.Hand).size() shouldBe 1
            }
        }

        session("Reaping Willow removes two counters and returns its target", puzzle = board) {
            val willow = human.battlefield.card("Reaping Willow")
            val bears = human.getZone(ZoneType.Graveyard).cards.single { it.name == "Grizzly Bears" }
            val before = messageSnapshot()

            activateAbility("Reaping Willow") shouldBe true
            passUntil(maxPasses = 10) { messagesSince(before).any { it.hasSelectTargetsReq() } }
            selectTargets(listOf(human.graveyard.iid(bears)))
            passUntil(maxPasses = 10) { game().stack.isEmpty && bears.isInZone(ZoneType.Battlefield) }

            assertSoftly {
                willow.getCounters(CounterEnumType.M1M1) shouldBe 0
                bears.isInZone(ZoneType.Battlefield) shouldBe true
            }
        }
    })
