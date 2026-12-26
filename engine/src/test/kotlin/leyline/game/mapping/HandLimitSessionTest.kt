package leyline.game.mapping

import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import leyline.testkit.*
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

class HandLimitSessionTest :
    SessionTest({
        session(
            "playing and destroying Reliquary Tower changes the hand limit in the same updates",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Reliquary Tower;Demolish
                humanbattlefield=Mountain;Mountain;Mountain;Mountain
                humanlibrary=Mountain;Mountain;Mountain
                ailibrary=Forest;Forest;Forest
                """,
            fullControl = true,
        ) {
            val played = after { playLand("Reliquary Tower") shouldBe true }.messages
            val source = instanceIdOf("Reliquary Tower")
            val row = played.persistentAnnotationsOfType(AnnotationType.MiscContinuousEffect).single()
            row.affectorId shouldBe source
            val start = played.gameStateMessages().single { row in it.persistentAnnotationsList }
            start.playersList.single { it.systemSeatNumber == 1 }.maxHandSize shouldBe Int.MAX_VALUE
            val destroyed =
                after {
                    castSpellByName("Demolish") shouldBe true
                    selectTargetsIterative(listOf(source))
                    submitTargets()
                    passUntilResolved()
                }.messages
            destroyed.deletedPersistentAnnotationIds() shouldContain row.id
            val end = destroyed.gameStateMessages().single { row.id in it.diffDeletedPersistentAnnotationIdsList }
            end.playersList.single { it.systemSeatNumber == 1 }.maxHandSize shouldBe 7
        }
    })
