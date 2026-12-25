package leyline.copilot

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeIn
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage

/** What the copilot pays with, or declines to pay, live and on a rebuilt board: Forge AI's answer, or a marked default. */
class PaymentConsultTest :
    SessionTest({
        fun board(
            battlefield: String,
            hand: String = "",
            aiBattlefield: String = "",
            phase: String = "Main1",
        ) = """
            [metadata]
            Name:Payment consult
            Goal:Survive
            Turns:6
            Difficulty:Tutorial
            Description:Answer one payment.
            [state]
            ActivePlayer=Human
            ActivePhase=$phase
            HumanLife=20
            AILife=20
            humanhand=$hand
            humanbattlefield=$battlefield
            humanlibrary=Forest;Forest;Forest;Forest;Forest
            aibattlefield=$aiBattlefield
            ailibrary=Forest;Forest;Forest;Forest;Forest
            """.trimIndent()

        fun MatchFlowHarness.lastPayment(): GREToClientMessage = allMessages.last { it.hasPayCostsReq() }

        fun MatchFlowHarness.reachTax(): GREToClientMessage {
            holdNextOptionalAction()
            passUntil(maxPasses = 40) { hasOptionalPayment() }.shouldBeTrue()
            return lastPayment()
        }

        fun MatchFlowHarness.treasures() = ai.getZone(ZoneType.Battlefield).cards.count { it.type.hasSubtype("Treasure") }

        for (source in listOf("live", "snapshot")) {
            for (tax in listOf(
                Tax("pays a tax that costs it no spell", "Forest;Forest;Forest;Forest", "", true),
                Tax("keeps its mana for a spell in hand", "Forest;Forest", "Grizzly Bears", false),
                Tax("declines a tax it cannot pay", "Forest", "", false),
            )) {
                session(
                    "The $source consult ${tax.label}",
                    puzzle = board(tax.battlefield, tax.hand, aiBattlefield = "Smothering Tithe"),
                    fullControl = true,
                ) {
                    val proposal = consult(source, reachTax())
                    assertSoftly(proposal) {
                        (intent != "cancel") shouldBe tax.pays
                        intent shouldBeIn listOf("auto_tap", "pass", "cancel")
                        reason.shouldBeNull()
                    }
                    deliver(proposal)
                    advanceToMain1()
                    treasures() shouldBe if (tax.pays) 0 else 1
                }
            }

            session("The $source consult pays ward for its spell", puzzleFile = "test-puzzles/ward-tax.pzl") {
                castSpellByName("Lightning Bolt").shouldBeTrue()
                holdNextOptionalAction()
                selectTargets(listOf(ai.battlefield.iid("Sovereign Okinec Ahau")))
                passUntil(maxPasses = 10) { hasOptionalPayment() }.shouldBeTrue()
                consult(source, lastPayment()).intent shouldBe "auto_tap"
            }
        }

        session(
            "A rebuilt board that does not know what the payment is for declines it, marked",
            puzzle = board("Forest;Forest;Forest;Forest", aiBattlefield = "Smothering Tithe"),
            fullControl = true,
        ) {
            val prompt = reachTax().toBuilder()
            prompt.payCostsReqBuilder.manaCostBuilderList.forEach { it.objectId = 0 }
            val proposal = consult("snapshot", prompt.build())
            assertSoftly(proposal) {
                intent shouldBe "cancel"
                reason.shouldNotBeNull()
            }
        }
    })

private data class Tax(
    val label: String,
    val battlefield: String,
    val hand: String,
    val pays: Boolean,
)
