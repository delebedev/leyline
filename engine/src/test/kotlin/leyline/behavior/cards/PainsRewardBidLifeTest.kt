package leyline.behavior.cards

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import leyline.bridge.handoff.AutomaticAnswerRule
import leyline.bridge.handoff.BlockingInteraction
import leyline.bridge.handoff.ResolvedPromptRoute
import leyline.bridge.types.SeatId
import leyline.testkit.SessionTest
import leyline.testkit.clientMessage
import wotc.mtgo.gre.external.messaging.Messages.ClientMessageType
import wotc.mtgo.gre.external.messaging.Messages.NumericInputResp
import wotc.mtgo.gre.external.messaging.Messages.NumericInputType

private val PAINS_REWARD_PUZZLE =
    """
    # Design Narrative
    # Mechanic: life bidding. The caster opens the bid, then each other player may top it in turn order.
    # Forcing: Pain's Reward is the only hand card and three Swamps pay for it.
    # AI behavior: the opponent tops a bid below Pain's Reward's AI bid limit of 10 while it has life to spare.
    # Card roles:
    #   Pain's Reward - the bidding spell; the high bidder loses the bid in life and draws four cards.
    #   Swamps - pay {2}{B}.
    # Protocol path: Cast -> NumericInputReq opening bid -> SelectNReq top-or-pass per bidding round.

    [metadata]
    Name:Pain's Reward Life Bidding
    Goal:Win
    Turns:1
    Difficulty:Easy
    Description:Cast Pain's Reward and bid life against the opponent.

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanhand=Pain's Reward
    humanbattlefield=Swamp;Swamp;Swamp
    humanlibrary=Swamp;Swamp;Swamp;Swamp;Swamp;Swamp
    ailibrary=Forest;Forest;Forest;Forest;Forest;Forest
    """.trimIndent()

class PainsRewardBidLifeTest :
    SessionTest({
        session("An opening bid the opponent will not top wins the bidding", puzzle = PAINS_REWARD_PUZZLE) {
            val human = bridge.getPlayer(SeatId(1))!!
            nextNumericInput(10)
            check(castSpellByName("Pain's Reward"))
            passUntilResolved()
            val automatic =
                bridge
                    .promptBridge(SeatId(1))
                    .history
                    .mapNotNull { (it.route as? ResolvedPromptRoute.AutoResolve)?.rule }

            assertSoftly {
                automatic shouldBe listOf(AutomaticAnswerRule.HighBidderHoldsBid)
                human.life shouldBe 10
                human.getZone(ZoneType.Hand).size() shouldBe 4
                allMessages.none { it.hasSelectNReq() } shouldBe true
            }
        }

        session("A topped bid asks the caster to top it or let it stand", puzzle = PAINS_REWARD_PUZZLE) {
            val human = bridge.getPlayer(SeatId(1))!!
            val ai = bridge.getPlayer(SeatId(2))!!
            nextNumericInput(1)
            val req = castSpellUntilSelectNReq("Pain's Reward")
            val labels = req.prompt.parametersList.map { it.stringValue }

            assertSoftly {
                labels.size shouldBe 2
                labels[0] shouldStartWith "Top the high bid of "
                labels[1] shouldBe "Let the high bid stand"
            }
            respondToSelectN(listOf(req.idsList[1]))
            passUntilResolved()

            assertSoftly {
                human.life shouldBe 20
                human.getZone(ZoneType.Hand).size() shouldBe 0
                ai.life shouldBeLessThan 20
                ai.getZone(ZoneType.Hand).size() shouldBe 4
            }
        }

        // protocol: NumericInputReq.effect-amount
        session("The caster raises the high bid by more than nine and wins the bidding", puzzle = PAINS_REWARD_PUZZLE) {
            val human = bridge.getPlayer(SeatId(1))!!
            val ai = bridge.getPlayer(SeatId(2))!!
            nextNumericInput(1)
            val top = castSpellUntilSelectNReq("Pain's Reward")
            nextNumericInput(12)
            respondToSelectN(listOf(top.idsList[0]))
            passUntilResolved()
            val bids = allMessages.filter { it.hasNumericInputReq() }
            val instructions =
                bids.map { msg ->
                    msg.prompt.parametersList
                        .single { it.parameterName == "instruction" }
                        .stringValue
                }

            assertSoftly {
                bids.map { it.numericInputReq.numericInputType } shouldBe List(2) { NumericInputType.ChooseAnyAmount }
                instructions shouldBe listOf("Life bid: choose the opening bid", "Life bid: raise the high bid of 2 life by")
                bids[1].numericInputReq.minValue shouldBe 1
                bids[1].numericInputReq.maxValue shouldBe Int.MAX_VALUE
                human.life shouldBe 6
                human.getZone(ZoneType.Hand).size() shouldBe 4
                ai.life shouldBe 20
            }
        }

        session("A raise of 0, a cancel or a timeout never wins the bid at the current price", puzzle = PAINS_REWARD_PUZZLE) {
            val human = bridge.getPlayer(SeatId(1))!!
            nextNumericInput(1)
            val top = castSpellUntilSelectNReq("Pain's Reward")
            holdNextNumericInput()
            respondToSelectN(listOf(top.idsList[0]))
            val raise = allMessages.last { it.hasNumericInputReq() }
            send(
                clientMessage(ClientMessageType.NumericInputResp_097b) {
                    gameStateId = raise.gameStateId
                    respId = raise.msgId
                    setNumericInputResp(NumericInputResp.newBuilder().setNumericInputValue(0))
                },
            )
            send(clientMessage(ClientMessageType.CancelActionReq_097b) { gameStateId = raise.gameStateId })
            drainSink()
            val pending = bridge.cutCoordinator.currentBlockingInteraction()?.interaction as? BlockingInteraction.Numeric

            assertSoftly {
                // Neither the 0 nor the cancel answers the raise; a timeout answers 0, which declines.
                pending?.min shouldBe 1
                pending?.defaultValue shouldBe 0
                human.life shouldBe 20
            }
            respondToNumericInput(12)
            passUntilResolved()
            human.life shouldBe 6
        }
    })
