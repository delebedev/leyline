package leyline.behavior.cards

import io.kotest.matchers.shouldBe
import leyline.game.mapping.PromptIds
import leyline.testkit.SessionTest

/** A library search's prompt names what it looks for, not always a basic land card. */
class SearchPromptTest :
    SessionTest({
        fun puzzle(spell: String) =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanhand=$spell
            humanbattlefield=Swamp;Swamp;Swamp;Forest;Forest;Forest
            humanlibrary=Grizzly Bears;Forest;Island
            ailibrary=Forest;Forest;Forest
            """.trimIndent()

        for ((spell, prompt) in listOf(
            "Diabolic Tutor" to PromptIds.SEARCH_CARD,
            "Rampant Growth" to PromptIds.SEARCH_BASIC_LAND,
            "Worldly Tutor" to PromptIds.SEARCH_CREATURE,
        )) {
            session("$spell asks with prompt $prompt", puzzle = puzzle(spell)) {
                val start = messageSnapshot()
                check(castSpellByName(spell))
                passUntil(maxPasses = 10) { messagesSince(start).any { it.hasSearchReq() } }
                messagesSince(start).last { it.hasSearchReq() }.prompt.promptId shouldBe prompt
            }
        }
    })
