package leyline.game.event

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.SeatId

class SimultaneousEventOrderTest :
    FunSpec({
        tags(UnitTag)

        fun attacker(
            source: Int,
            target: Int,
        ) = GameEvent.DamageDealtToCard(ForgeCardId(source), ForgeCardId(target), 1, sourceKind = DamageSourceKind.Combat)

        fun blocker(
            source: Int,
            target: Int,
        ) = GameEvent.DamageDealtToCard(
            ForgeCardId(source),
            ForgeCardId(target),
            1,
            sourceKind = DamageSourceKind.Combat,
            fromBlocker = true,
        )

        fun toPlayer(source: Int) =
            GameEvent.DamageDealtToPlayer(ForgeCardId(source), SeatId(2), 1, DamageSourceKind.Combat, changesLife = true)

        fun counters(type: String) = GameEvent.CountersChanged(ForgeCardId(7), type, 0, 1)

        val lifelink = GameEvent.LifeChanged(SeatId(1), 20, 21)
        val damageStep = GameEvent.PhaseChanged(SeatId(1), 3, 7)

        test("blockers' combat damage comes in blocker order whatever order Forge dealt it in") {
            val attackers = listOf(attacker(9, 30), toPlayer(12), attacker(5, 20))
            val dealt = attackers + listOf(blocker(30, 9), lifelink, blocker(20, 5), blocker(31, 9))
            val reordered = attackers + listOf(blocker(31, 9), lifelink, blocker(30, 9), blocker(20, 5))

            SimultaneousEventOrder.canonical(dealt) shouldBe
                attackers + listOf(blocker(20, 5), lifelink, blocker(30, 9), blocker(31, 9))
            SimultaneousEventOrder.canonical(reordered) shouldBe SimultaneousEventOrder.canonical(dealt)
        }

        test("a step change keeps first-strike damage ahead of regular damage") {
            val events = listOf(blocker(30, 5), damageStep, blocker(29, 9), blocker(20, 5))

            SimultaneousEventOrder.canonical(events) shouldBe listOf(blocker(30, 5), damageStep, blocker(20, 5), blocker(29, 9))
        }

        test("attackers' and noncombat damage keep the order Forge dealt it in") {
            val spell = GameEvent.DamageDealtToCard(ForgeCardId(3), ForgeCardId(30), 2, sourceKind = DamageSourceKind.SpellOrAbility)
            val events = listOf(attacker(9, 20), attacker(5, 30), spell, attacker(2, 30))

            SimultaneousEventOrder.canonical(events) shouldBe events
        }

        test("counters put on one card together come in counter type order") {
            val events = listOf(counters("P1P1"), counters("FLYING"), lifelink, counters("STUN"), counters("LOYALTY"))

            SimultaneousEventOrder.canonical(events) shouldBe
                listOf(counters("FLYING"), counters("P1P1"), lifelink, counters("LOYALTY"), counters("STUN"))
        }
    })
