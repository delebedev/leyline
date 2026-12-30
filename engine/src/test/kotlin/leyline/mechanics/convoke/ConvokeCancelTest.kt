package leyline.mechanics.convoke

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.after
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionType
import wotc.mtgo.gre.external.messaging.Messages.PayCostsReq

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

        fun MatchFlowHarness.tapped(): List<String> =
            human
                .getZone(ZoneType.Battlefield)
                .cards
                .filter { it.isTapped }
                .map { it.name }

        /** Choose [helpers] one by one, cancel before the last, then pay with all of them. */
        fun MatchFlowHarness.takeBackThenPay(
            helpers: List<Int>,
            cast: MatchFlowHarness.() -> Unit,
            takenBack: MatchFlowHarness.() -> Unit,
        ) {
            after { cast() }.expectOnePayCostsReq()
            helpers.dropLast(1).forEach { after { respondToMakePayment(it) }.expectOnePayCostsReq() }
            cancelAction()
            assertSoftly {
                tapped().shouldBeEmpty()
                game().stack.isEmpty.shouldBeTrue()
                takenBack()
            }

            after { cast() }.expectOnePayCostsReq()
            helpers.dropLast(1).forEach { after { respondToMakePayment(it) }.expectOnePayCostsReq() }
            // The last helper pays the rest, so nothing is asked again.
            after { respondToMakePayment(helpers.last()) }.messages.none { it.hasPayCostsReq() }.shouldBeTrue()
        }

        fun MatchFlowHarness.iidsOf(name: String): List<Int> =
            human
                .getZone(ZoneType.Battlefield)
                .cards
                .filter { it.name == name }
                .map { bridge.instanceId(it) }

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

        session("Cancel untaps a land tapped during the payment", puzzle = siegeWurm) {
            val payment = after { castSpellByName("Siege Wurm").shouldBeTrue() }.expectOnePayCostsReq()
            val tap = payment.paymentActions.actionsList.first { it.actionType == ActionType.ActivateMana }
            after { respondToActivateMana(tap) }.expectOnePayCostsReq()
            after { respondToMakePayment(human.battlefield.iid("Grizzly Bears")) }.expectOnePayCostsReq()
            cancelAction()
            assertSoftly {
                human.getZone(ZoneType.Hand).cards.map { it.name } shouldContainExactly listOf("Siege Wurm")
                human.manaPool.totalMana() shouldBe 0
                tapped().shouldBeEmpty()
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

        val bears = List(7) { "Grizzly Bears" }.joinToString(";")
        val pod =
            """
            [metadata]
            Name:Pod payment
            Players:4
            Goal:Win
            Turns:3
            HideGoal:true

            [state]
            p2life=20
            p3life=20
            p2library=Mountain;Mountain;Mountain
            p3library=Mountain;Mountain;Mountain
            """.trimIndent()

        listOf(
            "a duel" to board("Siege Wurm", "$forests;$bears"),
            "a four-player game" to "$pod\n${board("Siege Wurm", "$forests;$bears")}",
        ).forEach { (table, puzzle) ->
            session(
                "Seven convoked creatures cast Siege Wurm in $table, and Cancel before the last takes it back",
                puzzle = puzzle,
                // Otherwise the whole table passes, and the creatures untap in the next turn.
                fullControl = true,
            ) {
                takeBackThenPay(
                    iidsOf("Grizzly Bears"),
                    cast = { castSpellByName("Siege Wurm").shouldBeTrue() },
                    takenBack = {
                        human.getZone(ZoneType.Hand).cards.map { it.name } shouldContainExactly listOf("Siege Wurm")
                    },
                )
                tapped() shouldContainExactly List(7) { "Grizzly Bears" }
                passUntilResolved(maxPasses = 8)
                human.battlefield.card("Siege Wurm").name shouldBe "Siege Wurm"
            }
        }

        session(
            "Artifacts cast Kappa Cannoneer with improvise, and Cancel before the last takes it back",
            puzzle = board("Kappa Cannoneer", "${List(5) { "Ornithopter" }.joinToString(";")};Island", "humanmanapool=U"),
        ) {
            takeBackThenPay(
                iidsOf("Ornithopter"),
                cast = { castSpellByName("Kappa Cannoneer").shouldBeTrue() },
                takenBack = {
                    human.getZone(ZoneType.Hand).cards.map { it.name } shouldContainExactly listOf("Kappa Cannoneer")
                },
            )
            passUntilResolved(maxPasses = 8)
            human.battlefield.card("Kappa Cannoneer").name shouldBe "Kappa Cannoneer"
        }

        session(
            "Convoke pays a commander with its tax, and Cancel before the last creature leaves it in the command zone",
            puzzle =
                board(
                    "Plains",
                    List(6) { "Savannah Lions" }.joinToString(";"),
                    "humancommand=Bennie Bracks, Zoologist|IsCommander|CommanderCast:1",
                ),
        ) {
            val commander = human.commanders.single()
            takeBackThenPay(
                iidsOf("Savannah Lions"),
                cast = { castSpellByName("Bennie Bracks, Zoologist", ZoneType.Command).shouldBeTrue() },
                takenBack = {
                    human
                        .getZone(ZoneType.Command)
                        .cards
                        .toList() shouldContain commander
                    human.getCommanderCast(commander) shouldBe 1
                },
            )
            passUntilResolved(maxPasses = 8)
            human.battlefield.card("Bennie Bracks, Zoologist").name shouldBe "Bennie Bracks, Zoologist"
        }

        session(
            "A Treasure can pay the rest of a convoke spell, and Cancel keeps it",
            puzzle = board("Siege Wurm", "${List(6) { "Forest" }.joinToString(";")};T:c_a_treasure_sac;Savannah Lions"),
        ) {
            val treasure = iidsOf("Treasure Token").single()
            val wurm = after { castSpellByName("Siege Wurm").shouldBeTrue() }.expectOnePayCostsReq()
            assertSoftly {
                wurm.paymentActions.actionsList
                    .single { it.instanceId == treasure }
                    .actionType shouldBe ActionType.ActivateMana
                wurm.autoTapActionsReq.autoTapSolutionsList
                    .single()
                    .autoTapActionsList
                    .map { it.instanceId } shouldContain treasure
            }
            cancelAction()
            assertSoftly {
                tapped().shouldBeEmpty()
                iidsOf("Treasure Token") shouldContainExactly listOf(treasure)
            }
            after { castSpellByName("Siege Wurm").shouldBeTrue() }.expectOnePayCostsReq()
            respondToAutoTap()
            passUntilResolved(maxPasses = 8)
            assertSoftly {
                human.battlefield.card("Siege Wurm").name shouldBe "Siege Wurm"
                iidsOf("Treasure Token").shouldBeEmpty()
            }
        }

        session(
            "A Treasure used by hand pays its share of a convoke spell",
            puzzle = board("Siege Wurm", "${List(5) { "Forest" }.joinToString(";")};T:c_a_treasure_sac;Savannah Lions"),
        ) {
            after { castSpellByName("Siege Wurm").shouldBeTrue() }.expectOnePayCostsReq()
            val rest = after { respondToMakePayment(human.battlefield.iid("Savannah Lions")) }.expectOnePayCostsReq()
            val treasure = iidsOf("Treasure Token").single()
            val lands = after { respondToActivateMana(rest.paymentActions.actionsList.first { it.instanceId == treasure }) }
            val payment = lands.expectOnePayCostsReq()
            assertSoftly {
                iidsOf("Treasure Token").shouldBeEmpty()
                payment.manaCostList.sumOf { it.count } shouldBe 5
            }
            respondToAutoTap()
            passUntilResolved(maxPasses = 8)
            human.battlefield.card("Siege Wurm").name shouldBe "Siege Wurm"
        }

        for (firstTap in listOf("Plains", null)) {
            session(
                "Cancel untaps Boros Signet and its land, ${if (firstTap == null) "tapped by the game" else "tapped first"}",
                puzzle = board("Venerated Loxodon", "Plains;Plains;Plains;Boros Signet;Savannah Lions"),
            ) {
                fun PayCostsReq.tap(name: String) =
                    after {
                        respondToActivateMana(paymentActions.actionsList.first { it.instanceId in iidsOf(name) })
                    }.expectOnePayCostsReq()
                val cast = after { castSpellByName("Venerated Loxodon").shouldBeTrue() }.expectOnePayCostsReq()
                (firstTap?.let(cast::tap) ?: cast).tap("Boros Signet")
                tapped() shouldContainExactlyInAnyOrder listOf("Plains", "Boros Signet")
                cancelAction()
                assertSoftly {
                    tapped().shouldBeEmpty()
                    human.manaPool.totalMana() shouldBe 0
                    human.getZone(ZoneType.Hand).cards.map { it.name } shouldContainExactly listOf("Venerated Loxodon")
                }
            }
        }

        for ((spell, cast) in listOf<Pair<String, MatchFlowHarness.() -> Unit>>(
            "Siege Wurm" to { castSpellByName("Siege Wurm").shouldBeTrue() },
            "Giant Koi" to { activateAbility("Giant Koi", abilityIndex = 0).shouldBeTrue() },
        )) {
            val field = "Llanowar Elves;Skycloud Expanse"
            val puzzle = if (spell == "Giant Koi") board("Plains", "Giant Koi;$field") else board(spell, "$field;$bears")

            session("$spell: a helper already chosen does not also pay for Skycloud Expanse", puzzle = puzzle) {
                val expanse = human.battlefield.iid("Skycloud Expanse")
                val first = after { cast() }.expectOnePayCostsReq()
                first.paymentActions.actionsList.map { it.instanceId } shouldContain expanse
                val rest = after { respondToMakePayment(human.battlefield.iid("Llanowar Elves")) }.expectOnePayCostsReq()
                rest.paymentActions.actionsList.count { it.instanceId == expanse } shouldBe 0
            }

            session("$spell: a helper tapped for Skycloud Expanse is no longer offered", puzzle = puzzle) {
                val first = after { cast() }.expectOnePayCostsReq()
                val expanse = first.paymentActions.actionsList.first { it.instanceId == human.battlefield.iid("Skycloud Expanse") }
                val rest = after { respondToActivateMana(expanse) }.expectOnePayCostsReq()
                assertSoftly {
                    tapped() shouldContainExactlyInAnyOrder listOf("Llanowar Elves", "Skycloud Expanse")
                    rest.paymentActions.actionsList.map { it.instanceId } shouldNotContain human.battlefield.iid("Llanowar Elves")
                }
            }
        }

        session(
            "A creature already chosen is not tapped by Springleaf Drum for Skycloud Expanse",
            puzzle = board("Plains", "Giant Koi;Grizzly Bears;Springleaf Drum;Skycloud Expanse"),
        ) {
            val expanse = human.battlefield.iid("Skycloud Expanse")
            val first = after { activateAbility("Giant Koi", abilityIndex = 0).shouldBeTrue() }.expectOnePayCostsReq()
            first.paymentActions.actionsList.count { it.instanceId == expanse } shouldBe 1
            val rest = after { respondToMakePayment(human.battlefield.iid("Grizzly Bears")) }.expectOnePayCostsReq()
            rest.paymentActions.actionsList.count { it.instanceId == expanse } shouldBe 0
        }

        session(
            "A land that costs a counter does not hide Boros Signet after a helper is chosen",
            puzzle = board("Venerated Loxodon", "Plains;Boros Signet;Vivid Meadow|Counters:CHARGE=2;Savannah Lions;Savannah Lions"),
        ) {
            after { castSpellByName("Venerated Loxodon").shouldBeTrue() }.expectOnePayCostsReq()
            val (first, second) = iidsOf("Savannah Lions")
            after { respondToMakePayment(first) }.expectOnePayCostsReq()
            val rest = after { respondToMakePayment(second) }.expectOnePayCostsReq()
            val signet = rest.paymentActions.actionsList.first { it.instanceId == human.battlefield.iid("Boros Signet") }
            val last = after { respondToActivateMana(signet) }.expectOnePayCostsReq()
            after { respondToActivateMana(last.paymentActions.actionsList.first()) }.messages.none { it.hasPayCostsReq() }.shouldBeTrue()
            tapped() shouldContainExactlyInAnyOrder
                listOf("Plains", "Boros Signet", "Vivid Meadow", "Savannah Lions", "Savannah Lions")
        }

        val spawnBoard = board("Plains", "Giant Koi;T:c_0_1_eldrazi_spawn_sac;Skycloud Expanse")

        session("An Eldrazi Spawn already chosen does not also pay for Skycloud Expanse", puzzle = spawnBoard) {
            val expanse = human.battlefield.iid("Skycloud Expanse")
            val first = after { activateAbility("Giant Koi", abilityIndex = 0).shouldBeTrue() }.expectOnePayCostsReq()
            first.paymentActions.actionsList.count { it.instanceId == expanse } shouldBe 1
            val rest = after { respondToMakePayment(iidsOf("Eldrazi Spawn Token").single()) }.expectOnePayCostsReq()
            rest.paymentActions.actionsList.count { it.instanceId == expanse } shouldBe 0
        }

        session("An Eldrazi Spawn sacrificed for Skycloud Expanse is no longer offered", puzzle = spawnBoard) {
            val first = after { activateAbility("Giant Koi", abilityIndex = 0).shouldBeTrue() }.expectOnePayCostsReq()
            val expanse = first.paymentActions.actionsList.first { it.instanceId == human.battlefield.iid("Skycloud Expanse") }
            val rest = after { respondToActivateMana(expanse) }.expectOnePayCostsReq()
            assertSoftly {
                iidsOf("Eldrazi Spawn Token").shouldBeEmpty()
                rest.paymentActions.actionsList.map { it.instanceId } shouldContainExactly listOf(human.battlefield.iid("Giant Koi"))
            }
        }

        session(
            "Skycloud Expanse is paid with a land, not with a helper already chosen",
            puzzle = board("Siege Wurm", "Llanowar Elves;Skycloud Expanse;Mana Confluence;$bears"),
        ) {
            after { castSpellByName("Siege Wurm").shouldBeTrue() }.expectOnePayCostsReq()
            val rest = after { respondToMakePayment(human.battlefield.iid("Llanowar Elves")) }.expectOnePayCostsReq()
            val expanse = rest.paymentActions.actionsList.first { it.instanceId == human.battlefield.iid("Skycloud Expanse") }
            after { respondToActivateMana(expanse) }.expectOnePayCostsReq()
            tapped() shouldContainExactlyInAnyOrder listOf("Mana Confluence", "Skycloud Expanse")
        }

        val koi = "Giant Koi;Coral Merfolk"

        session(
            "Cancel takes back a waterbend ability the lands could pay",
            puzzle = board("Plains", "$koi;Island;Island;Island"),
        ) {
            after { activateAbility("Giant Koi", abilityIndex = 0).shouldBeTrue() }.expectOnePayCostsReq()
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

        session(
            "With every waterbend helper chosen, Cancel takes the ability back and auto-pay taps a land",
            puzzle = board("Plains", "$koi;Island;Island;Island"),
        ) {
            fun chooseEveryHelper(): PayCostsReq {
                after { activateAbility("Giant Koi", abilityIndex = 0).shouldBeTrue() }.expectOnePayCostsReq()
                after { respondToMakePayment(human.battlefield.iid("Coral Merfolk")) }.expectOnePayCostsReq()
                return after { respondToMakePayment(human.battlefield.iid("Giant Koi")) }.expectOnePayCostsReq()
            }
            val rest = chooseEveryHelper()
            assertSoftly {
                rest.paymentActions.actionsList.map { it.actionType } shouldContainExactly List(3) { ActionType.ActivateMana }
                rest.autoTapActionsReq.autoTapSolutionsList
                    .single()
                    .autoTapActionsCount shouldBe 1
            }
            cancelAction()
            assertSoftly {
                tapped().shouldBeEmpty()
                game().stack.isEmpty.shouldBeTrue()
            }

            chooseEveryHelper()
            respondToAutoTap()
            tapped() shouldContainExactlyInAnyOrder listOf("Coral Merfolk", "Giant Koi", "Island")
        }

        session(
            "A land pays the rest when a chosen artifact could also make the mana",
            puzzle = board("Plains", "Giant Koi;Darksteel Citadel;Island"),
        ) {
            after { activateAbility("Giant Koi", abilityIndex = 0).shouldBeTrue() }.expectOnePayCostsReq()
            after { respondToMakePayment(human.battlefield.iid("Giant Koi")) }.expectOnePayCostsReq()
            val rest = after { respondToMakePayment(human.battlefield.iid("Darksteel Citadel")) }.expectOnePayCostsReq()
            val land = rest.paymentActions.actionsList.single()
            assertSoftly {
                rest.autoTapActionsReq.autoTapSolutionsList
                    .single()
                    .autoTapActionsList
                    .map { it.instanceId } shouldContainExactly listOf(human.battlefield.iid("Island"))
                land.instanceId shouldBe human.battlefield.iid("Island")
            }
            val paid = after { respondToActivateMana(land) }
            assertSoftly {
                paid.messages.none { it.hasPayCostsReq() }.shouldBeTrue()
                tapped() shouldContainExactlyInAnyOrder listOf("Giant Koi", "Darksteel Citadel", "Island")
            }
        }

        session(
            "A chosen Eldrazi Spawn is sacrificed for the rest without asking when nothing else is offered",
            puzzle = board("Plains", "Giant Koi;T:c_0_1_eldrazi_spawn_sac"),
        ) {
            after { activateAbility("Giant Koi", abilityIndex = 0).shouldBeTrue() }.expectOnePayCostsReq()
            after { respondToMakePayment(human.battlefield.iid("Giant Koi")) }.expectOnePayCostsReq()
            after { respondToMakePayment(human.battlefield.iid("Eldrazi Spawn Token")) }
                .messages
                .none { it.hasPayCostsReq() }
                .shouldBeTrue()
            human.getZone(ZoneType.Battlefield).cards.map { it.name to it.isTapped } shouldContainExactly
                listOf("Giant Koi" to true)
        }

        session("Floating mana that covers a waterbend cost pays it without asking", puzzle = board("Plains", koi, "humanmanapool=U U U")) {
            after { activateAbility("Giant Koi", abilityIndex = 0).shouldBeTrue() }
                .messages
                .none { it.hasPayCostsReq() }
                .shouldBeTrue()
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
