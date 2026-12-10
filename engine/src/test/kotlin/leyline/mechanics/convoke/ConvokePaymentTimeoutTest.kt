package leyline.mechanics.convoke

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import leyline.bridge.coord.GameLoopPoller
import leyline.bridge.handoff.PromptCallStatus
import leyline.bridge.types.SeatId
import leyline.config.EngineSettings
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.after
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType

/** A convoke payment window that times out, which needs engine timeouts short enough to reach in a test. */
class ConvokePaymentTimeoutTest :
    SessionTest({
        test("A payment window that times out keeps the creatures already convoked and Forge pays the rest") {
            val h =
                MatchFlowHarness(
                    engineSettings =
                        EngineSettings(
                            aiSpeed = 0.0,
                            bridgeTimeoutMs = 5_000L,
                            promptFailsafeMs = 3_000L,
                            aiTurnWaitMs = 500L,
                            mulliganWaitMs = 500L,
                        ),
                )
            try {
                h.connect(
                    puzzleText =
                        """
                        [metadata]
                        Name:convoke payment timeout
                        Goal:Win
                        Turns:1

                        [state]
                        ActivePlayer=Human
                        ActivePhase=Main1
                        HumanLife=20
                        AILife=20
                        humanhand=Venerated Loxodon
                        humanbattlefield=Forest;Forest;Emmara, Soul of the Accord;Llanowar Elves;Savannah Lions
                        humanlibrary=Plains;Plains;Plains
                        ailibrary=Mountain;Mountain;Mountain
                        """.trimIndent(),
                )
                h.run {
                    val (emmara, lions) = listOf("Emmara, Soul of the Accord", "Savannah Lions").map { human.battlefield.iid(it) }
                    after { castSpellByName("Venerated Loxodon").shouldBeTrue() }.expectOnePayCostsReq()
                    respondToMakePayment(emmara)
                    after { respondToMakePayment(lions) }
                        .expectOnePayCostsReq()
                        .manaCostList
                        .single()
                        .count shouldBe 3
                    GameLoopPoller.awaitCondition(timeoutMs = 20_000L) {
                        drainSink()
                        bridge.promptBridge(SeatId(1)).history.any { it.outcome == PromptCallStatus.TIMEOUT }
                    }
                    passUntilResolved(maxPasses = 8)
                    assertSoftly {
                        human.battlefield.iid("Venerated Loxodon") shouldBeGreaterThan 0
                        allMessages.count { it.type == GREMessageType.IllegalRequest } shouldBe 0
                    }
                    assertTapped(listOf(emmara, lions))
                }
            } finally {
                h.shutdown()
            }
        }
    })
