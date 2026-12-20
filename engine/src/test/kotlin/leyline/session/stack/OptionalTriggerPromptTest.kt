package leyline.session.stack

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import leyline.tooling.headless.HeadlessResponseMode

class OptionalTriggerPromptTest :
    SessionTest({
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
                // "Search your library for a basic land card?"
                request.prompt.promptId shouldBe 1250
                request.prompt.parametersList.map { it.parameterName } shouldBe listOf("CardId")
            }
            respondToOptionalAction(accept = false)
        }
    })
