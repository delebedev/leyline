package leyline.behavior.cards

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest

class AkiriFearlessVoyagerAiTest :
    SessionTest({
        session(
            "the AI keeps its Plains when Akiri has no equipped creature to unattach from",
            turns = 4,
            puzzle = """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=Forest
            humanlibrary=Forest;Forest;Forest
            aibattlefield=Akiri, Fearless Voyager;Plains;Plains;Plains
            ailibrary=Island;Island;Island
        """,
        ) {
            passUntilTurn(3)
            assertSoftly {
                turn() shouldBe 3
                ai
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .filter { it.name == "Plains" }
                    .count { it.isTapped } shouldBe 0
            }
        }
    })
