package leyline.bridge.coord

import forge.game.GameActionUtil
import forge.game.zone.ZoneType
import io.kotest.matchers.shouldBe
import leyline.bridge.handoff.PromptSideEffect
import leyline.bridge.types.SeatId
import leyline.testkit.BoardTest
import leyline.testkit.hand

class CostPaymentCoordinatorStashTest :
    BoardTest({
        test("optional costs require a recorded choice and consume it once") {
            val board = startWithBoard { _, human, _ -> addCard("Into the Roil", human, ZoneType.Hand) }
            val ability =
                board.human.hand
                    .card("Into the Roil")
                    .getSpells()
                    .first()
            val costs = GameActionUtil.getOptionalCostValues(ability).toMutableList()
            costs.size shouldBe 1
            val journal = board.bridge.promptBridge(SeatId(1)).journal

            board.human.controller.chooseOptionalCosts(ability, costs) shouldBe emptyList()
            journal.record(PromptSideEffect.OptionalCostStash(listOf(0)))
            board.human.controller.chooseOptionalCosts(ability, costs) shouldBe costs
            board.human.controller.chooseOptionalCosts(ability, costs) shouldBe emptyList()
            journal.record(PromptSideEffect.OptionalCostStash(emptyList()))
            board.human.controller.chooseOptionalCosts(ability, costs) shouldBe emptyList()
        }
    })
