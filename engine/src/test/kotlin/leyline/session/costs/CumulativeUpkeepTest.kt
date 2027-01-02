package leyline.session.costs

import forge.game.card.CounterEnumType
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import leyline.game.mapping.PromptIds
import leyline.testkit.SessionTest
import wotc.mtgo.gre.external.messaging.Messages.AllowCancel

class CumulativeUpkeepTest :
    SessionTest({
        fun puzzle(islands: Int = 3): String =
            """
            [metadata]
            Name:Cumulative Upkeep
            Goal:Survive
            Turns:6
            Difficulty:Tutorial
            Description:Choose whether to pay Mystic Remora's cumulative upkeep.

            [state]
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=Mystic Remora${";Island".repeat(islands)}
            humanhand=Mountain
            humanlibrary=Plains;Plains;Plains;Plains
            ailibrary=Plains;Plains;Plains;Plains
            """.trimIndent()

        // The upkeep cost is asked as a payment the player may decline, with no yes-or-no question first.
        fun leyline.tooling.headless.MatchFlowHarness.reachUpkeepPayment(cost: String? = null) {
            val priorPrompts = allMessages.count { it.hasPayCostsReq() }
            holdNextOptionalAction()
            passUntil(maxPasses = 40) {
                hasOptionalPayment() && allMessages.count { it.hasPayCostsReq() } > priorPrompts
            }.shouldBeTrue()
            val request = allMessages.last { it.hasPayCostsReq() }
            assertSoftly {
                request.prompt.promptId shouldBe PromptIds.PAY_COSTS
                request.allowCancel shouldBe AllowCancel.Continue
                request.systemSeatIdsList shouldContainExactly listOf(1)
                if (cost != null) {
                    request.prompt.parametersList
                        .single { it.parameterName == "Cost" }
                        .stringValue shouldBe cost
                }
                allMessages.none { it.hasOptionalActionMessage() }.shouldBeTrue()
            }
        }

        session("decline sacrifices Mystic Remora without spending mana", puzzle = puzzle()) {
            reachUpkeepPayment()
            respondToOptionalPayment(pay = false)

            val battlefield = human.getZone(ZoneType.Battlefield).cards
            val graveyard = human.getZone(ZoneType.Graveyard).cards.map { it.name }
            assertSoftly {
                battlefield.map { it.name } shouldNotContain "Mystic Remora"
                battlefield.filter { it.name == "Island" }.none { it.isTapped }.shouldBeTrue()
                battlefield.count { it.name == "Island" } shouldBe 3
                graveyard shouldContain "Mystic Remora"
            }
        }

        for (accept in listOf(false, true)) {
            session(
                "Wall of Shards offers its life payment with one opponent (accept=$accept)",
                puzzle = puzzle().replace("Mystic Remora", "Wall of Shards"),
            ) {
                val wall = human.battlefield.card("Wall of Shards")
                val prior = allMessages.size
                holdNextOptionalAction()
                passUntil(maxPasses = 40) { ai.life != 20 || allMessages.drop(prior).any { it.hasSelectNReq() } }
                val questions = allMessages.drop(prior).filter { it.hasSelectNReq() }
                questions.size shouldBe 1
                val request = questions.single().selectNReq
                val option = request.idsList.single()
                assertSoftly {
                    request.minSel shouldBe 0
                    request.maxSel shouldBe 1
                    request.prompt.parametersList
                        .single()
                        .stringValue shouldContain "Choose an opponent to gain 1 life"
                    wall.getCounters(CounterEnumType.AGE) shouldBe 1
                    ai.life shouldBe 20
                }

                respondToSelectN(if (accept) listOf(option) else emptyList())
                passUntilResolved()
                assertSoftly {
                    wall.zone.zoneType shouldBe if (accept) ZoneType.Battlefield else ZoneType.Graveyard
                    ai.life shouldBe if (accept) 21 else 20
                }
            }
        }

        session("accept pays each increasing upkeep cost once", puzzle = puzzle()) {
            reachUpkeepPayment(cost = "o1")
            respondToOptionalPayment(pay = true)

            val remora = human.getZone(ZoneType.Battlefield).cards.single { it.name == "Mystic Remora" }
            assertSoftly {
                remora.getCounters(CounterEnumType.AGE) shouldBe 1
                human.getZone(ZoneType.Battlefield).cards.count { it.name == "Island" && it.isTapped } shouldBe 1
            }

            reachUpkeepPayment(cost = "o2")
            respondToOptionalPayment(pay = true)
            passUntil(maxPasses = 4) {
                remora.getCounters(CounterEnumType.AGE) == 2
            }.shouldBeTrue()

            assertSoftly {
                remora.getCounters(CounterEnumType.AGE) shouldBe 2
                human.getZone(ZoneType.Battlefield).cards.count { it.name == "Island" && it.isTapped } shouldBe 2
            }
        }

        session(
            "accept pays a coloured upkeep with off-colour mana under a static conversion",
            puzzle =
                puzzle(islands = 0)
                    .replace("humanbattlefield=Mystic Remora", "humanbattlefield=Breath of Dreams;Chromatic Orrery;Mountain"),
        ) {
            reachUpkeepPayment()
            respondToOptionalPayment(pay = true)

            val breath = human.getZone(ZoneType.Battlefield).cards.single { it.name == "Breath of Dreams" }
            breath.getCounters(CounterEnumType.AGE) shouldBe 1
        }

        session("accept cannot preserve Mystic Remora when the cost is unpayable", puzzle = puzzle(islands = 0)) {
            reachUpkeepPayment()
            respondToOptionalPayment(pay = true)

            val battlefield = human.getZone(ZoneType.Battlefield).cards.map { it.name }
            val graveyard = human.getZone(ZoneType.Graveyard).cards.map { it.name }
            assertSoftly {
                battlefield shouldNotContain "Mystic Remora"
                graveyard shouldContain "Mystic Remora"
                graveyard.count { it == "Mystic Remora" } shouldBe 1
            }
        }
    })
