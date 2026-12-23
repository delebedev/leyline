package leyline.bridge.forge

import forge.game.ability.AbilityKey
import forge.game.card.CounterEnumType
import forge.game.cost.CostRemoveAnyCounter
import forge.game.player.Player
import forge.game.spellability.SpellAbility
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import leyline.bridge.types.SeatId
import leyline.game.state.GameBridge
import leyline.testkit.Board
import leyline.testkit.BoardTest

/** Costs that remove counters from among permanents gather; the rest of the shapes ask nothing. */
class CostDecisionCounterTest :
    BoardTest({
        data class Fixture(
            val board: Board,
            val bridge: GameBridge,
            val player: Player,
            val source: forge.game.card.Card,
            val ability: SpellAbility,
            val decision: CostDecision,
        )

        fun fixture(): Fixture {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Hopeful Initiate", human, ZoneType.Battlefield)
                    addCard("Hopeful Initiate", human, ZoneType.Battlefield)
                }
            val localBridge = board.bridge
            val player = board.human
            val source = player.getCardsIn(ZoneType.Battlefield).first { it.name == "Hopeful Initiate" }
            val ability = source.spellAbilities.first { it.isActivatedAbility() }
            ability.activatingPlayer = player
            return Fixture(
                board,
                localBridge,
                player,
                source,
                ability,
                CostDecision(
                    localBridge.humanController ?: error("No human controller"),
                    player,
                    ability,
                    false,
                    localBridge.promptBridge(SeatId(1)),
                ),
            )
        }

        fun addCounters(fx: Fixture) {
            fx.player
                .getCardsIn(ZoneType.Battlefield)
                .filter { it.name == "Hopeful Initiate" }
                .forEach { card ->
                    card.addCounterInternal(CounterEnumType.P1P1, 1, fx.player, true, null, AbilityKey.newMap())
                }
        }

        test("a counter cost gathers exact first-fit handles across sources") {
            val fx = fixture()
            addCounters(fx)
            val result =
                fx.decision.visit(
                    CostRemoveAnyCounter("2", CounterEnumType.P1P1, "Creature", "creature", false),
                )
            val creatures = fx.player.getCardsIn(ZoneType.Battlefield).filter { it.name == "Hopeful Initiate" }
            assertSoftly {
                result!!.counterTable.get(null, creatures[0], CounterEnumType.P1P1) shouldBe 1
                result.counterTable.get(null, creatures[1], CounterEnumType.P1P1) shouldBe 1
                // The fixture has no payment runtime, so the first fit is a recorded default.
                fx.bridge
                    .promptBridge(SeatId(1))
                    .history
                    .map { it.promptType to it.result } shouldBe listOf("gatherCounters" to listOf(0, 1))
            }
        }

        test("an amount of zero pays nothing without asking") {
            val fx = fixture()
            addCounters(fx)
            val result = fx.decision.visit(CostRemoveAnyCounter("0", CounterEnumType.P1P1, "Creature", "creature", false))
            result!!.counterTable.isEmpty shouldBe true
            fx.bridge
                .promptBridge(SeatId(1))
                .history.size shouldBe 0
        }

        test("a cost on the source itself removes its only kind without asking") {
            val fx = fixture()
            addCounters(fx)
            val result = fx.decision.visit(CostRemoveAnyCounter("1", null, "CARDNAME", null, false))
            result!!.counterTable.get(null, fx.source, CounterEnumType.P1P1) shouldBe 1
            fx.bridge
                .promptBridge(SeatId(1))
                .history.size shouldBe 0
        }
    })
