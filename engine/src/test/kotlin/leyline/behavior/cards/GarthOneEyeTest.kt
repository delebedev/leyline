package leyline.behavior.cards

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import leyline.testkit.card

/**
 * Garth One-Eye: "{T}: Choose a card name that hasn't been chosen from among Disenchant,
 * Braingeyser, Terror, Shivan Dragon, Regrowth, and Black Lotus. Create a copy of the card with
 * the chosen name. You may cast the copy." Once all six names are chosen the ability can still be
 * activated; it resolves without naming a new card. Forge then still offers a copy of the last
 * name chosen (#1426); this test only pins that the activation resolves.
 */
class GarthOneEyeTest :
    SessionTest({
        session(
            "a seventh activation after all six names were chosen resolves and play continues",
            fullControl = true,
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Garth One-Eye;Plains
                humanhand=Plains
                humanlibrary=Plains;Plains;Plains
                ailibrary=Forest;Forest;Forest
            """,
        ) {
            val garth = human.battlefield.card("Garth One-Eye")
            listOf("Disenchant", "Braingeyser", "Terror", "Shivan Dragon", "Regrowth", "Black Lotus")
                .forEach { garth.addNamedCard(it) }

            activateAbility("Garth One-Eye").shouldBeTrue()
            passUntil(maxPasses = 5) { game().stack.isEmpty || allMessages.any { it.hasOptionalActionMessage() } }
            if (allMessages.any { it.hasOptionalActionMessage() }) respondToOptionalAction(accept = false)
            val resolved = passUntil(maxPasses = 5) { game().stack.isEmpty }
            assertSoftly {
                resolved shouldBe true
                game().isGameOver shouldBe false
                garth.isTapped shouldBe true
            }
        }
    })
