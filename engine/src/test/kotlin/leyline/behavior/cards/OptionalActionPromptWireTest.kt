package leyline.behavior.cards

import forge.game.card.CounterEnumType
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.game.mapping.PromptIds
import leyline.game.mapping.ZoneIds
import leyline.testkit.MatchFlowHarness
import leyline.testkit.ScriptedAction
import leyline.testkit.SessionTest
import wotc.mtgo.gre.external.messaging.Messages.CardMechanicType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.OptionalActionMessage
import wotc.mtgo.gre.external.messaging.Messages.ParameterType
import wotc.mtgo.gre.external.messaging.Messages.Prompt
import wotc.mtgo.gre.external.messaging.Messages.PromptParameter
import wotc.mtgo.gre.external.messaging.Messages.Visibility

/**
 * An optional action sends the prompt that states its own question, naming the card it moves or
 * transforms: exile it, put it into your graveyard, return it to its owner's hand, transform it. The
 * named card is also the request's recipient. One with no prompt of its own is sent without one, so
 * the client shows the ability's text; "Pay {X}?" stays on an optional mana payment.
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

        // protocol: OptionalActionMessage.explore-prompt
        session(
            "Two explores ask about each revealed nonland, then Yes bins it and No leaves it on top",
            puzzle = board("Forest;Forest;Forest", hand = "Jadelight Ranger", library = "Fertile Ground;Shock;Island"),
        ) {
            val first = human.library.iid("Fertile Ground")
            val second = human.library.iid("Shock")
            holdNextOptionalAction()
            castSpellByName("Jadelight Ranger").shouldBeTrue()
            val firstRequest = firstOptional()
            val ranger = human.battlefield.card("Jadelight Ranger")
            val parent = human.battlefield.iid("Jadelight Ranger")
            val stackAbility =
                allMessages
                    .flatMap { it.gameStateMessage.gameObjectsList }
                    .last { it.type == GameObjectType.Ability && it.parentId == parent }
            respondToOptionalAction(accept = true, holdNext = true)
            val (firstOffer, secondOffer) =
                allMessages.filter { it.hasOptionalActionMessage() }.also { it.size shouldBe 2 }
            respondToOptionalAction(accept = false)
            val top = human.library.card("Shock")
            assertSoftly {
                firstOffer shouldBe firstRequest
                human.graveyard.card("Fertile Ground").name shouldBe "Fertile Ground"
                human.getTopXCardsFromLibrary(1).single() shouldBe top
                ranger.getCounters(CounterEnumType.P1P1) shouldBe 2
                for ((offer, card) in listOf(firstOffer to first, secondOffer to second)) {
                    // protocol: OptionalActionMessage.ability-source OptionalActionMessage.source-card
                    offer.optionalActionMessage.sourceId shouldBe stackAbility.instanceId
                    offer.prompt.parametersList.map { it.numberValue } shouldBe listOf(parent, card)
                    offer.named() shouldBe naming(PromptIds.OPTIONAL_EXPLORE_GRAVEYARD, card)
                    offer.optionalActionMessage.optionalActionTypesList shouldBe
                        listOf(CardMechanicType.ZoneTransfer_a57f, CardMechanicType.Explore)
                    val preceding = allMessages[allMessages.indexOf(offer) - 1]
                    preceding.hasGameStateMessage() shouldBe true
                    preceding.gameStateId shouldBe offer.gameStateId
                }
            }
        }

        // protocol: OptionalActionMessage.explore-source
        session(
            "Map's Explore names the Map ability and its parent, not the creature that explores",
            puzzle = board("T:c_a_map_sac_explore;Forest;Grizzly Bears", library = "Fertile Ground;Island;Island"),
        ) {
            val map = human.battlefield.iid("Map Token")
            val creature = human.battlefield.iid("Grizzly Bears")
            val top = human.library.iid("Fertile Ground")
            holdNextOptionalAction()
            activateAbility("Map Token").shouldBeTrue()
            selectTargets(listOf(creature))
            val offer = firstOptional()
            val projected =
                allMessages
                    .takeWhile { it != offer }
                    .flatMap { it.gameStateMessage.gameObjectsList }
            val ability = projected.last { it.type == GameObjectType.Ability && it.parentId == map }
            val revealed = projected.last { it.instanceId == top }
            assertSoftly {
                offer.optionalActionMessage.sourceId shouldBe ability.instanceId
                offer.prompt.parametersList.map { it.numberValue } shouldBe listOf(map, top)
                offer.named() shouldBe naming(PromptIds.OPTIONAL_EXPLORE_GRAVEYARD, top)
                revealed.zoneId shouldBe ZoneIds.P1_LIBRARY
                revealed.grpId shouldNotBe 0
            }
        }

        session(
            "A spell that makes another creature explore is itself the prompt source",
            puzzle = board("Forest;Grizzly Bears", hand = "Enter the Unknown", library = "Fertile Ground;Island;Island"),
        ) {
            val top = human.library.iid("Fertile Ground")
            holdNextOptionalAction()
            castSpellByName("Enter the Unknown").shouldBeTrue()
            selectTargets(listOf(human.battlefield.iid("Grizzly Bears")))
            val offer = firstOptional()
            val spell =
                allMessages
                    .flatMap { it.gameStateMessage.gameObjectsList }
                    .last { it.zoneId == ZoneIds.STACK && it.type == GameObjectType.Card }
            assertSoftly {
                offer.optionalActionMessage.sourceId shouldBe spell.instanceId
                offer.prompt.parametersList.map { it.numberValue } shouldBe listOf(spell.instanceId, top)
                offer.named() shouldBe naming(PromptIds.OPTIONAL_EXPLORE_GRAVEYARD, top)
            }
        }

        session(
            "An Explore replacement names its permanent instead of borrowing the stack ability",
            puzzle = board("Forest;Grizzly Bears", hand = "Twists and Turns", library = "Fertile Ground;Island;Island"),
        ) {
            holdNextOptionalAction()
            castSpellByName("Twists and Turns").shouldBeTrue()
            selectTargets(listOf(human.battlefield.iid("Grizzly Bears")))
            passUntil { allMessages.any { it.hasGroupReq() } }.shouldBeTrue()
            respondToScry(emptyList(), allMessages.last { it.hasGroupReq() }.groupReq.instanceIdsList)
            val offer = firstOptional()
            val permanent = human.battlefield.iid("Twists and Turns")
            val top = human.library.iid("Fertile Ground")
            assertSoftly {
                offer.optionalActionMessage.sourceId shouldBe permanent
                offer.prompt.parametersList.map { it.numberValue } shouldBe listOf(permanent, top)
                offer.named() shouldBe naming(PromptIds.OPTIONAL_EXPLORE_GRAVEYARD, top)
            }
        }

        session(
            "Exploring a land puts it in hand without asking or adding a counter",
            puzzle = board("Forest", hand = "Cenote Scout", library = "Island;Forest;Forest"),
        ) {
            holdNextOptionalAction()
            check(castSpellByName("Cenote Scout")) { "Cenote Scout must be cast before it can explore" }
            passUntil { human.getCardsIn(ZoneType.Hand).any { it.name == "Island" } }.shouldBeTrue()
            assertSoftly {
                allMessages.count { it.hasOptionalActionMessage() } shouldBe 0
                human.battlefield.card("Cenote Scout").getCounters(CounterEnumType.P1P1) shouldBe 0
            }
        }

        // protocol: OptionalActionMessage.recipient
        session(
            "Traveling Botanist offers to reveal the land it looked at without replacing the source",
            turns = 2,
            puzzle = board("Traveling Botanist", library = "Island;Forest;Forest"),
        ) {
            val top = human.library.iid("Island")
            val source = human.battlefield.iid("Traveling Botanist")
            val request = attackWith("Traveling Botanist")
            val parameters = request.prompt.parametersList
            parameters.first().numberValue shouldBe source
            request.named() shouldBe naming(3893, top)
        }

        session(
            "Traveling Botanist's optional move of the card it looked at asks Put it into your graveyard?",
            turns = 2,
            puzzle = board("Traveling Botanist", library = "Grizzly Bears;Island;Island"),
        ) {
            val top = human.library.iid("Grizzly Bears")
            val source = human.battlefield.iid("Traveling Botanist")
            val request = attackWith("Traveling Botanist")
            val expected =
                request
                    .toBuilder()
                    .setOptionalActionMessage(OptionalActionMessage.newBuilder().setSourceId(source).addRecipientIds(top))
                    .setPrompt(
                        Prompt
                            .newBuilder()
                            .setPromptId(PromptIds.OPTIONAL_PUT_IT_INTO_GRAVEYARD)
                            .addAllParameters(
                                listOf(source, top).map { id ->
                                    PromptParameter
                                        .newBuilder()
                                        .setParameterName("CardId")
                                        .setType(ParameterType.Number)
                                        .setNumberValue(id)
                                        .build()
                                },
                            ),
                    ).build()
            request.toByteArray().toList() shouldBe expected.toByteArray().toList()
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
            "Cultivator of Blades's optional pump, which no prompt states, is sent without a prompt",
            turns = 2,
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                removesummoningsickness=true
                humanbattlefield=Cultivator of Blades;Grizzly Bears
                humanlibrary=Island;Island;Island
                ailibrary=Island;Island;Island
                """.trimIndent(),
        ) {
            passUntil { phase() == "COMBAT_DECLARE_ATTACKERS" }.shouldBeTrue()
            declareAttackers(listOf(human.battlefield.iid("Cultivator of Blades")))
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
