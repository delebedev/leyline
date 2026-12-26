package leyline.match

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import leyline.bridge.types.SeatId
import leyline.config.MatchTimers
import leyline.game.data.ForgeCardRepository
import leyline.game.state.ProjectionViewerRole
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.after
import leyline.tooling.headless.HeadlessResponseMode
import leyline.tooling.headless.ScriptedAction
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.TimerType
import java.util.concurrent.atomic.AtomicLong

class TurnClockSessionTest :
    SessionTest({
        fun timedPuzzle(
            field: String,
            opponent: String = "Grizzly Bears;Grizzly Bears",
            script: List<ScriptedAction>? = null,
            play: MatchFlowHarness.(AtomicLong) -> Unit,
        ) {
            val harness =
                MatchFlowHarness(
                    fullControl = true,
                    responseMode = HeadlessResponseMode.PolicyVisible,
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
                        aibattlefield=$opponent
                        humanlibrary=Forest;Forest;Forest
                        ailibrary=Forest;Forest;Forest
                        """.trimIndent(),
                    aiScript = script,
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

        test("a rejected declaration adds nothing and the legal retry adds seven seconds") {
            timedPuzzle("Bloodrock Cyclops;Grizzly Bears") {
                advanceToCombat()

                fun duration() = timers().single { it.seat == 1 && it.type == TimerType.ActivePlayer }.durationSec
                val before = duration()
                toggleAttackers(listOf(human.battlefield.iid("Grizzly Bears")))
                val reopened = after { submitAttackers() }.expectOneDeclareAttackersReq()
                val rejected = duration()
                declareAttackers(listOf(human.battlefield.iid("Bloodrock Cyclops")))
                assertSoftly {
                    reopened.hasRequirements shouldBe true
                    rejected shouldBe before
                    duration() shouldBe before + 7
                }
            }
        }

        test("standalone damage assignment shows the delay before the player answers") {
            timedPuzzle(
                "Charging Monstrosaur",
                "Grizzly Bears;Runeclaw Bear",
                listOf(
                    ScriptedAction.Block(mapOf("Grizzly Bears" to "Charging Monstrosaur", "Runeclaw Bear" to "Charging Monstrosaur")),
                    ScriptedAction.PassPriority,
                ),
            ) {
                advanceToCombat()
                val observer = SeatId(2)
                bridge.cutCoordinator.registerViewer(observer, ProjectionViewerRole.Observer)
                declareAttackers(listOf(human.battlefield.iid("Charging Monstrosaur")))
                passUntil(maxPasses = 10) { allMessages.any { it.hasAssignDamageReq() } } shouldBe true
                val request = allMessages.last { it.hasAssignDamageReq() }
                val notices = allMessages.filter { it.msgId > request.msgId && it.hasTimerStateMessage() }
                val other =
                    bridge.cutCoordinator
                        .drain(observer)
                        .flatten()
                        .filter { it.msgId > request.msgId && it.hasTimerStateMessage() }
                val notice = notices.single().timerStateMessage
                assertSoftly {
                    other.single().timerStateMessage shouldBe notice
                    notice.seatId shouldBe 1
                    notice.timersCount shouldBe 6
                    notice.timersList.filter { it.running }.map { it.type to it.elapsedMs } shouldBe listOf(TimerType.Delay_a5e2 to 0)
                }
                val assigner = request.assignDamageReq.damageAssignersList.single()
                val division = assigner.assignmentsList.map { it.instanceId to it.assignedDamage }
                after { assignDamage(listOf(assigner.instanceId to division)) }.messages.any {
                    it.type == GREMessageType.AssignDamageConfirmation_695e
                } shouldBe true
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
