package leyline.session.zones

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import leyline.testkit.after
import leyline.testkit.detailString
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

/** A resolution that discards and then draws writes its transfers in that order. */
class DiscardThenDrawOrderTest :
    SessionTest({
        session(
            "Balin's discard your hand, then draw that many writes the Discard transfers before the Draw ones",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Balin, Loremaster;Forest;Island
                humanbattlefield=Mountain;Mountain;Mountain;Mountain;Mountain
                humanlibrary=Swamp;Swamp;Swamp;Swamp;Swamp
                ailibrary=Forest;Forest;Forest;Forest;Forest
                """.trimIndent(),
        ) {
            holdNextOptionalAction()
            castSpellByName("Balin, Loremaster") shouldBe true
            passUntil(maxPasses = 10) { allMessages.any { it.hasOptionalActionMessage() } }.shouldBeTrue()
            val slice =
                after {
                    respondToOptionalAction(true)
                    passUntilResolved()
                }
            val categories =
                slice.messages
                    .filter { it.hasGameStateMessage() }
                    .flatMap { it.gameStateMessage.annotationsList }
                    .filter { AnnotationType.ZoneTransfer_af5a in it.typeList }
                    .map { it.detailString("category") }
                    .filter { it == "Discard" || it == "Draw" }
            // protocol: AnnotationOrdering.effect-order
            assertSoftly {
                categories shouldBe listOf("Discard", "Discard", "Draw", "Draw")
            }
        }
    })
