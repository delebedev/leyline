package leyline.tooling.simclient

import forge.card.MagicColor
import forge.game.mana.Mana
import forge.util.MyRandom
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeSameInstanceAs
import leyline.copilot.PromptDecisionResult
import leyline.copilot.PromptDecisionSource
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

        fun MatchFlowHarness.priorityPrompt(): GREToClientMessage = allMessages.last { it.hasActionsAvailableReq() }

        fun SnapshotDecisionConsult.passing() =
            copy(result = PromptDecisionResult.Chosen(SimDecision.PassPriority, PromptDecisionSource.Default))

        session("an answer the live game never gives is kept with its cause", puzzle = playableLand) {
            val source = SnapshotProposalSource(this)
            val probe = SnapshotShadowProbe(this, consult = { source.decide(it).passing() })
            val stream = MyRandom.getRandom()

            probe.observe(priorityPrompt())

            val difference = probe.differences().single()
            assertSoftly {
                difference.cause shouldBe "answered by Default"
                difference.snapshot shouldContainExactly listOf("pass-priority")
                difference.live.single() shouldContain "(Forest)"
                probe
                    .stats()
                    .values
                    .single()
                    .mismatch shouldBe 1
                MyRandom.getRandom() shouldBeSameInstanceAs stream
            }
        }

        session("an answer the live game also gives is noise", puzzle = playableLand) {
            val source = SnapshotProposalSource(this)
            var asked = 0
            val probe =
                SnapshotShadowProbe(this, consult = {
                    source.decide(it).let { real ->
                        if (asked++ ==
                            0
                        ) {
                            real.passing()
                        } else {
                            real
                        }
                    }
                })

            probe.observe(priorityPrompt())

            assertSoftly {
                probe.differences().shouldBeEmpty()
                probe
                    .stats()
                    .values
                    .single()
                    .noise shouldBe 1
                probe
                    .stats()
                    .values
                    .single()
                    .mismatch shouldBe 0
            }
        }

        session("the board comparison names only the parts that differ", puzzle = playableLand) {
            val source = SnapshotProposalSource(this)
            source.boardDifferences().shouldBeEmpty()

            val forest = human.battlefield.card("Forest")
            human.manaPool.addMana(Mana(MagicColor.GREEN, forest, null, human))

            val differences = source.boardDifferences()
            assertSoftly {
                differences.keys shouldContainExactly setOf("floating mana")
                differences.getValue("floating mana") shouldContain "-seat 1: 1"
            }
        }
    })
