package leyline.session.costs

import forge.card.MagicColor
import forge.card.mana.ManaAtom
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.game.mapping.PromptIds
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import wotc.mtgo.gre.external.messaging.Messages.AllowCancel
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

/** "You may pay {N}. If you do, …" with the mana as the trigger's own cost is one payment the player may decline. */
class OptionalTriggerPaymentTest :
    SessionTest({
        fun board(
            battlefield: String,
            hand: String,
            graveyard: String = "",
        ) = """
            [metadata]
            Name:Optional trigger payment
            Goal:Survive
            Turns:5
            [state]
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            removesummoningsickness=true
            humanhand=$hand
            humanbattlefield=$battlefield
            humangraveyard=$graveyard
            humanlibrary=Island;Island;Island
            ailibrary=Island;Island;Island
            """.trimIndent()

        fun MatchFlowHarness.payments() = allMessages.filter { it.hasPayCostsReq() }

        fun MatchFlowHarness.reachPayment(): GREToClientMessage {
            passUntil(maxPasses = 10) { hasOptionalPayment() }.shouldBeTrue()
            return payments().last()
        }

        fun MatchFlowHarness.castForPayment(spell: String): GREToClientMessage {
            holdNextOptionalAction()
            castSpellByName(spell).shouldBeTrue()
            return reachPayment()
        }

        fun MatchFlowHarness.noYesNo() = allMessages.none { it.hasOptionalActionMessage() }.shouldBeTrue()

        fun MatchFlowHarness.tapped() =
            human
                .getZone(ZoneType.Battlefield)
                .cards
                .filter { it.isTapped }
                .map { it.name }

        fun MatchFlowHarness.abilityOf(instanceId: Int) =
            allMessages
                .filter { it.hasGameStateMessage() }
                .flatMap { it.gameStateMessage.gameObjectsList }
                .last { it.instanceId == instanceId }

        val extort = board("Syndic of Tithes;Mountain;Plains;Swamp", "Raging Goblin")

        session(
            "an optional payment floating mana covers does not offer to sacrifice a Treasure",
            puzzle = board("Syndic of Tithes;Mountain;T:c_a_treasure_sac", "Memnite") + "\nhumanmanapool=W W",
        ) {
            val offer = castForPayment("Memnite")
            val treasure = human.battlefield.iid("Treasure Token")
            assertSoftly {
                offer.payCostsReq.manaCostList.shouldBeEmpty()
                offer.payCostsReq.paymentActions.actionsList
                    .none { it.instanceId == treasure }
                    .shouldBeTrue()
            }
        }

        session("extort is paid with the land the player chooses", puzzle = extort) {
            val offer = castForPayment("Raging Goblin")
            // protocol: PayCostsReq.resolving-optional, PayCostsReq.resolving-no-yes-no
            assertSoftly {
                offer.prompt.promptId shouldBe PromptIds.PAY_COSTS
                offer.prompt.parametersList
                    .single { it.parameterName == "Cost" }
                    .stringValue shouldBe "o(W/B)"
                offer.allowCancel shouldBe AllowCancel.Continue
                val cost = offer.payCostsReq.manaCostList.single()
                cost.colorList shouldContainExactlyInAnyOrder listOf(ManaColor.White_afc9, ManaColor.Black_afc9)
                cost.count shouldBe 1
                val payingFor = abilityOf(cost.objectId)
                payingFor.type shouldBe GameObjectType.Ability
                payingFor.parentId shouldBe human.battlefield.iid("Syndic of Tithes")
                noYesNo()
            }
            val swamp = human.battlefield.iid("Swamp")
            respondToActivateMana(
                offer.payCostsReq.paymentActions.actionsList
                    .single { it.instanceId == swamp },
            )
            passUntilResolved()
            assertSoftly {
                tapped() shouldContainExactlyInAnyOrder listOf("Mountain", "Swamp")
                ai.life shouldBe 19
                human.life shouldBe 21
                payments().size shouldBe 1
                noYesNo()
            }
        }

        session(
            "only mana that can pay is offered",
            puzzle = board("Syndic of Tithes;Mountain;Swamp;Island;Cavern of Souls", "Raging Goblin"),
        ) {
            castForPayment("Raging Goblin")
                .payCostsReq.paymentActions.actionsList
                .map { it.instanceId } shouldBe listOf(human.battlefield.iid("Swamp"))
        }

        // Flooded Grove makes colorless, so Forge asks the Druid's mana type through its color-or-colorless question.
        // Unfixed, the question waits out the harness bridge deadline; in a live game nothing ends that wait.
        for (type in listOf(ManaColor.Blue_afc9, ManaColor.Colorless_afc9)) {
            session(
                "a payment tap of Incubation Druid makes the chosen $type without asking again",
                puzzle = board("Mentor of the Meek;Incubation Druid|Counters:P1P1=3;Flooded Grove", "Memnite"),
            ) {
                val druid = human.battlefield.iid("Incubation Druid")
                val offer =
                    castForPayment("Memnite")
                        .payCostsReq.paymentActions.actionsList
                        .single { it.instanceId == druid }
                respondToActivateMana(offer, selectedColor = type)
                passUntilResolved()
                val made = if (type == ManaColor.Blue_afc9) MagicColor.BLUE else ManaAtom.COLORLESS.toByte()
                assertSoftly {
                    tapped() shouldContainExactly listOf("Incubation Druid")
                    // Three made, one spent on Mentor of the Meek.
                    human.manaPool.getAmountOfColor(made) shouldBe 2
                    human.manaPool.totalMana() shouldBe 2
                    allMessages.none { it.hasSelectNReq() }.shouldBeTrue()
                }
            }
        }

        session(
            "a mana ability that cannot pay is not offered beside one of the same land that can",
            puzzle = board("Mentor of the Meek;Cavern of Souls", "Memnite"),
        ) {
            val offered = castForPayment("Memnite").payCostsReq.paymentActions.actionsList
            offered.map { it.instanceId } shouldBe listOf(human.battlefield.iid("Cavern of Souls"))
            respondToActivateMana(offered.single())
            passUntilResolved()
            payments().size shouldBe 1
            tapped() shouldContainExactly listOf("Cavern of Souls")
        }

        for (land in listOf("Island", "Forest")) {
            session(
                "extort is paid with $land mana spent as though it were any color",
                puzzle = board("Syndic of Tithes;Chromatic Orrery|Tapped;Island;Forest", "Memnite"),
            ) {
                val offered = castForPayment("Memnite").payCostsReq.paymentActions.actionsList
                offered.map { it.instanceId } shouldContainExactlyInAnyOrder
                    listOf(human.battlefield.iid("Island"), human.battlefield.iid("Forest"))
                respondToActivateMana(offered.single { it.instanceId == human.battlefield.iid(land) })
                passUntilResolved()
                assertSoftly {
                    tapped() shouldContainExactlyInAnyOrder listOf("Chromatic Orrery", land)
                    ai.life shouldBe 19
                    payments().size shouldBe 1
                }
            }
        }

        session("extort is declined with nothing paid and nothing asked again", puzzle = extort) {
            castForPayment("Raging Goblin")
            respondToOptionalPayment(pay = false)
            passUntilResolved()
            // protocol: PayCostsReq.continue-decline, PayCostsReq.continue-decline-final
            assertSoftly {
                tapped() shouldContainExactly listOf("Mountain")
                ai.life shouldBe 20
                human.life shouldBe 20
                payments().size shouldBe 1
                allMessages.none { it.type == GREMessageType.IllegalRequest }.shouldBeTrue()
                human.battlefield
                    .card("Raging Goblin")
                    .isCreature
                    .shouldBeTrue()
            }
        }

        session(
            "extort nobody can pay is asked, and paying it does nothing",
            puzzle = board("Syndic of Tithes;Mountain", "Raging Goblin"),
        ) {
            val offer = castForPayment("Raging Goblin")
            offer.payCostsReq.paymentActions.actionsList
                .shouldBeEmpty()
            respondToOptionalPayment(pay = true)
            passUntilResolved()
            assertSoftly {
                ai.life shouldBe 20
                payments().size shouldBe 1
                human.battlefield
                    .card("Raging Goblin")
                    .isCreature
                    .shouldBeTrue()
            }
        }

        session(
            "each extort trigger asks for its own payment",
            puzzle = board("Syndic of Tithes;Syndic of Tithes;Mountain;Plains;T:c_a_treasure_sac", "Raging Goblin"),
        ) {
            val first = castForPayment("Raging Goblin")
            respondToOptionalPayment(pay = false)
            holdNextOptionalAction()
            val second = reachPayment()
            respondToOptionalPayment(pay = true)
            passUntilResolved()

            fun GREToClientMessage.payingFor() =
                payCostsReq.manaCostList
                    .single()
                    .objectId
            assertSoftly {
                payments().size shouldBe 2
                second.payingFor() shouldNotBe first.payingFor()
                ai.life shouldBe 19
                human.life shouldBe 21
                noYesNo()
            }
        }

        for (pay in listOf(true, false)) {
            session(
                "Mentor of the Meek's {1} is ${if (pay) "paid with a mana creature and draws" else "declined and draws nothing"}",
                puzzle = board("Mentor of the Meek;Llanowar Elves;Mountain", "Raging Goblin"),
            ) {
                val offer = castForPayment("Raging Goblin")
                offer.prompt.parametersList
                    .single { it.parameterName == "Cost" }
                    .stringValue shouldBe "o1"
                respondToOptionalPayment(pay)
                passUntilResolved()
                assertSoftly {
                    tapped() shouldContainExactlyInAnyOrder listOfNotNull("Mountain", "Llanowar Elves".takeIf { pay })
                    human.getZone(ZoneType.Hand).size() shouldBe if (pay) 1 else 0
                    payments().size shouldBe 1
                    noYesNo()
                }
            }
        }

        session(
            "the triggering creature can make the mana for its own payment",
            puzzle = board("Syndic of Tithes;Cryptolith Rite;Mountain", "Raging Goblin"),
        ) {
            val offer = castForPayment("Raging Goblin")
            val syndic = human.battlefield.iid("Syndic of Tithes")
            respondToActivateMana(
                offer.payCostsReq.paymentActions.actionsList
                    .single { it.instanceId == syndic },
                ManaColor.White_afc9,
            )
            passUntilResolved()
            assertSoftly {
                tapped() shouldContainExactlyInAnyOrder listOf("Mountain", "Syndic of Tithes")
                ai.life shouldBe 19
                human.life shouldBe 21
            }
        }

        session(
            "an {X} the card computes is asked by the payment alone",
            puzzle = board("Mountain;Mountain;Mountain", "", graveyard = "Tomakul Phoenix"),
            fullControl = true,
        ) {
            holdNextOptionalAction()
            val offer = reachPayment()
            offer.prompt.parametersList
                .single { it.parameterName == "Cost" }
                .stringValue shouldBe "o2oR"
            respondToOptionalPayment(pay = true)
            passUntil(maxPasses = 5) { game().stack.isEmpty }.shouldBeTrue()
            assertSoftly {
                tapped().size shouldBe 3
                human.battlefield
                    .card("Tomakul Phoenix")
                    .isCreature
                    .shouldBeTrue()
                payments().size shouldBe 1
                noYesNo()
            }
        }

        session(
            "mana with a sacrifice is asked as a yes or no",
            puzzle = board("Dreamshaper Shaman;Mountain;Mountain;Mountain;Grizzly Bears", ""),
            fullControl = true,
        ) {
            holdNextOptionalAction()
            passUntil(maxPasses = 20) { allMessages.any { it.hasOptionalActionMessage() } }.shouldBeTrue()
            hasOptionalPayment() shouldBe false
            respondToOptionalAction(accept = false)
            assertSoftly {
                payments().shouldBeEmpty()
                tapped().shouldBeEmpty()
                human.battlefield
                    .card("Grizzly Bears")
                    .isCreature
                    .shouldBeTrue()
            }
        }

        session(
            "an agreed {X} is asked as a payment once X is chosen",
            puzzle = board("Tester of the Tangential|Counters:P1P1=2;Grizzly Bears;Island;Island", ""),
            fullControl = true,
        ) {
            nextNumericInput(1)
            passUntil(maxPasses = 10) { allMessages.any { it.hasOptionalActionMessage() } }.shouldBeTrue()
            respondToOptionalAction(accept = true)
            assertSoftly {
                allMessages.count { it.hasOptionalActionMessage() } shouldBe 1
                payments()
                    .single()
                    .prompt.parametersList
                    .single { it.parameterName == "Cost" }
                    .stringValue shouldBe "o1"
            }
        }
    })
