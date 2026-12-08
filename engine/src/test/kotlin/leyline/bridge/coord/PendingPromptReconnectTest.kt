package leyline.bridge.coord

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.testkit.SessionTest
import leyline.testkit.performAction
import leyline.tooling.headless.MatchFlowHarness
import leyline.tooling.headless.selectNResp
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.CardType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameStateType

/** A reconnect while a decision is pending re-sends that request, and its answer still resolves the game. */
class PendingPromptReconnectTest :
    SessionTest({
        fun board(
            hand: String,
            battlefield: String = "",
        ) = """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=$battlefield
            humanhand=$hand
            humanlibrary=Grizzly Bears;Mountain;Walking Corpse;Island;Forest;Forest;Forest
            ailibrary=Mountain;Mountain;Mountain;Mountain;Mountain
            """.trimIndent()

        /** Reconnects and returns the re-sent request after checking the resync around it. */
        // protocol: Messages.pending-count
        fun MatchFlowHarness.reconnectResends(isRequest: (GREToClientMessage) -> Boolean): GREToClientMessage {
            val stale = allMessages.last(isRequest)
            val before = allRawMessages.size
            reconnectLocalSeat()
            val resync =
                allRawMessages
                    .drop(before)
                    .filter { it.hasGreToClientEvent() }
                    .map { it.greToClientEvent.greToClientMessagesList }
                    .single { batch -> batch.any { it.hasGameStateMessage() } }
            val fullAt = resync.indexOfFirst { it.hasGameStateMessage() }
            val full = resync[fullAt].gameStateMessage
            val resent = resync.single(isRequest)
            assertSoftly {
                resent.msgId shouldNotBe stale.msgId
                resent.gameStateId shouldNotBe stale.gameStateId
                full.type shouldBe GameStateType.Full
                full.gameStateId shouldBe resent.gameStateId
                // The announced request follows the GSM in the same array and ends it.
                full.pendingMessageCount shouldBe 1
                resync.drop(fullAt + 1) shouldBe listOf(resent)
            }
            return resent
        }

        session(
            "Optional action: the shock-land payment is re-sent and accepting it still pays",
            puzzle = board("Temple Garden"),
        ) {
            holdNextOptionalAction()
            send(
                submitWithGsId(
                    performAction {
                        actionType = ActionType.Play_add3
                        instanceId = human.hand.iid("Temple Garden")
                        grpId = bridge.cardRepository.findGrpIdByName("Temple Garden") ?: 0
                    },
                ),
            )
            drainSink()
            reconnectResends { it.hasOptionalActionMessage() }
            respondToOptionalAction(true)
            assertSoftly {
                human.life shouldBe 18
                human.battlefield.card("Temple Garden").isTapped shouldBe false
            }
        }

        session(
            "SelectN: the card-type choice is re-sent and answering it resolves the spell",
            puzzle = board("Winding Way", "Forest;Forest"),
        ) {
            castSpellUntilSelectNReq("Winding Way")
            val stale = allMessages.last { it.hasSelectNReq() }
            reconnectResends { it.hasSelectNReq() }
            // protocol: Messages.resp-correlates
            send(
                selectNResp(listOf(CardType.Land_a80b.number))
                    .toBuilder()
                    .setSystemSeatId(1)
                    .setGameStateId(stale.gameStateId)
                    .setRespId(stale.msgId)
                    .build(),
            )
            drainSink()
            bridge.hasPendingNonActionInteraction() shouldBe true
            respondToSelectN(listOf(CardType.Creature.number))
            passUntilResolved()
            assertSoftly {
                human.hand.card("Grizzly Bears").name shouldBe "Grizzly Bears"
                human.hand.card("Walking Corpse").name shouldBe "Walking Corpse"
            }
        }

        session("Targeting: the target request is re-sent and the chosen target is dealt damage", puzzle = board("Shock", "Mountain")) {
            castSpellUntilSelectTargetsReq("Shock")
            reconnectResends { it.hasSelectTargetsReq() }
            selectTargets(listOf(2))
            passUntilResolved()
            ai.life shouldBe 18
        }

        session(
            "Modal: the mode choice is re-sent and the chosen mode resolves",
            puzzleFile = "data/puzzles/modal-etb.pzl",
        ) {
            castSpellUntilCastingTimeOptionsReq("Trufflesnout")
            val modal = reconnectResends { it.hasCastingTimeOptionsReq() }.castingTimeOptionsReq.getCastingTimeOptionReq(0).modalReq
            // Trufflesnout's second mode gains 4 life.
            respondModalChoice(listOf(modal.getModalOptions(1).grpId))
            human.life shouldBe 24
        }
    })
