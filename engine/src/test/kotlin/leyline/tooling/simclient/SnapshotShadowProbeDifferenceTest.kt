package leyline.tooling.simclient

import forge.card.MagicColor
import forge.game.mana.Mana
import forge.util.MyRandom
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeSameInstanceAs
import leyline.bridge.types.SeatId
import leyline.copilot.CopilotProposalService
import leyline.copilot.PromptDecisionResult
import leyline.copilot.PromptDecisionSource
import leyline.copilot.PromptUnavailableReason
import leyline.copilot.SimDecision
import leyline.copilot.SnapshotDecisionConsult
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.battlefield
import leyline.testkit.card
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage

/** What the snapshot-shadow probe keeps as a repeatable difference, and what it calls noise. */
class SnapshotShadowProbeDifferenceTest :
    SessionTest({
        val playableLand =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=Forest;Forest
            humanhand=Forest
            humanlibrary=Forest;Forest;Forest
            ailibrary=Mountain;Mountain;Mountain
            """.trimIndent()

        val twoAttackers =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=Grizzly Bears;Grizzly Bears
            humanlibrary=Forest;Forest;Forest
            ailibrary=Mountain;Mountain;Mountain
            """.trimIndent()

        fun MatchFlowHarness.priorityPrompt(): GREToClientMessage = allMessages.last { it.hasActionsAvailableReq() }

        fun MatchFlowHarness.attackPrompt(): GREToClientMessage {
            passUntil(maxPasses = 10) { allMessages.any { it.hasDeclareAttackersReq() } } shouldBe true
            return allMessages.last { it.hasDeclareAttackersReq() }
        }

        fun SnapshotDecisionConsult.answering(decision: SimDecision) =
            copy(result = PromptDecisionResult.Chosen(decision, PromptDecisionSource.Default))

        fun SnapshotShadowProbe.bucket() = stats().values.single()

        fun MatchFlowHarness.boardDifferences(prompt: GREToClientMessage): Map<String, List<String>> {
            var rebuilt = emptyMap<String, Set<String>>()
            SnapshotProposalSource(this).decide(prompt) { rebuilt = boardFacts(it) }
            return boardDifferences(boardFacts(bridge), rebuilt)
        }

        session("an answer the live game never gives is kept with its cause", puzzle = playableLand) {
            val source = SnapshotProposalSource(this)
            val probe =
                SnapshotShadowProbe(this, consult = { prompt, onBoard ->
                    source.decide(prompt, onBoard).answering(SimDecision.PassPriority)
                })

            probe.observe(priorityPrompt())

            val difference = probe.differences().single()
            assertSoftly {
                difference.cause shouldBe "answered by Default"
                difference.snapshot shouldContainExactly listOf("pass-priority")
                difference.live.single() shouldContain "(Forest)"
                probe.bucket().mismatch shouldBe 1
            }
        }

        session("an answer the live game also gives is noise", puzzle = playableLand) {
            val source = SnapshotProposalSource(this)
            var asked = 0
            val probe =
                SnapshotShadowProbe(this, consult = { prompt, onBoard ->
                    val real = source.decide(prompt, onBoard)
                    if (asked++ == 0) real.answering(SimDecision.PassPriority) else real
                })

            probe.observe(priorityPrompt())

            assertSoftly {
                probe.differences().shouldBeEmpty()
                probe.bucket().noise shouldBe 1
                probe.bucket().mismatch shouldBe 0
            }
        }

        session("a board that cannot be rebuilt is a difference, never a declined choice", puzzle = playableLand) {
            val source = SnapshotProposalSource(this)
            val probe =
                SnapshotShadowProbe(this, consult = { prompt, onBoard ->
                    source.decide(prompt, onBoard).copy(
                        result = PromptDecisionResult.Unavailable(PromptUnavailableReason.ConsultFailed, "test"),
                    )
                })

            probe.observe(priorityPrompt())

            val difference = probe.differences().single()
            assertSoftly {
                difference.cause shouldBe "no answer (ConsultFailed)"
                difference.snapshot shouldContainExactly listOf("failed")
            }
        }

        session(
            "a board that cannot be rebuilt is a difference even when the live game declines too",
            puzzle = playableLand.replace("humanhand=Forest", "humanhand=Forest;Grizzly Bears"),
        ) {
            playLand()
            val source = SnapshotProposalSource(this)
            val prompt = priorityPrompt()
            val live = CopilotProposalService(bridge, SeatId(1)).decide(prompt)
            (live as PromptDecisionResult.Unavailable).reason shouldBe PromptUnavailableReason.NoForgeChoice
            val probe =
                SnapshotShadowProbe(this, consult = { asked, onBoard ->
                    source.decide(asked, onBoard).copy(
                        result = PromptDecisionResult.Unavailable(PromptUnavailableReason.ConsultFailed, "test"),
                    )
                })

            probe.observe(prompt)

            val difference = probe.differences().single()
            assertSoftly {
                difference.live shouldContainExactly listOf("none")
                difference.snapshot shouldContainExactly listOf("failed")
                probe.bucket().bothUnavailable shouldBe 0
                probe.bucket().uncovered shouldBe 1
            }
        }

        session("each ask draws from its own seeded stream and none from the game's", puzzle = playableLand) {
            val source = SnapshotProposalSource(this)
            val stream = MyRandom.getRandom()
            val before = MyRandom.callCount(stream)

            fun draws(): List<Int> {
                val draws = mutableListOf<Int>()
                val probe =
                    SnapshotShadowProbe(this, consult = { prompt, onBoard ->
                        MyRandom.getRandom().nextInt()
                        val passing =
                            source.decide(prompt) {
                                onBoard(it)
                                draws += MyRandom.getRandom().nextInt()
                            }
                        passing.answering(SimDecision.PassPriority)
                    })
                probe.observe(priorityPrompt())
                return draws
            }

            val first = draws()
            assertSoftly {
                first.distinct().size shouldBe 4
                draws() shouldContainExactly first
                MyRandom.getRandom() shouldBeSameInstanceAs stream
                MyRandom.callCount(stream) shouldBe before
            }
        }

        session("the same attackers in another order are the same answer", puzzle = twoAttackers) {
            val prompt = attackPrompt()
            val attackers = prompt.declareAttackersReq.attackersList.map { it.attackerInstanceId }
            attackers.size shouldBe 2
            val source = SnapshotProposalSource(this)
            var live: SimDecision.DeclareAttackers? = null
            val probe =
                SnapshotShadowProbe(this, consult = { asked, onBoard ->
                    val real = source.decide(asked, onBoard)
                    val chosen = (real.result as PromptDecisionResult.Chosen).decision as SimDecision.DeclareAttackers
                    live = chosen
                    real.answering(chosen.copy(attackerInstanceIds = chosen.attackerInstanceIds.reversed()))
                })

            probe.observe(prompt)

            assertSoftly {
                live?.attackerInstanceIds?.size shouldBe 2
                probe.bucket().match shouldBe 1
            }
        }

        session("the board comparison names only the parts that differ", puzzle = playableLand) {
            boardDifferences(priorityPrompt()).shouldBeEmpty()

            val forest = human.battlefield.card("Forest")
            human.manaPool.addMana(Mana(MagicColor.GREEN, forest, null, human))

            val differences = boardDifferences(priorityPrompt())
            assertSoftly {
                differences.keys shouldContainExactly setOf("floating mana")
                differences.getValue("floating mana") shouldContain "-seat 1: 1"
            }
        }

        session(
            "a land drop the consult restores is no difference",
            puzzle = playableLand.replace("humanhand=Forest", "humanhand=Forest;Grizzly Bears"),
        ) {
            playLand()
            assertSoftly {
                human.landsPlayedThisTurn shouldBe 1
                boardDifferences(priorityPrompt()).keys shouldNotContain "land drops"
            }
        }

        session("an attack prompt without attackers compares equal to no combat", puzzle = twoAttackers) {
            boardDifferences(attackPrompt()) shouldBe emptyMap()
        }

        test("board parts come in name order whichever side has them") {
            boardDifferences(
                mapOf("types" to setOf("a")),
                mapOf("abilities" to setOf("b"), "types" to setOf("c")),
            ).keys.toList() shouldContainExactly
                listOf("abilities", "types")
        }
    })
