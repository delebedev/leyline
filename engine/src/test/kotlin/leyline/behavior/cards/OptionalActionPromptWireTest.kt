package leyline.behavior.cards

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import leyline.game.mapping.PromptIds
import leyline.testkit.SessionTest

/**
 * An optional action with no prompt of its own is sent without one, so the client shows the ability's
 * text; "Pay {X}?" stays on an optional mana payment.
 */
class OptionalActionPromptWireTest :
    SessionTest({
        session(
            "Gix's optional draw, which no prompt states, is sent without a prompt",
            turns = 2,
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                removesummoningsickness=true
                humanbattlefield=Gix, Yawgmoth Praetor;Grizzly Bears
                humanlibrary=Island;Island;Island
                ailibrary=Island;Island;Island
                """.trimIndent(),
        ) {
            passUntil { phase() == "COMBAT_DECLARE_ATTACKERS" }.shouldBeTrue()
            declareAttackers(listOf(human.battlefield.iid("Grizzly Bears")))
            passUntil(maxPasses = 20) { allMessages.any { it.hasOptionalActionMessage() } }.shouldBeTrue()
            // protocol: OptionalActionMessage.no-prompt
            allMessages.first { it.hasOptionalActionMessage() }.hasPrompt() shouldBe false
        }

        session(
            "Tester of the Tangential's optional {X} payment asks Pay {X}?",
            turns = 2,
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                removesummoningsickness=true
                humanbattlefield=Tester of the Tangential|Counters:P1P1=2;Grizzly Bears;Island;Island
                humanlibrary=Island;Island;Island
                ailibrary=Island;Island;Island
                """.trimIndent(),
        ) {
            passUntil(maxPasses = 20) { allMessages.any { it.hasOptionalActionMessage() } }.shouldBeTrue()
            val prompt = allMessages.first { it.hasOptionalActionMessage() }.prompt
            assertSoftly {
                prompt.promptId shouldBe PromptIds.OPTIONAL_PAY_MANA
                // protocol: OptionalActionMessage.source-card
                prompt.parametersList.first { it.parameterName == "CardId" }.numberValue shouldBe
                    human.battlefield.iid("Tester of the Tangential")
            }
        }
    })
