package leyline.mechanics.convoke

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import leyline.bridge.types.SeatId
import leyline.copilot.CopilotProposalService
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.after
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionType
import wotc.mtgo.gre.external.messaging.Messages.ClientToGREMessage

/** Taking back a convoke, improvise or waterbend payment, and finishing one with mana. */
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

        fun copilotAnswer(harness: MatchFlowHarness): List<ActionType> =
            CopilotProposalService(harness.bridge, SeatId(1))
                .propose(harness.allMessages.last { it.hasPayCostsReq() })
                .responses
                .single()
                .chunked(2)
                .map { it.toInt(16).toByte() }
                .toByteArray()
                .let(ClientToGREMessage::parseFrom)
                .performActionResp.actionsList
                .map { it.actionType }

        fun MatchFlowHarness.tapped(): List<String> =
            human
                .getZone(ZoneType.Battlefield)
                .cards
                .filter { it.isTapped }
                .map { it.name }

        session(
            "The copilot answers Done when only a Treasure can pay a convoke spell",
            puzzle = board("Gather Courage", "Savannah Lions;T:c_a_treasure_sac"),
        ) {
            castSpellByName("Gather Courage").shouldBeTrue()
            selectTargets(listOf(human.battlefield.iid("Savannah Lions")))
            copilotAnswer(this) shouldContainExactly listOf(ActionType.Pass)
            // The request lists nothing to choose, so Cancel is all a client can send.
            cancelAction()
            passUntilResolved(maxPasses = 8)
            assertSoftly {
                human.getZone(ZoneType.Graveyard).cards.map { it.name } shouldContainExactly listOf("Gather Courage")
                human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .map { it.name } shouldContainExactly listOf("Savannah Lions")
            }
        }

        val koi = "Giant Koi;Coral Merfolk"

        session(
            "Cancel takes back a waterbend ability the lands could pay, and the copilot answers Done",
            puzzle = board("Plains", "$koi;Island;Island;Island"),
        ) {
            after { activateAbility("Giant Koi", abilityIndex = 0).shouldBeTrue() }.expectOnePayCostsReq()
            copilotAnswer(this) shouldContainExactly listOf(ActionType.Pass)
            after { respondToMakePayment(human.battlefield.iid("Coral Merfolk")) }.expectOnePayCostsReq()
            cancelAction()
            assertSoftly {
                tapped().shouldBeEmpty()
                game().stack.isEmpty.shouldBeTrue()
            }
        }

        session("Done in a waterbend payment is asked once", puzzle = board("Plains", "$koi;Island;Island;Island")) {
            after { activateAbility("Giant Koi", abilityIndex = 0).shouldBeTrue() }.expectOnePayCostsReq()
            after { respondToMakePayment(human.battlefield.iid("Coral Merfolk")) }.expectOnePayCostsReq()
            val start = messageSnapshot()
            respondToPaymentDone()
            assertSoftly {
                messagesSince(start).none { it.hasPayCostsReq() }.shouldBeTrue()
                tapped() shouldContainExactlyInAnyOrder listOf("Coral Merfolk", "Island", "Island")
            }
        }

        session("Cancel with no waterbend candidate left lets the lands pay the rest", puzzle = board("Plains", "$koi;Island")) {
            after { activateAbility("Giant Koi", abilityIndex = 0).shouldBeTrue() }.expectOnePayCostsReq()
            after { respondToMakePayment(human.battlefield.iid("Coral Merfolk")) }.expectOnePayCostsReq()
            after { respondToMakePayment(human.battlefield.iid("Giant Koi")) }.expectOnePayCostsReq()
            cancelAction()
            tapped() shouldContainExactlyInAnyOrder listOf("Coral Merfolk", "Giant Koi", "Island")
        }

        session(
            "A land pays the rest when a chosen artifact could also make the mana",
            puzzle = board("Plains", "Giant Koi;Darksteel Citadel;Island"),
        ) {
            after { activateAbility("Giant Koi", abilityIndex = 0).shouldBeTrue() }.expectOnePayCostsReq()
            after { respondToMakePayment(human.battlefield.iid("Giant Koi")) }.expectOnePayCostsReq()
            after { respondToMakePayment(human.battlefield.iid("Darksteel Citadel")) }.expectOnePayCostsReq()
            copilotAnswer(this) shouldContainExactly listOf(ActionType.Pass)
            cancelAction()
            tapped() shouldContainExactlyInAnyOrder listOf("Giant Koi", "Darksteel Citadel", "Island")
        }

        session(
            "A chosen Eldrazi Spawn can still be sacrificed for the rest",
            puzzle = board("Plains", "Giant Koi;T:c_0_1_eldrazi_spawn_sac"),
        ) {
            after { activateAbility("Giant Koi", abilityIndex = 0).shouldBeTrue() }.expectOnePayCostsReq()
            after { respondToMakePayment(human.battlefield.iid("Giant Koi")) }.expectOnePayCostsReq()
            after { respondToMakePayment(human.battlefield.iid("Eldrazi Spawn Token")) }.expectOnePayCostsReq()
            copilotAnswer(this) shouldContainExactly listOf(ActionType.Pass)
            cancelAction()
            human.getZone(ZoneType.Battlefield).cards.map { it.name to it.isTapped } shouldContainExactly
                listOf("Giant Koi" to true)
        }

        session(
            "The copilot answers Done when floating mana covers a waterbend cost",
            puzzle = board("Plains", koi, "humanmanapool=U U U"),
        ) {
            after { activateAbility("Giant Koi", abilityIndex = 0).shouldBeTrue() }.expectOnePayCostsReq()
            copilotAnswer(this) shouldContainExactly listOf(ActionType.Pass)
            respondToPaymentDone()
            assertSoftly {
                tapped().shouldBeEmpty()
                human.manaPool.totalMana() shouldBe 0
            }
        }

        val revival = board("Spirit Water Revival", "${List(5) { "Island" }.joinToString(";")};Grizzly Bears")

        listOf<Pair<String, MatchFlowHarness.() -> Unit>>(
            "Done without enough" to { respondToPaymentDone() },
            "Cancel" to { cancelAction() },
        ).forEach { (answer, giveUp) ->
            session("$answer untaps a creature already tapped to waterbend a spell", puzzle = revival) {
                val offer = after { castSpellByName("Spirit Water Revival").shouldBeTrue() }.expectOneCastingTimeOptionsReq()
                val waterbend =
                    offer.castingTimeOptionReqList.single {
                        it.castingTimeOptionType == CastingTimeOptionType.AdditionalCost
                    }
                after { respondToOptionalCost(waterbend.ctoId) }.expectOnePayCostsReq()
                after { respondToMakePayment(human.battlefield.iid("Grizzly Bears")) }.expectOnePayCostsReq()
                giveUp()
                assertSoftly {
                    human.getZone(ZoneType.Hand).cards.map { it.name } shouldContainExactly listOf("Spirit Water Revival")
                    tapped().shouldBeEmpty()
                }
            }

            session(
                "$answer untaps an artifact already tapped to improvise",
                puzzle = board("Kappa Cannoneer", "Ornithopter;Ornithopter;Ornithopter;Island;Island;Island"),
            ) {
                after { castSpellByName("Kappa Cannoneer").shouldBeTrue() }.expectOnePayCostsReq()
                after { respondToMakePayment(human.battlefield.iid("Ornithopter")) }.expectOnePayCostsReq()
                giveUp()
                assertSoftly {
                    human.getZone(ZoneType.Hand).cards.map { it.name } shouldContainExactly listOf("Kappa Cannoneer")
                    tapped().shouldBeEmpty()
                }
            }
        }
    })
