package leyline.session.costs

import forge.game.card.CounterEnumType
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import leyline.testkit.after
import leyline.testkit.beInHandOf
import leyline.testkit.beMissingFrom
import leyline.testkit.beOnBattlefieldOf

/** Activated abilities whose cost removes counters from the source itself. */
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
                "Island" should beInHandOf(human)
            }
        }

        session("Loch Mare removes one counter and draws", puzzle = board) {
            val mare = human.battlefield.card("Loch Mare")

            activateAbility("Loch Mare", 0) shouldBe true
            passUntil(maxPasses = 10) { game().stack.isEmpty && human.getZone(ZoneType.Hand).size() == 1 }

            assertSoftly {
                mare.getCounters(CounterEnumType.M1M1) shouldBe 2
                "Island" should beInHandOf(human)
            }
        }

        session("Loch Mare removes two counters to tap and stun its target", puzzle = board) {
            val mare = human.battlefield.card("Loch Mare")
            val bears = ai.battlefield.card("Grizzly Bears")

            after { activateAbility("Loch Mare", 1) shouldBe true }.expectOneSelectTargetsReq()
            selectTargets(listOf(ai.battlefield.iid(bears)))
            passUntil(maxPasses = 10) { game().stack.isEmpty && bears.isTapped }

            assertSoftly {
                mare.getCounters(CounterEnumType.M1M1) shouldBe 1
                bears.isTapped shouldBe true
                bears.getCounters(CounterEnumType.STUN) shouldBe 1
            }
        }

        session(
            "Moonlit Lamenter holding two counter kinds asks which kind to remove",
            puzzle = board.replace("Moonlit Lamenter|Counters:M1M1=1", "Moonlit Lamenter|Counters:M1M1=1,STUN=1"),
        ) {
            val lamenter = human.battlefield.card("Moonlit Lamenter")

            val choice = after { activateAbility("Moonlit Lamenter") shouldBe true }.expectOneSelectNReq()
            val kinds = choice.prompt.parametersList.map { it.stringValue }
            kinds.toSet() shouldBe setOf("STUN", "M1M1")
            respondToSelectN(listOf(choice.idsList[kinds.indexOf("STUN")]))
            passUntil(maxPasses = 10) { game().stack.isEmpty && human.getZone(ZoneType.Hand).size() == 1 }

            assertSoftly {
                lamenter.getCounters(CounterEnumType.STUN) shouldBe 0
                lamenter.getCounters(CounterEnumType.M1M1) shouldBe 1
                "Island" should beInHandOf(human)
            }
        }

        session("Reaping Willow removes two counters and returns its target", puzzle = board) {
            val willow = human.battlefield.card("Reaping Willow")
            val bears = human.graveyard.card("Grizzly Bears")

            after { activateAbility("Reaping Willow") shouldBe true }.expectOneSelectTargetsReq()
            selectTargets(listOf(human.graveyard.iid(bears)))
            passUntil(maxPasses = 10) { game().stack.isEmpty && bears.isInZone(ZoneType.Battlefield) }

            assertSoftly {
                willow.getCounters(CounterEnumType.M1M1) shouldBe 0
                "Grizzly Bears" should beOnBattlefieldOf(human)
                "Grizzly Bears" should beMissingFrom(ZoneType.Graveyard, human)
            }
        }

        val removeAllBoard =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=Relic Amulet|Counters:CHARGE=2;Island;Island
            humanlibrary=Island;Island
            ailibrary=Forest;Forest
            aibattlefield=Grizzly Bears
            """.trimIndent()

        session("Relic Amulet removes all its charge counters and deals that much damage", puzzle = removeAllBoard) {
            val amulet = human.battlefield.card("Relic Amulet")
            val bears = ai.battlefield.card("Grizzly Bears")

            after { activateAbility("Relic Amulet") shouldBe true }.expectOneSelectTargetsReq()
            selectTargets(listOf(ai.battlefield.iid(bears)))
            passUntil(maxPasses = 10) { game().stack.isEmpty && bears.isInZone(ZoneType.Graveyard) }

            assertSoftly {
                amulet.getCounters(CounterEnumType.CHARGE) shouldBe 0
                bears.isInZone(ZoneType.Graveyard) shouldBe true
            }
        }

        session(
            "Relic Amulet without charge counters still activates and deals no damage",
            puzzle = removeAllBoard.replace("Relic Amulet|Counters:CHARGE=2", "Relic Amulet"),
        ) {
            val amulet = human.battlefield.card("Relic Amulet")
            val bears = ai.battlefield.card("Grizzly Bears")

            after { activateAbility("Relic Amulet") shouldBe true }.expectOneSelectTargetsReq()
            selectTargets(listOf(ai.battlefield.iid(bears)))
            passUntil(maxPasses = 10) { game().stack.isEmpty && amulet.isTapped }

            assertSoftly {
                amulet.isTapped shouldBe true
                bears.damage shouldBe 0
                "Grizzly Bears" should beOnBattlefieldOf(ai)
            }
        }
    })
