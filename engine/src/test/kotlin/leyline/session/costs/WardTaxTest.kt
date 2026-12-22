package leyline.session.costs

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import leyline.game.mapping.PromptIds
import leyline.testkit.SessionTest
import leyline.testkit.annotationsOfType
import leyline.tooling.headless.MatchFlowHarness
import wotc.mtgo.gre.external.messaging.Messages.AllowCancel
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage

/**
 * Ward {2} mana tax: Lightning Bolt targets a permanent with ward, Forge's counter trigger carries the tax as
 * an "unless pays" cost, and the targeting player is asked to pay it as a mana payment they may decline.
 *
 * The payer is the controller Forge dispatched `payCostToPreventEffect` on, not the trigger's controller:
 * paying taps the targeting player's Forests on top of Bolt's Mountain; declining taps only the Mountain.
 */
class WardTaxTest :
    SessionTest({
        fun MatchFlowHarness.reachWardTax(): GREToClientMessage {
            castSpellByName("Lightning Bolt").shouldBeTrue()
            holdNextOptionalAction()
            selectTargets(listOf(ai.battlefield.iid("Sovereign Okinec Ahau")))
            passUntil(maxPasses = 10) { hasOptionalPayment() }.shouldBeTrue()
            return allMessages.last { it.hasPayCostsReq() }
        }

        fun MatchFlowHarness.tappedLands() =
            human
                .getZone(ZoneType.Battlefield)
                .cards
                .filter { it.isTapped }
                .map { it.name }

        session(
            "the tax is a payment the targeting player may decline, and paying it lets Bolt resolve",
            puzzleFile = "test-puzzles/ward-tax.pzl",
        ) {
            val request = reachWardTax()

            // protocol: Ward.tax-prompt, PayCostsReq.resolving-optional, PayCostsReq.resolving-no-yes-no
            assertSoftly {
                request.prompt.promptId shouldBe PromptIds.PAY_COSTS
                request.allowCancel shouldBe AllowCancel.Continue
                request.systemSeatIdsList shouldContainExactly listOf(1)
                request.prompt.parametersList
                    .single { it.parameterName == "Cost" }
                    .stringValue shouldBe "o2"
                request.payCostsReq.manaCostList.sumOf { it.count } shouldBe 2
                request.payCostsReq.autoTapActionsReq.autoTapSolutionsCount shouldBeGreaterThan 0
                allMessages.any { it.hasOptionalActionMessage() }.shouldBeFalse()
                tappedLands() shouldContainExactly listOf("Mountain")
            }

            val sovereign = ai.battlefield.iid("Sovereign Okinec Ahau")
            respondToOptionalPayment(pay = true)

            val tapped = tappedLands()
            assertSoftly {
                tapped shouldContain "Mountain"
                tapped.count { it == "Forest" } shouldBe 2
                human.getZone(ZoneType.Graveyard).cards.map { it.name } shouldContain "Lightning Bolt"
                allMessages
                    .annotationsOfType(AnnotationType.DamageDealt_af5a)
                    .any { sovereign in it.affectedIdsList }
                    .shouldBeTrue()
            }
        }

        session(
            "declining the tax counters Bolt with the Forests untapped and asks nothing again",
            puzzleFile = "test-puzzles/ward-tax.pzl",
        ) {
            reachWardTax()
            val beforeDecline = messageSnapshot()

            // The harness declines with a CancelActionReq naming the request's game state and no respId.
            respondToOptionalPayment(pay = false)

            val after = messagesSince(beforeDecline)
            val nextState = after.first { it.hasGameStateMessage() }.gameStateMessage
            // protocol: PayCostsReq.continue-decline, PayCostsReq.continue-decline-final
            assertSoftly {
                after.none { it.hasPayCostsReq() }.shouldBeTrue()
                nextState.annotationsList.any { AnnotationType.ResolutionComplete in it.typeList }.shouldBeTrue()
                ai.battlefield.card("Sovereign Okinec Ahau").damage shouldBe 0
                human.getZone(ZoneType.Graveyard).cards.map { it.name } shouldContain "Lightning Bolt"
                tappedLands() shouldContain "Mountain"
                tappedLands() shouldNotContain "Forest"
            }
        }
    })
