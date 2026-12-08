package leyline.mechanics.cascade

import io.kotest.matchers.shouldBe
import leyline.BoardTag
import leyline.game.mapping.PromptIds
import leyline.testkit.SessionTest

private fun puzzle(
    library: String,
    granter: String = "Quandrix, the Proof",
) = """
    [metadata]
    Name:Granted cascade on a sorcery
    Goal:Survive
    Turns:5
    Difficulty:Easy
    Description:Quandrix gives Farseek cascade.

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanhand=Farseek
    humanbattlefield=Forest;Forest;Island;$granter
    humanlibrary=$library
    ailibrary=Forest;Forest;Forest;Forest;Forest;Forest
    """.trimIndent()

/**
 * Cascade granted by a static (Quandrix, the Proof) to an instant or sorcery cast from hand. The
 * grant's "cast from your hand" filter must not be asked about the spell once it is on the stack.
 */
class GrantedCascadeTest :
    SessionTest({

        tags(BoardTag)

        session(
            "Farseek with granted cascade offers the cheaper card and casts it",
            forgeCatalog = true,
            puzzle = puzzle("Forest;Llanowar Elves;Island;Swamp;Mountain;Forest"),
        ) {
            holdNextOptionalAction()
            castSpellByName("Farseek") shouldBe true
            passUntil(maxPasses = 8) {
                allMessages.any { it.hasActionsAvailableReq() && it.prompt.promptId == PromptIds.FREE_CAST_FROM_REVEAL }
            } shouldBe true
            respondToOptionalAction(accept = true)
            passUntil(
                maxPasses = 12,
            ) { human.getZone(forge.game.zone.ZoneType.Battlefield).cards.any { it.name == "Llanowar Elves" } } shouldBe
                true
            isGameOver() shouldBe false
        }

        session(
            "Farseek with granted cascade and no cheaper card keeps the game going",
            forgeCatalog = true,
            puzzle = puzzle("Forest;Island;Terastodon;Swamp;Mountain;All Is Dust"),
        ) {
            castSpellByName("Farseek") shouldBe true
            passUntil(maxPasses = 8) { isGameOver() }
            isGameOver() shouldBe false
        }

        session(
            "a spell from hand on the stack under a not-from-hand grant keeps the game going",
            forgeCatalog = true,
            puzzle = puzzle("Forest;Island;Swamp;Mountain", granter = "The Twelfth Doctor"),
        ) {
            castSpellByName("Farseek") shouldBe true
            passUntil(maxPasses = 8) { isGameOver() }
            isGameOver() shouldBe false
        }
    })
