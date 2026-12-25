package leyline.mechanics.coinflip

import com.google.common.eventbus.Subscribe
import forge.game.event.GameEventFlipCoin
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import leyline.game.codes.DetailKeys
import leyline.testkit.SessionTest
import leyline.testkit.annotation
import leyline.testkit.detailInt
import leyline.tooling.headless.MatchFlowHarness
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

/** Records every coin flip Forge makes, in order. */
private class FlipRecorder {
    val flips = mutableListOf<GameEventFlipCoin>()

    @Subscribe
    fun receive(event: GameEventFlipCoin) {
        flips += event
    }
}

/**
 * Card shapes that flip a coin away from an activated ability: each player flipping,
 * flipping until a loss, a replacement as the card enters and a flip paid as a cost.
 * Each flip Forge makes is one CoinFlip row naming the flipper's seat and the result.
 */
class CoinFlipShapesTest :
    SessionTest({
        fun MatchFlowHarness.assertOneRowPerFlip(act: MatchFlowHarness.() -> Unit) {
            val recorder = FlipRecorder()
            bridge.getGame()!!.subscribeToEvents(recorder)
            val before = messageSnapshot()
            act()
            val rows =
                messagesSince(before)
                    .filter { it.hasGameStateMessage() }
                    .flatMap { it.gameStateMessage.annotationsList }
                    .filter { AnnotationType.CoinFlip in it.typeList }
            val flips = recorder.flips
            withClue("flips=${flips.map { it.flipper()?.name to it.won() }} rows=$rows") {
                flips.shouldNotBeEmpty()
                assertSoftly {
                    rows.map { it.affectedIdsList } shouldBe flips.map { listOf(if (it.flipper()!!.isAI) 2 else 1) }
                    rows.map { it.detailInt(DetailKeys.COIN_FLIP_RESULT) } shouldBe flips.map { if (it.won()) 1 else 2 }
                }
            }
        }

        fun puzzle(
            hand: String,
            battlefield: String,
        ) = """
            [metadata]
            Name:Coin flip shape
            Goal:Survive
            Turns:6
            Difficulty:Tutorial
            Description:A coin flip outside an activated ability.

            [state]
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanhand=$hand
            humanbattlefield=$battlefield
            humanlibrary=Plains;Plains;Plains;Plains
            aibattlefield=Grizzly Bears
            ailibrary=Plains;Plains;Plains;Plains
            """.trimIndent()

        // protocol: CoinFlip.transient
        session(
            "Goblin Assassin: each player's flip is a CoinFlip row for that player's seat",
            puzzle = puzzle("Goblin Assassin", "Mountain;Mountain;Mountain;Mountain;Mountain"),
        ) {
            assertOneRowPerFlip {
                castSpellByName("Goblin Assassin")
                passUntilResolved()
            }
        }

        // protocol: CoinFlip.transient
        session(
            "Crazed Firecat: every flip until the lost one is a CoinFlip row",
            puzzle = puzzle("Crazed Firecat", "Mountain;Mountain;Mountain;Mountain;Mountain;Mountain;Mountain"),
        ) {
            assertOneRowPerFlip {
                castSpellByName("Crazed Firecat")
                passUntilResolved()
            }
        }

        // protocol: CoinFlip.transient
        session(
            "Molten Sentry: the flip as it enters is a CoinFlip row",
            puzzle = puzzle("Molten Sentry", "Mountain;Mountain;Mountain;Mountain"),
        ) {
            assertOneRowPerFlip {
                castSpellByName("Molten Sentry")
                passUntilResolved()
            }
        }

        // protocol: CoinFlip.transient
        session(
            "Karplusan Minotaur: the flip paid for cumulative upkeep is a CoinFlip row",
            puzzle = puzzle("", "Karplusan Minotaur"),
        ) {
            assertOneRowPerFlip {
                holdNextOptionalAction()
                passUntil(maxPasses = 40) { allMessages.any { it.hasOptionalActionMessage() } }
                respondToOptionalAction(accept = true)
                passUntilResolved()
            }
        }

        // protocol: CoinFlip.within-resolution
        session(
            "Stitch in Time: a spell's flip names the spell",
            puzzle = puzzle("Stitch in Time", "Island;Mountain;Mountain"),
        ) {
            val before = messageSnapshot()
            castSpellByName("Stitch in Time")
            passUntilResolved()
            val annotations =
                gameStateMessagesSince(before)
                    .map { it.annotationsList }
                    .single { frame -> frame.any { AnnotationType.CoinFlip in it.typeList } }
            annotations.annotation(AnnotationType.CoinFlip).affectorId shouldBe
                annotations.annotation(AnnotationType.ResolutionStart).affectorId
        }
    })
