package leyline.behavior.cards

import forge.game.GameEndReason
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest

/**
 * Vito, Thorn of the Dusk Rose with Exquisite Blood against a player who can't lose (Herald of Eternal
 * Dawn) is a loop of mandatory triggers that nothing can stop, so the game is a draw (CR 104.4b).
 */
class EndlessDrainLoopDrawTest :
    SessionTest({
        session(
            "a drain loop against a player who can't lose ends the game as a draw",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Herald of Eternal Dawn;Swamp;Swamp
                humanhand=Night's Whisper
                humanlibrary=Plains;Plains;Plains;Plains;Plains
                aibattlefield=Vito, Thorn of the Dusk Rose;Exquisite Blood
                ailibrary=Plains;Plains;Plains;Plains;Plains
                """.trimIndent(),
        ) {
            castSpellByName("Night's Whisper") shouldBe true
            val over = passUntil(maxPasses = 40) { game().isGameOver }
            assertSoftly {
                over shouldBe true
                game().outcome.winCondition shouldBe GameEndReason.Draw
                game().outcome.isDraw shouldBe true
            }
        }
    })
