package leyline.mechanics.convoke

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import leyline.bridge.types.SeatId
import leyline.copilot.CopilotProposalService
import leyline.game.bundle.InvariantCheck
import leyline.game.bundle.InvariantSelection
import leyline.testkit.SessionTest
import leyline.testkit.after
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.ClientToGREMessage

/** How the copilot answers a convoke payment request that carries no auto-pay plan. */
class ConvokeCopilotPaymentTest :
    SessionTest({
        session(
            "A plan on a source the payment does not offer is dropped, and the copilot pays with Done",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Venerated Loxodon
                humanbattlefield=Plains;Plains;Plains;Plains;T:c_a_treasure_sac;Savannah Lions
                humanlibrary=Plains;Plains;Plains
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
            validation =
                InvariantSelection.protocolFactsExcept(
                    "#1323: a Treasure payment frame's ordering rules form a cycle",
                    InvariantCheck.AnnotationOrdering,
                ),
        ) {
            val treasure = bridge.instanceId(game().getCardsIn(ZoneType.Battlefield).single { it.name == "Treasure Token" })
            val payCosts = after { castSpellByName("Venerated Loxodon").shouldBeTrue() }.expectOnePayCostsReq()
            assertSoftly {
                // Forge plans {4}{W} with the four Plains and the Treasure, whose sacrifice the payment cannot ask about.
                payCosts.paymentActions.actionsList.none { it.instanceId == treasure } shouldBe true
                payCosts.autoTapActionsReq.autoTapSolutionsList.shouldBeEmpty()
            }

            val proposal = CopilotProposalService(bridge, SeatId(1)).propose(allMessages.last { it.hasPayCostsReq() })
            val response =
                ClientToGREMessage.parseFrom(
                    proposal.responses
                        .single()
                        .chunked(2)
                        .map { it.toInt(16).toByte() }
                        .toByteArray(),
                )
            response.performActionResp.actionsList
                .single()
                .actionType shouldBe ActionType.Pass

            respondToPaymentDone()
            passUntilResolved(maxPasses = 8)
            human.battlefield.iid("Venerated Loxodon") shouldBeGreaterThan 0
        }

        session(
            "The copilot does not answer Done when Forge's mana cannot pay the rest",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Venerated Loxodon
                humanbattlefield=Forest;Forest;Emmara, Soul of the Accord;Llanowar Elves;Savannah Lions
                humanlibrary=Plains;Plains;Plains
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val payCosts = after { castSpellByName("Venerated Loxodon").shouldBeTrue() }.expectOnePayCostsReq()
            // Three mana cannot pay {4}{W}: Forge's mana plan, which never convokes, has no answer.
            payCosts.autoTapActionsReq.autoTapSolutionsList.shouldBeEmpty()

            val proposal = CopilotProposalService(bridge, SeatId(1)).propose(allMessages.last { it.hasPayCostsReq() })
            proposal.responses
                .map { hex ->
                    ClientToGREMessage.parseFrom(hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray())
                }.none { response -> response.performActionResp.actionsList.any { it.actionType == ActionType.Pass } } shouldBe true
        }

        session(
            "The copilot does not answer Done when Forge's plan for the rest taps a convoked creature",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Venerated Loxodon
                humanbattlefield=Forest;Emmara, Soul of the Accord;Llanowar Elves;Savannah Lions;Savannah Lions
                humanlibrary=Plains;Plains;Plains
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val creatures = listOf("Llanowar Elves", "Savannah Lions", "Emmara, Soul of the Accord").map { human.battlefield.iid(it) }
            after { castSpellByName("Venerated Loxodon").shouldBeTrue() }.expectOnePayCostsReq()
            creatures.dropLast(1).forEach { respondToMakePayment(it) }
            // {2} is left; Forge plans it with the Forest and the convoked Elves, which Done taps for convoke.
            val rest = after { respondToMakePayment(creatures.last()) }.expectOnePayCostsReq()
            rest.autoTapActionsReq.autoTapSolutionsList.shouldBeEmpty()

            val proposal = CopilotProposalService(bridge, SeatId(1)).propose(allMessages.last { it.hasPayCostsReq() })
            proposal.responses
                .map { hex ->
                    ClientToGREMessage.parseFrom(hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray())
                }.none { response -> response.performActionResp.actionsList.any { it.actionType == ActionType.Pass } } shouldBe true
        }
    })
