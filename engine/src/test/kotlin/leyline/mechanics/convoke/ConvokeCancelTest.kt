package leyline.mechanics.convoke

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import leyline.bridge.types.SeatId
import leyline.copilot.CopilotProposalService
import leyline.testkit.SessionTest
import leyline.testkit.after
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.ClientToGREMessage

/** Cancel in a convoke, improvise or waterbend payment that mana could finish. */
class ConvokeCancelTest :
    SessionTest({
        fun board(
            hand: String,
            field: String,
            extra: String = "",
        ) = """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20

            humanhand=$hand
            humanbattlefield=$field
            humanlibrary=Plains;Plains;Plains
            ailibrary=Mountain;Mountain;Mountain
            $extra
            """.trimIndent()

        val forests = List(7) { "Forest" }.joinToString(";")
        val siegeWurm = board("Siege Wurm", "$forests;Grizzly Bears")

        session("Cancel takes back a convoke spell the untapped lands could pay", puzzle = siegeWurm) {
            after { castSpellByName("Siege Wurm").shouldBeTrue() }.expectOnePayCostsReq()
            cancelAction()
            assertSoftly {
                human.getZone(ZoneType.Hand).cards.map { it.name } shouldContainExactly listOf("Siege Wurm")
                human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .filter { it.isTapped }
                    .shouldBeEmpty()
            }
        }

        session("Cancel untaps a creature already chosen to convoke", puzzle = siegeWurm) {
            after { castSpellByName("Siege Wurm").shouldBeTrue() }.expectOnePayCostsReq()
            after { respondToMakePayment(human.battlefield.iid("Grizzly Bears")) }.expectOnePayCostsReq()
            cancelAction()
            assertSoftly {
                human.getZone(ZoneType.Hand).cards.map { it.name } shouldContainExactly listOf("Siege Wurm")
                human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .filter { it.isTapped }
                    .shouldBeEmpty()
            }
            // The spell can be cast again, and Done still pays with mana.
            after { castSpellByName("Siege Wurm").shouldBeTrue() }.expectOnePayCostsReq()
            respondToPaymentDone()
            passUntilResolved(maxPasses = 8)
            human.battlefield.card("Siege Wurm").name shouldBe "Siege Wurm"
        }

        session("Cancel keeps mana made during the payment floating", puzzle = siegeWurm) {
            val payment = after { castSpellByName("Siege Wurm").shouldBeTrue() }.expectOnePayCostsReq()
            val tap = payment.paymentActions.actionsList.first { it.actionType == ActionType.ActivateMana }
            after { respondToActivateMana(tap) }.expectOnePayCostsReq()
            cancelAction()
            assertSoftly {
                human.getZone(ZoneType.Hand).cards.map { it.name } shouldContainExactly listOf("Siege Wurm")
                human.manaPool.totalMana() shouldBe 1
                human.getZone(ZoneType.Battlefield).cards.count { it.isTapped } shouldBe 1
            }
        }

        session(
            "Cancel takes back an improvise spell the untapped lands could pay",
            puzzle = board("Kappa Cannoneer", "Ornithopter;" + List(6) { "Island" }.joinToString(";")),
        ) {
            after { castSpellByName("Kappa Cannoneer").shouldBeTrue() }.expectOnePayCostsReq()
            cancelAction()
            assertSoftly {
                human.getZone(ZoneType.Hand).cards.map { it.name } shouldContainExactly listOf("Kappa Cannoneer")
                human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .filter { it.isTapped }
                    .shouldBeEmpty()
            }
        }

        session(
            "Floating mana that covers a convoke spell pays it without asking",
            puzzle = board("Siege Wurm", "Grizzly Bears", "humanmanapool=G G G G G G G"),
        ) {
            val start = messageSnapshot()
            castSpellByName("Siege Wurm").shouldBeTrue()
            passUntilResolved(maxPasses = 8)
            assertSoftly {
                messagesSince(start).none { it.hasPayCostsReq() }.shouldBeTrue()
                human.battlefield.card("Siege Wurm").name shouldBe "Siege Wurm"
                human.battlefield.card("Grizzly Bears").isTapped shouldBe false
            }
        }

        session(
            "Cancel takes back a waterbend ability the lands could pay, and the copilot answers Done",
            puzzle = board("Plains", "Giant Koi;Coral Merfolk;Island;Island;Island"),
        ) {
            after { activateAbility("Giant Koi", abilityIndex = 0).shouldBeTrue() }.expectOnePayCostsReq()
            val proposal = CopilotProposalService(bridge, SeatId(1)).propose(allMessages.last { it.hasPayCostsReq() })
            val answer =
                proposal.responses
                    .single()
                    .chunked(2)
                    .map { it.toInt(16).toByte() }
                    .toByteArray()
                    .let(ClientToGREMessage::parseFrom)
            answer.performActionResp.actionsList.map { it.actionType } shouldContainExactly listOf(ActionType.Pass)

            cancelAction()
            assertSoftly {
                human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .filter { it.isTapped }
                    .shouldBeEmpty()
                game().stack.isEmpty.shouldBeTrue()
            }
        }
    })
