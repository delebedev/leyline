package leyline.session.targeting

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.bridge.types.SeatId
import leyline.infra.ListMessageSink
import leyline.match.ConnectionState
import leyline.match.MatchSession
import leyline.testkit.SessionTest
import leyline.testkit.cancelActionReq
import leyline.testkit.selectTargetsResp
import leyline.testkit.submitTargetsReq

class TargetRequestLifetimeTest :
    SessionTest({
        session(
            "only the outstanding target request consumes a selection or submission",
            fullControl = true,
            puzzleFile = "data/puzzles/bolt-face.pzl",
        ) {
            castSpellByName("Lightning Bolt").shouldBeTrue()
            val previous = submitWithGsId(selectTargetsResp(listOf(OPPONENT_SEAT)))
            cancelAction()
            bridge.responseAcceptance.hasOutstandingPrompt(previous.respId).shouldBeFalse()
            castSpellByName("Lightning Bolt").shouldBeTrue()
            val current = submitWithGsId(selectTargetsResp(listOf(OPPONENT_SEAT)))
            current.respId shouldNotBe previous.respId
            current.gameStateId shouldNotBe previous.gameStateId
            val tracker = bridge.responseAcceptance
            val before = tracker.responsesAccepted()

            // The choices are identical after recasting. Neither the cancelled reply nor a
            // selection with the old state and the new message id answers the new prompt.
            send(previous)
            send(current.toBuilder().setRespId(previous.respId).build())
            send(current.toBuilder().setGameStateId(previous.gameStateId).build())
            drainSink()
            assertSoftly {
                tracker.responsesAccepted() shouldBe before
                tracker.hasOutstandingPrompt(current.respId).shouldBeTrue()
                pendingPrompt()?.msgId shouldBe current.respId
                matchSession().copilotProposal().reason shouldNotBe "stale prompt: pending prompt is no longer outstanding"
            }

            selectTargetsIterative(listOf(OPPONENT_SEAT))
            val done = submitWithGsId(submitTargetsReq())
            done.respId shouldNotBe current.respId
            send(current)
            send(done.toBuilder().setGameStateId(previous.gameStateId).build())
            drainSink()
            assertSoftly {
                tracker.responsesAccepted() shouldBe before + 1
                tracker.hasOutstandingPrompt(done.respId).shouldBeTrue()
                pendingPrompt()?.msgId shouldBe done.respId
            }

            // protocol: SelectTargetsReq.submit-commits
            submitTargets()
            send(done)
            drainSink()
            tracker.responsesAccepted() shouldBe before + 2
            passUntilResolved()
            ai.life shouldBe 17
        }

        session("the other seat cannot answer the player's targeting prompt", puzzleFile = "data/puzzles/bolt-face.pzl") {
            castSpellByName("Lightning Bolt").shouldBeTrue()
            val player = matchSession()
            bridge.configureSyntheticSeat(SeatId(OPPONENT_SEAT))
            val other =
                MatchSession(
                    ConnectionState(SeatId(OPPONENT_SEAT), player.matchId, ListMessageSink(), player.registry),
                    bridge,
                    paceDelayMs = 0,
                )
            val selection = submitWithGsId(selectTargetsResp(listOf(OPPONENT_SEAT)))
            val before = bridge.responseAcceptance.responsesAccepted()
            other.onCancelAction(submitWithGsId(cancelActionReq()))
            val targeting = bridge.cutCoordinator.targeting
            targeting.current()?.gameStateId shouldBe selection.gameStateId
            other.onSelectTargets(selection)
            bridge.responseAcceptance.responsesAccepted() shouldBe before
            bridge.responseAcceptance.hasOutstandingPrompt(selection.respId).shouldBeTrue()
            selectTargetsIterative(listOf(OPPONENT_SEAT))
            val confirmation = submitWithGsId(submitTargetsReq())
            other.onSubmitTargets(confirmation)
            bridge.responseAcceptance.hasOutstandingPrompt(confirmation.respId).shouldBeTrue()
            submitTargets()
            passUntilResolved()
            ai.life shouldBe 17
        }
    })
