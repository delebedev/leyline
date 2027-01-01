package leyline.behavior.cards

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest

class KohTheFaceStealerAiTest :
    SessionTest({
        session(
            "the AI pays 1 life once to choose the exiled card that gives Koh an ability",
            turns = 4,
            puzzle = """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=40
            humanbattlefield=Forest
            humanlibrary=Forest;Forest;Forest
            aibattlefield=Koh, the Face Stealer|Id:1
            aiexile=Prodigal Sorcerer|ExiledWith:1;Colossal Dreadmaw|ExiledWith:1
            ailibrary=Island;Island;Island
        """,
        ) {
            passUntilTurn(3)
            assertSoftly {
                turn() shouldBe 3
                ai.life shouldBe 39
                ai.battlefield
                    .card("Koh, the Face Stealer")
                    .chosenCards
                    .map { it.name } shouldBe listOf("Prodigal Sorcerer")
            }
        }
    })
