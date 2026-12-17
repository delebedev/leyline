package leyline.behavior.cards

import forge.game.card.CounterEnumType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import leyline.tooling.headless.MatchFlowHarness
import wotc.mtgo.gre.external.messaging.Messages.ActionType

/**
 * Nesting Grounds: "{1}, {T}: Move a counter from target permanent you control onto another
 * target permanent. Activate only as a sorcery." Two linked targets, the second chosen by the
 * sub-ability.
 */
class NestingGroundsTest :
    SessionTest({
        fun MatchFlowHarness.moveOffers() =
            run {
                val grounds = human.battlefield.iid("Nesting Grounds")
                allMessages
                    .last { it.hasActionsAvailableReq() }
                    .actionsAvailableReq.actionsList
                    .filter { it.actionType == ActionType.Activate_add3 && it.instanceId == grounds }
            }

        session(
            "the counter-moving ability is offered at sorcery speed and moves a -1/-1 counter",
            fullControl = true,
            puzzle = """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=Nesting Grounds;Swamp;Obelisk Spider|Counters:M1M1=1;Bristlebane Battler|Counters:M1M1=2
            humanlibrary=Swamp;Swamp;Swamp
            aibattlefield=Grizzly Bears
            ailibrary=Forest;Forest;Forest
            """,
        ) {
            moveOffers() shouldHaveSize 1
            val battler = human.battlefield.card("Bristlebane Battler")
            val bears = ai.battlefield.card("Grizzly Bears")
            submitAction(moveOffers().single())
            selectTargets(listOf(human.battlefield.iid("Bristlebane Battler")))
            selectTargets(listOf(ai.battlefield.iid("Grizzly Bears")))
            passUntil(maxPasses = 4) { game().stack.isEmpty } shouldBe true
            assertSoftly {
                battler.getCounters(CounterEnumType.M1M1) shouldBe 1
                bears.getCounters(CounterEnumType.M1M1) shouldBe 1
            }
        }
    })
