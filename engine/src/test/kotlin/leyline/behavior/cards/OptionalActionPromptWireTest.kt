package leyline.behavior.cards

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.game.mapping.PromptIds
import leyline.game.mapping.ZoneIds
import leyline.testkit.MatchFlowHarness
import leyline.testkit.ScriptedAction
import leyline.testkit.SessionTest
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.Prompt
import wotc.mtgo.gre.external.messaging.Messages.Visibility

/**
 * An optional action sends the prompt that states its own question, naming the card it moves or
 * transforms: exile it, put it into your graveyard, return it to its owner's hand, transform it. The
 * named card is also the request's recipient; a count the prompt names is not. One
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

        fun MatchFlowHarness.firstOptional(): GREToClientMessage {
            passUntil(maxPasses = 20) { allMessages.any { it.hasOptionalActionMessage() } }.shouldBeTrue()
            return allMessages.first { it.hasOptionalActionMessage() }
        }

        fun MatchFlowHarness.firstOptionalPrompt(): Prompt = firstOptional().prompt

        fun MatchFlowHarness.attackWith(name: String): GREToClientMessage {
            passUntil { phase() == "COMBAT_DECLARE_ATTACKERS" }.shouldBeTrue()
            holdNextOptionalAction()
            declareAttackers(listOf(human.battlefield.iid(name)))
            return firstOptional()
        }

        /** The prompt ID, the card or count it names as its second parameter, and the request's recipients. */
        fun GREToClientMessage.named() =
            Triple(prompt.promptId, prompt.parametersList.getOrNull(1)?.numberValue, optionalActionMessage.recipientIdsList)

        // protocol: OptionalActionMessage.recipient
        fun naming(
            promptId: Int,
            card: Int,
        ) = Triple(promptId, card, listOf(card))

        session(
            "Koh's optional exile of a creature that died asks Exile it?, naming that card",
            puzzle = board("Koh, the Face Stealer;Mountain", hand = "Shock", ai = "Grizzly Bears"),
        ) {
            holdNextOptionalAction()
            castSpellByName("Shock").shouldBeTrue()
            selectTargets(listOf(ai.battlefield.iid("Grizzly Bears")))
            firstOptional().named() shouldBe naming(PromptIds.OPTIONAL_EXILE_IT, ai.graveyard.iid("Grizzly Bears"))
        }

        session(
            "Traveling Botanist's optional move of the card it looked at asks Put it into your graveyard?",
            turns = 2,
            puzzle = board("Traveling Botanist", library = "Grizzly Bears;Island;Island"),
        ) {
            val top = human.library.iid("Grizzly Bears")
            attackWith("Traveling Botanist").named() shouldBe naming(PromptIds.OPTIONAL_PUT_IT_INTO_GRAVEYARD, top)
            // The card it names is shown to its owner, still in the library, before the question.
            val looked =
                allMessages
                    .takeWhile { !it.hasOptionalActionMessage() }
                    .filter { it.hasGameStateMessage() }
                    .flatMap { it.gameStateMessage.gameObjectsList }
                    .last { it.instanceId == top }
            assertSoftly {
                looked.visibility shouldBe Visibility.Private
                looked.viewersList shouldBe listOf(1)
                looked.zoneId shouldBe ZoneIds.P1_LIBRARY
                looked.grpId shouldNotBe 0
            }
        }

        session(
            "Dovin's Acuity's optional return of itself asks Return it to its owner's hand?, naming itself",
            puzzle = board("Dovin's Acuity;Mountain", hand = "Shock"),
        ) {
            holdNextOptionalAction()
            castSpellByName("Shock").shouldBeTrue()
            selectTargets(listOf(2))
            firstOptional().named() shouldBe naming(PromptIds.OPTIONAL_RETURN_ITSELF_TO_HAND, human.battlefield.iid("Dovin's Acuity"))
        }

        session(
            "Grazilaxx's optional return of a blocked creature asks Return it to its owner's hand?, naming it",
            turns = 2,
            puzzle = board("Grazilaxx, Illithid Scholar;Centaur Courser", ai = "Grizzly Bears"),
            aiScript = listOf(ScriptedAction.Block(mapOf("Grizzly Bears" to "Centaur Courser")), ScriptedAction.PassPriority),
        ) {
            val courser = human.battlefield.iid("Centaur Courser")
            attackWith("Centaur Courser").named() shouldBe naming(PromptIds.OPTIONAL_RETURN_IT_TO_HAND, courser)
        }

        session(
            "Ad Nauseam's optional repeat asks Repeat this process?",
            puzzleFile = "data/puzzles/optional-repeat-ad-nauseam.pzl",
        ) {
            holdNextOptionalAction()
            castSpellByName("Ad Nauseam").shouldBeTrue()
            firstOptionalPrompt().promptId shouldBe PromptIds.OPTIONAL_REPEAT_PROCESS
        }

        session(
            "Retriever Phoenix's return instead of learning asks its own question",
            puzzleFile = "data/puzzles/learn-replacement-retriever-phoenix.pzl",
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
            attackWith("Vincent Valentine").named() shouldBe naming(PromptIds.OPTIONAL_TRANSFORM_IT, vincent)
        }

        session(
            "Saprazzan Heir's optional draw of three asks Draw 3 cards?, with no recipient",
            turns = 2,
            puzzle = board("Saprazzan Heir", library = "Island;Island;Island;Island;Island", ai = "Grizzly Bears"),
            aiScript = listOf(ScriptedAction.Block(mapOf("Grizzly Bears" to "Saprazzan Heir")), ScriptedAction.PassPriority),
        ) {
            // protocol: OptionalActionMessage.count-no-recipient
            attackWith("Saprazzan Heir").named() shouldBe Triple(PromptIds.OPTIONAL_DRAW_N, 3, emptyList())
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
