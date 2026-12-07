package leyline.behavior.cards

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import leyline.testkit.beOnBattlefieldOf

/**
 * "As this enters, note the most prevalent creature type in an opponent's library" notes
 * nothing when that library holds no creature card, and the permanent still enters.
 */
class MostPrevalentCreatureTypeNoteTest :
    SessionTest({
        fun board(
            hand: String,
            aiLibrary: String,
        ) = """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=Island;Island;Mountain;Mountain;Forest
            humanhand=$hand;Forest
            humanlibrary=Island;Island;Island
            ailibrary=$aiLibrary
            """.trimIndent()

        for (card in listOf("Banescale Serpent", "Favored Enemy")) {
            session(
                "$card enters and notes no type when the opponent's library holds no creature card",
                puzzle = board(card, aiLibrary = "Island;Island;Mountain;Mountain;Swamp"),
            ) {
                check(resolveSpell(card)) { "Could not cast $card" }
                val entered = human.battlefield.card(card)
                assertSoftly {
                    card should beOnBattlefieldOf(human)
                    entered.hasAnyNotedType() shouldBe false
                    isGameOver() shouldBe false
                    game().stackZone.size() shouldBe 0
                }
                playLand("Forest") shouldBe true
            }
        }

        session(
            "Banescale Serpent notes the most prevalent creature type in the opponent's library",
            puzzle = board("Banescale Serpent", aiLibrary = "Grizzly Bears;Grizzly Bears;Walking Corpse;Island;Island"),
        ) {
            check(resolveSpell("Banescale Serpent")) { "Could not cast Banescale Serpent" }
            human.battlefield
                .card("Banescale Serpent")
                .notedTypes
                .toList() shouldBe listOf("Bear")
        }
    })
