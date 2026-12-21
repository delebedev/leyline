package leyline.behavior.cards

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import leyline.game.mapping.PromptIds
import leyline.testkit.MatchFlowHarness
import leyline.testkit.ScriptedAction
import leyline.testkit.SessionTest
import wotc.mtgo.gre.external.messaging.Messages.Prompt

/**
 * An optional action sends the prompt that states its own question, naming the card it moves or
 * transforms: exile it, put it into your graveyard, return it to its owner's hand, transform it. One
 * with no prompt of its own is sent without one, so the client shows the ability's text; "Pay {X}?"
 * stays on an optional mana payment.
 */
class OptionalActionPromptWireTest :
    SessionTest({
        fun board(
            battlefield: String,
            hand: String = "",
            library: String = "Island;Island;Island",
            ai: String = "",
        ) = """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            removesummoningsickness=true
            humanhand=$hand
            humanbattlefield=$battlefield
            humanlibrary=$library
            aibattlefield=$ai
            ailibrary=Island;Island;Island
            """.trimIndent()

        fun MatchFlowHarness.firstOptionalPrompt(): Prompt {
            passUntil(maxPasses = 20) { allMessages.any { it.hasOptionalActionMessage() } }.shouldBeTrue()
            return allMessages.first { it.hasOptionalActionMessage() }.prompt
        }

        fun MatchFlowHarness.attackWith(name: String): Prompt {
            passUntil { phase() == "COMBAT_DECLARE_ATTACKERS" }.shouldBeTrue()
            holdNextOptionalAction()
            declareAttackers(listOf(human.battlefield.iid(name)))
            return firstOptionalPrompt()
        }

        /** The prompt ID and the card it names, its second parameter. */
        fun Prompt.idAndCard() = promptId to parametersList.getOrNull(1)?.numberValue

        session(
            "Koh's optional exile of a creature that died asks Exile it?, naming that card",
            puzzle = board("Koh, the Face Stealer;Mountain", hand = "Shock", ai = "Grizzly Bears"),
        ) {
            holdNextOptionalAction()
            castSpellByName("Shock").shouldBeTrue()
            selectTargets(listOf(ai.battlefield.iid("Grizzly Bears")))
            firstOptionalPrompt().idAndCard() shouldBe (PromptIds.OPTIONAL_EXILE_IT to ai.graveyard.iid("Grizzly Bears"))
        }

        session(
            "Traveling Botanist's optional move of the card it looked at asks Put it into your graveyard?",
            turns = 2,
            puzzle = board("Traveling Botanist", library = "Grizzly Bears;Island;Island"),
        ) {
            val top = human.library.iid("Grizzly Bears")
            attackWith("Traveling Botanist").idAndCard() shouldBe (PromptIds.OPTIONAL_PUT_IT_INTO_GRAVEYARD to top)
        }

        session(
            "Dovin's Acuity's optional return of itself asks Return it to its owner's hand?, naming itself",
            puzzle = board("Dovin's Acuity;Mountain", hand = "Shock"),
        ) {
            holdNextOptionalAction()
            castSpellByName("Shock").shouldBeTrue()
            selectTargets(listOf(2))
            firstOptionalPrompt().idAndCard() shouldBe
                (PromptIds.OPTIONAL_RETURN_ITSELF_TO_HAND to human.battlefield.iid("Dovin's Acuity"))
        }

        session(
            "Grazilaxx's optional return of a blocked creature asks Return it to its owner's hand?, naming it",
            turns = 2,
            puzzle = board("Grazilaxx, Illithid Scholar;Centaur Courser", ai = "Grizzly Bears"),
            aiScript = listOf(ScriptedAction.Block(mapOf("Grizzly Bears" to "Centaur Courser")), ScriptedAction.PassPriority),
        ) {
            val courser = human.battlefield.iid("Centaur Courser")
            attackWith("Centaur Courser").idAndCard() shouldBe (PromptIds.OPTIONAL_RETURN_IT_TO_HAND to courser)
        }

        session(
            "Ad Nauseam's optional repeat asks Repeat this process?",
            puzzle = board("Swamp;Swamp;Swamp;Swamp;Swamp", hand = "Ad Nauseam", library = "Swamp;Grizzly Bears;Island;Island;Island"),
        ) {
            holdNextOptionalAction()
            castSpellByName("Ad Nauseam").shouldBeTrue()
            firstOptionalPrompt().promptId shouldBe PromptIds.OPTIONAL_REPEAT_PROCESS
        }

        session(
            "Retriever Phoenix's return instead of learning asks its own question",
            puzzle =
                board("Mountain;Mountain;Mountain", hand = "Igneous Inspiration")
                    .replace("humanhand=", "humangraveyard=Retriever Phoenix\nhumanhand="),
        ) {
            holdNextOptionalAction()
            castSpellByName("Igneous Inspiration").shouldBeTrue()
            selectTargets(listOf(2))
            firstOptionalPrompt().promptId shouldBe PromptIds.OPTIONAL_RETURN_INSTEAD_OF_LEARNING
        }

        session(
            "Vincent Valentine's optional transform asks Transform it?, naming itself",
            turns = 2,
            puzzle = board("Vincent Valentine"),
        ) {
            val vincent = human.battlefield.iid("Vincent Valentine")
            attackWith("Vincent Valentine").idAndCard() shouldBe (PromptIds.OPTIONAL_TRANSFORM_IT to vincent)
        }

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
