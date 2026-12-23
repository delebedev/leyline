package leyline.copilot

import forge.game.card.CounterEnumType
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldBeIn
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import leyline.bridge.types.SeatId
import leyline.game.snapshot.GsmSnapshot
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.TestCardRegistry
import wotc.mtgo.gre.external.messaging.Messages.ClientToGREMessage
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.OptionContext
import wotc.mtgo.gre.external.messaging.Messages.SelectionContext

/** A discard request that may be left empty: a cost is paid in full, and only Forge AI may decline a choice. */
class DiscardCostConsultTest :
    SessionTest({
        val psychicFrog =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=Psychic Frog;Island
            humanhand=Hill Giant;Craw Wurm;Swamp
            humanlibrary=Island;Island;Island
            ailibrary=Mountain;Mountain;Mountain
            """.trimIndent()
        val twinnedVision =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=Island;Island;Island
            humanhand=Hill Giant;Craw Wurm;Swamp
            humangraveyard=Twinned Vision
            humanlibrary=Island;Island;Island
            ailibrary=Mountain;Mountain;Mountain
            """.trimIndent()

        fun MatchFlowHarness.discardPrompt(): GREToClientMessage {
            passUntil(maxPasses = 4) { allMessages.any { it.hasSelectNReq() } } shouldBe true
            return allMessages.last { it.hasSelectNReq() }.also {
                assertSoftly(it.selectNReq) {
                    context shouldBe SelectionContext.Discard_a163
                    optionContext shouldBe OptionContext.Payment
                    minSel shouldBe 0
                }
            }
        }

        /** The same prompt answered against the running game and against a board rebuilt from its state. */
        fun MatchFlowHarness.consult(
            source: String,
            prompt: GREToClientMessage,
        ): CopilotProposal {
            if (source == "live") return CopilotProposalService(bridge, SeatId(1)).propose(prompt)
            val snapshot = GsmSnapshot.capture(game(), bridge, "consult", 0)
            val gsm = StateMapper.buildFromSnapshot(snapshot, 0, "consult", bridge, viewingSeatId = 1).gsm
            return SnapshotConsult.consult(gsm, prompt, 1, TestCardRegistry.repo).proposal
        }

        fun MatchFlowHarness.deliver(proposal: CopilotProposal) {
            val bytes =
                proposal.responses
                    .single()
                    .chunked(2)
                    .map { it.toInt(16).toByte() }
                    .toByteArray()
            send(ClientToGREMessage.parseFrom(bytes))
            drainSink()
        }

        fun MatchFlowHarness.advise(prompt: GREToClientMessage) =
            PromptDecisionAdvisor(ForgeAiPolicy({ bridge }, SeatId(1)))
                .decide(prompt)
                .shouldBeInstanceOf<PromptDecisionResult.Chosen>()

        for (source in listOf("live", "snapshot")) {
            session("Psychic Frog's discard is paid with the $source consult's card", puzzle = psychicFrog, fullControl = true) {
                activateAbility("Psychic Frog") shouldBe true
                val prompt = discardPrompt()
                val proposal = consult(source, prompt)
                assertSoftly(proposal) {
                    intent shouldBe "select_n"
                    reason.shouldBeNull()
                    targets.single().instanceId shouldBeIn prompt.selectNReq.idsList
                }
                deliver(proposal)
                passUntil(maxPasses = 4) { human.battlefield.card("Psychic Frog").getCounters(CounterEnumType.P1P1) > 0 }
                assertSoftly {
                    human.getZone(ZoneType.Hand).size() shouldBe 2
                    human.getZone(ZoneType.Graveyard).size() shouldBe 1
                    human.battlefield.card("Psychic Frog").getCounters(CounterEnumType.P1P1) shouldBe 1
                }
            }

            session("Twinned Vision's flashback is paid with the $source consult's card", puzzle = twinnedVision, fullControl = true) {
                castFromGraveyard("Twinned Vision") shouldBe true
                val prompt = discardPrompt()
                val proposal = consult(source, prompt)
                assertSoftly(proposal) {
                    intent shouldBe "select_n"
                    reason.shouldBeNull()
                    targets.single().instanceId shouldBeIn prompt.selectNReq.idsList
                }
                deliver(proposal)
                passUntilResolved()
                assertSoftly {
                    // One card discarded, two drawn, and the spell is gone, so it is not offered again.
                    human.getZone(ZoneType.Hand).size() shouldBe 4
                    human.getZone(ZoneType.Exile).cards.map { it.name } shouldBe listOf("Twinned Vision")
                }
            }
        }

        session("the choice is reported as Forge AI's, and Forge AI as asked", puzzle = psychicFrog, fullControl = true) {
            activateAbility("Psychic Frog") shouldBe true
            val prompt = discardPrompt()
            val chosen = advise(prompt)
            val unreadable = prompt.toBuilder().apply { selectNReqBuilder.addIds(9999) }.build()
            val unasked = advise(unreadable)
            assertSoftly {
                chosen.source shouldBe PromptDecisionSource.ForgeAi
                chosen.forgeAiAttempted shouldBe true
                unasked.decision shouldBe SimDecision.SelectN(emptyList())
                unasked.source shouldBe PromptDecisionSource.Default
                unasked.forgeAiAttempted shouldBe false
                unasked.note.shouldNotBeNull() shouldStartWith "unconsidered:"
            }
        }

        fun painfulQuandary(life: Int) =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=$life
            AILife=20
            humanbattlefield=Mountain
            humanhand=Lightning Bolt;Hill Giant;Craw Wurm
            humanlibrary=Mountain;Mountain;Mountain
            aibattlefield=Painful Quandary
            ailibrary=Mountain;Mountain;Mountain
            """.trimIndent()

        session("an unless cost Forge AI would not pay is declined, and says so", puzzle = painfulQuandary(life = 20), fullControl = true) {
            castSpellByName("Lightning Bolt") shouldBe true
            selectTargets(listOf(2))
            val prompt = discardPrompt()
            assertSoftly {
                advise(prompt).source shouldBe PromptDecisionSource.ForgeAi
                for (source in listOf("live", "snapshot")) {
                    val proposal = consult(source, prompt)
                    proposal.targets.shouldBeEmpty()
                    proposal.reason.shouldNotBeNull() shouldStartWith "declined:"
                }
            }
        }

        session("an unless cost Forge AI would pay names the card", puzzle = painfulQuandary(life = 8), fullControl = true) {
            castSpellByName("Lightning Bolt") shouldBe true
            selectTargets(listOf(2))
            val prompt = discardPrompt()
            assertSoftly {
                for (source in listOf("live", "snapshot")) {
                    val proposal = consult(source, prompt)
                    proposal.targets.single().instanceId shouldBeIn prompt.selectNReq.idsList
                    proposal.reason.shouldBeNull()
                }
            }
        }

        session(
            "a rebuilt board without the spell being countered does not speak for Forge AI",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Mountain
                humanhand=Lightning Bolt;Hill Giant;Craw Wurm
                humanlibrary=Mountain;Mountain;Mountain
                aibattlefield=Reality Smasher
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
            fullControl = true,
        ) {
            castSpellByName("Lightning Bolt") shouldBe true
            selectTargets(listOf(ai.battlefield.iid("Reality Smasher")))
            val prompt = discardPrompt()
            assertSoftly {
                consult("live", prompt).targets.single().instanceId shouldBeIn prompt.selectNReq.idsList
                consult("snapshot", prompt).reason.shouldNotBeNull() shouldStartWith "unconsidered:"
            }
        }

        session(
            "an effect that lets the player discard any number is not a cost to pay in full",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Forest;Forest
                humanhand=Rites of Spring;Hill Giant;Craw Wurm
                humanlibrary=Forest;Forest;Forest
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
            fullControl = true,
        ) {
            castSpellByName("Rites of Spring") shouldBe true
            val prompt = discardPrompt()
            assertSoftly {
                prompt.selectNReq.maxSel shouldBe 2
                for (source in listOf("live", "snapshot")) {
                    val proposal = consult(source, prompt)
                    proposal.targets.shouldBeEmpty()
                    proposal.reason.shouldNotBeNull() shouldStartWith "declined:"
                }
            }
        }
    })
