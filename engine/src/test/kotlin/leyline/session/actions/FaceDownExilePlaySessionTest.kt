package leyline.session.actions

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.shouldHaveNoLostPlays
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType

private fun flameshapePuzzle(battlefield: String): String =
    """
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20
    humanhand=Gandalf, Goblins' Bane
    humanbattlefield=$battlefield
    humanlibrary=Forest;Lightning Bolt;Mountain
    ailibrary=Island;Island;Island
    """.trimIndent()

/**
 * Flameshape exiles the top two cards face down and lets their owner play them
 * while they control a Wizard. A land among them is played from exile with the
 * ordinary land play.
 */
class FaceDownExilePlaySessionTest :
    SessionTest({
        fun MatchFlowHarness.castFlameshape() {
            val gandalf = human.hand.iid("Gandalf, Goblins' Bane")
            submitAction(
                allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq.actionsList.single {
                    it.actionType == ActionType.CastAdventure && it.instanceId == gandalf
                },
            )
            passUntilResolved()
        }

        fun MatchFlowHarness.exileLandPlays(): List<Action> {
            val forest = human.exile.iid("Forest")
            return allMessages
                .last { it.hasActionsAvailableReq() }
                .actionsAvailableReq.actionsList
                .filter { it.actionType == ActionType.Play_add3 && it.instanceId == forest }
        }

        session(
            "a face-down exiled land is played from exile while its owner controls a Wizard",
            puzzle = flameshapePuzzle("Ghitu Lavarunner;Mountain;Mountain"),
            offerDiff = true,
        ) {
            castFlameshape()
            human.exile.card("Forest").isFaceDown shouldBe true
            submitAction(exileLandPlays().single())
            assertSoftly {
                bridge.offerDiffDiagnostics.snapshot().shouldHaveNoLostPlays()
                human.battlefield.card("Forest").name shouldBe "Forest"
                human.landsPlayedThisTurn shouldBe 1
            }
        }

        session(
            "a face-down exiled land is not offered without a Wizard",
            puzzle = flameshapePuzzle("Grizzly Bears;Mountain;Mountain"),
        ) {
            castFlameshape()
            exileLandPlays().shouldBeEmpty()
        }
    })
