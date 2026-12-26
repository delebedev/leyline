package leyline.match

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import leyline.config.MatchTimers
import leyline.game.data.ForgeCardRepository
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import wotc.mtgo.gre.external.messaging.Messages.TimerType
import java.util.concurrent.atomic.AtomicLong

class TurnClockSessionTest :
    SessionTest({
        fun timedPuzzle(
            field: String,
            play: MatchFlowHarness.(AtomicLong) -> Unit,
        ) {
            val harness =
                MatchFlowHarness(
                    fullControl = true,
                    cardRepositoryOverride = ForgeCardRepository.open(),
                    engineSettings = MatchFlowHarness.headlessEngineSettings().copy(timer = MatchTimers.TurnClocks),
                )
            try {
                harness.connect(
                    puzzleText =
                        """
                        [metadata]
                        Name:Turn clocks
                        Goal:Survive
                        Turns:3
                        [state]
                        ActivePlayer=Human
                        ActivePhase=Main1
                        HumanLife=20
                        AILife=20
                        removesummoningsickness=true
                        humanhand=Siege Wurm
                        humanbattlefield=$field
                        aibattlefield=Grizzly Bears;Grizzly Bears
                        humanlibrary=Forest;Forest;Forest
                        ailibrary=Forest;Forest;Forest
                        """.trimIndent(),
                )
                val clocks = harness.bridge.cutCoordinator.clocks
                val time = AtomicLong(clocks.now())
                clocks.now = time::get
                harness.play(time)
            } finally {
                harness.shutdown()
            }
        }

        fun MatchFlowHarness.timers() =
            with(bridge.cutCoordinator) {
                synchronized(feedLock) { checkNotNull(clocks.reading()).timers }
            }

        test("Done in a convoke window keeps the same running clock") {
            timedPuzzle("Forest;Forest;Forest;Forest;Forest;Forest;Forest;Grizzly Bears") { time ->
                castSpellByName("Siege Wurm") shouldBe true
                allMessages.last().hasPayCostsReq() shouldBe true
                time.addAndGet(3_000)
                bridge.cutCoordinator.clocks.checkDeadline()
                respondToPaymentDone()
                timers().filter { it.runningSinceMs != null }.map { it.type } shouldBe
                    listOf(TimerType.ActivePlayer, TimerType.Inactivity_a5e2)
            }
        }

        test("an attacker with two alternatives earns one creature bonus and one submission bonus") {
            timedPuzzle("Benalish Faithbonder;Wall of Wood") {
                passUntil(maxPasses = 10) { allMessages.last().hasDeclareAttackersReq() } shouldBe true
                val rows = allMessages.last().declareAttackersReq.qualifiedAttackersList

                fun duration() = timers().single { it.seat == 1 && it.type == TimerType.ActivePlayer }.durationSec
                rows.size shouldBe 2
                val attacker = rows.map { it.attackerInstanceId }.distinct().single()
                duration() shouldBe 61 + 22
                toggleAttackers(listOf(attacker))
                val before = duration()
                submitAttackers()
                assertSoftly {
                    before shouldBe 61 + 22
                    duration() shouldBe before + 7
                }
            }
        }
    })
