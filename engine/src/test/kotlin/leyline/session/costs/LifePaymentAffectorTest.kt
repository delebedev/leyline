package leyline.session.costs

import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

class LifePaymentAffectorTest :
    SessionTest({

        session(
            "life paid by a mana ability names the permanent whose ability paid it",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Savannah Lions
                humanbattlefield=Mana Confluence
                humanlibrary=Plains;Plains;Plains
                ailibrary=Forest;Forest;Forest
                """.trimIndent(),
        ) {
            // protocol: ModifiedLife.affector
            val confluence = human.battlefield.iid("Mana Confluence")
            castSpellByName("Savannah Lions")
            passUntilResolved()
            human.life shouldBe 19
            allMessages
                .filter { it.hasGameStateMessage() }
                .flatMap { it.gameStateMessage.annotationsList }
                .single { AnnotationType.ModifiedLife in it.typeList }
                .affectorId shouldBe confluence
        }
    })
