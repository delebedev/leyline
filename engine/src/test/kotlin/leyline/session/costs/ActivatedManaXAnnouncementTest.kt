package leyline.session.costs

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.NumericInputType

private const val OVERLORD = "Necron Overlord"

class ActivatedManaXAnnouncementTest :
    SessionTest({
        session(
            "Overlord pays one with a Swamp and two other artifacts",
            puzzle = board("$OVERLORD;Swamp;Ornithopter;Darksteel Relic"),
        ) {
            val x = activateForX(OVERLORD)
            assertSoftly {
                x.numericInputReq.numericInputType shouldBe NumericInputType.ChooseX_ad80
                x.numericInputReq.minValue shouldBe 0
                x.numericInputReq.maxValue shouldBe 1
            }
            respondToNumericInput(1)
            selectTargets(listOf(2))
            val cost =
                allMessages
                    .last { it.hasSelectTargetsReq() }
                    .selectTargetsReq.targetsList
                    .single()
            assertSoftly {
                cost.minTargets shouldBe 1
                cost.maxTargets shouldBe 1
                cost.targetsList.map { it.targetInstanceId }.toSet() shouldBe
                    setOf(human.battlefield.iid("Ornithopter"), human.battlefield.iid("Darksteel Relic"))
            }
            selectTargets(listOf(human.battlefield.iid("Ornithopter")))
            passUntilResolved()
            assertSoftly {
                ai.life shouldBe 19
                human.battlefield.card(OVERLORD).isTapped shouldBe true
                human.battlefield.card("Ornithopter").isTapped shouldBe true
                human.battlefield.card("Darksteel Relic").isTapped shouldBe false
                human.battlefield.card("Swamp").isTapped shouldBe true
            }
        }

        session(
            "Vault of Whispers cannot provide mana and a tap for Overlord",
            puzzle = board("$OVERLORD;Swamp;Vault of Whispers;Darksteel Relic"),
        ) {
            activateForX(OVERLORD).numericInputReq.maxValue shouldBe 1
        }

        session(
            "the zero-only Overlord activation requires an explicit zero",
            puzzle = board("$OVERLORD;Vault of Whispers"),
        ) {
            activateForX(OVERLORD).numericInputReq.maxValue shouldBe 0
            human.battlefield.card(OVERLORD).isTapped shouldBe false
            respondToNumericInput(0)
            selectTargets(listOf(2))
            passUntilResolved()
            assertSoftly {
                human.battlefield.card(OVERLORD).isTapped shouldBe true
                human.battlefield.card("Vault of Whispers").isTapped shouldBe false
                ai.life shouldBe 20
            }
        }

        for ((source, board, max) in listOf(
            Triple("Chamber Sentry", "Chamber Sentry|Counters:P1P1=2;Swamp", 1),
            Triple("Mishra's Helix", "Mishra's Helix;Swamp", 1),
            Triple("Snake Basket", "Snake Basket;Swamp;Swamp", 2),
            Triple("Treasure Vault", "Treasure Vault;Swamp;Swamp;Swamp", 1),
            Triple("Fiend Artisan", "Fiend Artisan;Forest;Swamp;Grizzly Bears", 1),
            Triple("Merchant's Dockhand", "Merchant's Dockhand;Island;Swamp;Swamp;Swamp;Ornithopter;Darksteel Relic", 2),
            Triple("Ugin, the Spirit Dragon", "Ugin, the Spirit Dragon|Counters:LOYALTY=4;Swamp", 4),
            Triple(OVERLORD, "$OVERLORD;Training Grounds;Swamp;Ornithopter;Ornithopter;Darksteel Relic;Darksteel Relic", 3),
        )) {
            session("$source announces at most $max", puzzle = board(board) + "\naibattlefield=Island;Plains") {
                activateForX(source, if (source == "Ugin, the Spirit Dragon") 1 else 0).numericInputReq.maxValue shouldBe max
            }
        }

        session(
            "restricted mana leaves the previous Overlord range open",
            puzzle = board("$OVERLORD;Swamp;T:c_a_powerstone;Ornithopter;Darksteel Relic"),
        ) {
            activateForX(OVERLORD).numericInputReq.maxValue shouldBe 3
            respondToNumericInput(2)
            selectTargets(listOf(2))
            val cost =
                allMessages
                    .last { it.hasPayCostsReq() }
                    .payCostsReq.effectCostReq.costSelection
            cost.minSel shouldBe 2
            respondToEffectCost(listOf(human.battlefield.iid("Ornithopter"), human.battlefield.iid("Darksteel Relic")))
            passUntilResolved()
            ai.life shouldBe 18
        }
    })

private fun MatchFlowHarness.activateForX(
    card: String,
    abilityIndex: Int = 0,
): GREToClientMessage {
    holdNextNumericInput()
    activateAbility(card, abilityIndex) shouldBe true
    return allMessages.last { it.hasNumericInputReq() }
}

private fun board(battlefield: String) =
    """
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20
    humanbattlefield=$battlefield
    humanlibrary=Forest;Forest;Forest
    ailibrary=Island;Island;Island
    """.trimIndent()
