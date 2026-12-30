package leyline.match

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import leyline.game.mapping.PromptIds
import leyline.testkit.SessionTest
import leyline.testkit.hand
import leyline.tooling.headless.HeadlessResponseMode

class OptionalActionHandlerTest :
    SessionTest({
        // protocol: OptionalActionMessage.count-no-recipient
        session(
            "Suture Priest names one life in the ID alone",
            puzzleFile = "data/puzzles/optional-prompt-catalog.pzl",
            responseMode = HeadlessResponseMode.PolicyVisible,
        ) {
            holdNextOptionalAction()
            castSpellByName("Llanowar Elves").shouldBeTrue()
            passUntil(maxPasses = 8) { allMessages.any { it.hasOptionalActionMessage() } }.shouldBeTrue()
            val request = allMessages.last { it.hasOptionalActionMessage() }
            assertSoftly {
                request.prompt.promptId shouldBe 1056
                request.prompt.parametersCount shouldBe 1
                request.optionalActionMessage.recipientIdsCount shouldBe 0
            }
            respondToOptionalAction(accept = true)
        }

        session(
            "Moonveil Regent asks for the hand before Deathcap Marionette offers to mill two",
            puzzleFile = "data/puzzles/optional-discard-and-mill.pzl",
            responseMode = HeadlessResponseMode.PolicyVisible,
        ) {
            holdNextOptionalAction()
            castSpellByName("Deathcap Marionette").shouldBeTrue()
            passUntil(maxPasses = 8) { allMessages.any { it.hasOptionalActionMessage() } }.shouldBeTrue()
            val discard = allMessages.last { it.hasOptionalActionMessage() }
            discard.prompt.promptId shouldBe 8606
            discard.prompt.parametersCount shouldBe 1
            respondToOptionalAction(accept = true)
            human.getZone(ZoneType.Hand).cards.map { it.name } shouldBe listOf("Island")

            holdNextOptionalAction()
            passUntil(maxPasses = 8) { allMessages.any { it.hasOptionalActionMessage() && it != discard } }.shouldBeTrue()
            val mill = allMessages.last { it.hasOptionalActionMessage() }
            mill.prompt.promptId shouldBe 6030
            mill.prompt.parametersCount shouldBe 1
            respondToOptionalAction(accept = true)
            human.getZone(ZoneType.Graveyard).size() shouldBe 3
        }

        session(
            "accepted optional action publishes a chained search without waiting for action priority",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Formidable Speaker;Forest
                humanbattlefield=Forest;Forest;Forest
                humanlibrary=Grizzly Bears
                ailibrary=Mountain
                """,
            turns = 3,
        ) {
            holdNextOptionalAction()

            castSpellByName("Formidable Speaker") shouldBe true
            passUntil(maxPasses = 4) { allMessages.any { it.hasOptionalActionMessage() } } shouldBe true

            respondToOptionalAction(accept = true)
            allMessages.last().hasSelectNReq() shouldBe true
            respondToSelectN(listOf(human.hand.iid("Forest")))
            human.getZone(ZoneType.Graveyard).cards.map { it.name } shouldContain "Forest"
            val search = allMessages.lastOrNull { it.hasSearchReq() }?.searchReq ?: error("Expected chained SearchReq")

            search.itemsSoughtCount shouldBe 1
            respondToSearch(search.itemsSoughtList)
            human.getZone(ZoneType.Hand).cards.map { it.name } shouldContain "Grizzly Bears"
        }

        session(
            "an optional search trigger asks its own question",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Environmental Scientist
                humanbattlefield=Forest;Forest
                humanlibrary=Forest;Island;Island
                """.trimIndent(),
            responseMode = HeadlessResponseMode.PolicyVisible,
        ) {
            holdNextOptionalAction()

            castSpellByName("Environmental Scientist").shouldBeTrue()
            passUntil(maxPasses = 8) { allMessages.any { it.hasOptionalActionMessage() } }.shouldBeTrue()

            val request = allMessages.last { it.hasOptionalActionMessage() }
            assertSoftly {
                request.prompt.promptId shouldBe PromptIds.OPTIONAL_SEARCH_BASIC_LAND
                request.prompt.parametersList.map { it.parameterName } shouldBe listOf("CardId")
            }
            respondToOptionalAction(accept = false)
        }

        session(
            "an optional trigger with a cost asks its cost, not its effect",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Dreamcatcher
                humanbattlefield=Dreamcatcher;Island
                humanlibrary=Island;Island
                """.trimIndent(),
            responseMode = HeadlessResponseMode.PolicyVisible,
        ) {
            holdNextOptionalAction()

            castSpellByName("Dreamcatcher").shouldBeTrue()
            passUntil(maxPasses = 8) { allMessages.any { it.hasOptionalActionMessage() } }.shouldBeTrue()

            val request = allMessages.last { it.hasOptionalActionMessage() }
            assertSoftly {
                request.prompt.promptId shouldBe 12211
                request.prompt.parametersList.map { it.parameterName } shouldBe listOf("CardId", "CardId")
            }
            respondToOptionalAction(accept = false)
        }

        session(
            "an optional discard of the hand asks to discard the hand",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Balin, Loremaster;Forest;Island
                humanbattlefield=Mountain;Mountain;Mountain;Mountain;Mountain
                humanlibrary=Island;Island;Island
                """.trimIndent(),
            responseMode = HeadlessResponseMode.PolicyVisible,
        ) {
            holdNextOptionalAction()

            castSpellByName("Balin, Loremaster").shouldBeTrue()
            passUntil(maxPasses = 8) { allMessages.any { it.hasOptionalActionMessage() } }.shouldBeTrue()

            val request = allMessages.last { it.hasOptionalActionMessage() }
            request.prompt.promptId shouldBe PromptIds.OPTIONAL_DISCARD_HAND
            respondToOptionalAction(accept = true)
            val discarded = human.getZone(ZoneType.Graveyard).cards.map { it.name }
            discarded.sorted() shouldBe listOf("Forest", "Island")
        }
    })
