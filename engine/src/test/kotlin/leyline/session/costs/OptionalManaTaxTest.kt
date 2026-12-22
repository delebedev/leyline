package leyline.session.costs

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import leyline.game.mapping.PromptIds
import leyline.testkit.SessionTest
import leyline.tooling.headless.MatchFlowHarness
import wotc.mtgo.gre.external.messaging.Messages.AllowCancel
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.ParameterType

class OptionalManaTaxTest :
    SessionTest({
        fun puzzle(forests: Int = 2): String =
            """
            [metadata]
            Name:Optional draw tax
            Goal:Survive
            Turns:6
            Difficulty:Tutorial
            Description:Choose whether to pay a draw-triggered mana tax.
            [state]
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=${List(forests) { "Forest" }.joinToString(";")}
            humanhand=Grizzly Bears
            humanlibrary=Forest;Forest;Forest;Forest;Forest
            aibattlefield=Smothering Tithe
            ailibrary=Forest;Forest;Forest;Forest;Forest
            """.trimIndent()

        fun MatchFlowHarness.reachTax(): GREToClientMessage {
            holdNextOptionalAction()
            passUntil(maxPasses = 40) { hasOptionalPayment() }.shouldBeTrue()
            return allMessages.last { it.hasPayCostsReq() }
        }

        for (case in listOf(
            TaxCase("decline retains mana and creates a Treasure", false, 2, 1, 0),
            TaxCase("accept pays the opponent tax with the drawing player's mana", true, 2, 0, 2),
            TaxCase("unpayable acceptance cannot suppress the Treasure", true, 1, 1, 0),
        )) {
            session(case.label, puzzle = puzzle(case.forests), fullControl = true) {
                val offer = reachTax()
                val cost = offer.prompt.parametersList.single { it.parameterName == "Cost" }
                // The drawing player pays though the opponent controls the trigger.
                // protocol: PayCostsReq.resolving-optional, PayCostsReq.resolving-no-yes-no
                assertSoftly {
                    offer.prompt.promptId shouldBe PromptIds.PAY_COSTS
                    offer.allowCancel shouldBe AllowCancel.Continue
                    offer.systemSeatIdsList shouldContainExactly listOf(1)
                    offer.payCostsReq.manaCostList
                        .map { it.objectId }
                        .toSet() shouldBe setOf(ai.battlefield.iid("Smothering Tithe"))
                    cost.type shouldBe ParameterType.NonLocalizedString
                    cost.stringValue shouldBe "o2"
                    allMessages.none { it.hasOptionalActionMessage() }.shouldBeTrue()
                    human.getZone(ZoneType.Battlefield).cards.count { it.isTapped } shouldBe 0
                }
                respondToOptionalPayment(pay = case.accept)
                advanceToMain1()
                assertSoftly {
                    human.getZone(ZoneType.Battlefield).cards.count { it.name == "Forest" && it.isTapped } shouldBe case.tapped
                    ai.getZone(ZoneType.Battlefield).cards.count { it.type.hasSubtype("Treasure") } shouldBe case.treasures
                }
                if (!case.accept) {
                    castSpellByName("Grizzly Bears").shouldBeTrue()
                    passUntilResolved()
                    human.battlefield
                        .card("Grizzly Bears")
                        .isCreature
                        .shouldBeTrue()
                }
            }
        }
        session("calculated mana payment retains Forge X evaluation", puzzle = puzzle(), fullControl = true) {
            val tax =
                ai.battlefield
                    .card("Smothering Tithe")
                    .triggers
                    .single()
                    .ensureAbility()
            tax.putParam("UnlessCost", "X")
            tax.setSVar("X", "Number$1")
            // The request asks for X at the value Forge pays it at.
            reachTax()
                .prompt.parametersList
                .single { it.parameterName == "Cost" }
                .stringValue shouldBe "o1"
            respondToOptionalPayment(pay = true)
            advanceToMain1()
            assertSoftly {
                human.getZone(ZoneType.Battlefield).cards.count { it.isTapped } shouldBe 1
                ai.getZone(ZoneType.Battlefield).cards.count { it.type.hasSubtype("Treasure") } shouldBe 0
            }
        }

        session("zero mana payment is asked and accepting it pays nothing", puzzle = puzzle(), fullControl = true) {
            val tax =
                ai.battlefield
                    .card("Smothering Tithe")
                    .triggers
                    .single()
                    .ensureAbility()
            tax.putParam("UnlessCost", "0")
            holdNextOptionalAction()
            passUntil(maxPasses = 40) { allMessages.any { it.hasOptionalActionMessage() } }.shouldBeTrue()
            allMessages.last { it.hasOptionalActionMessage() }.optionalActionMessage.sourceId shouldBe
                ai.battlefield.iid("Smothering Tithe")
            respondToOptionalAction(accept = true)
            advanceToMain1()
            assertSoftly {
                allMessages.count { it.hasOptionalActionMessage() } shouldBe 1
                human.getZone(ZoneType.Battlefield).cards.count { it.isTapped } shouldBe 0
                ai.getZone(ZoneType.Battlefield).cards.count { it.type.hasSubtype("Treasure") } shouldBe 0
            }
        }
    })

private data class TaxCase(
    val label: String,
    val accept: Boolean,
    val forests: Int,
    val treasures: Int,
    val tapped: Int,
)
