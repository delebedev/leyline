package leyline.copilot

import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import leyline.bridge.types.SeatId
import leyline.testkit.MatchFlowHarness
import leyline.testkit.ScriptedAction
import leyline.testkit.SessionTest
import leyline.tooling.simclient.SnapshotProposalSource

/** A trigger choosing its targets is on the client's stack but not yet on Forge's; a rebuilt board answers like the live game. */
class TriggerTargetConsultTest :
    SessionTest({
        fun board(
            humanBattlefield: String,
            humanHand: String = "Plains",
        ) = """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanhand=$humanHand
            humanbattlefield=$humanBattlefield
            humanlibrary=Plains;Plains;Plains
            aibattlefield=Grizzly Bears;Serra Angel;Hill Giant
            ailibrary=Forest;Forest;Forest
            """.trimIndent()

        /** Passes to the trigger's prompt; the name of the one target the live game and a rebuilt board agree on. */
        fun MatchFlowHarness.agreedTarget(): String? {
            passUntil(maxPasses = 4) { allMessages.any { it.hasSelectTargetsReq() } }.shouldBeTrue()
            val prompt = allMessages.last { it.hasSelectTargetsReq() }
            val live = CopilotProposalService(bridge, SeatId(1)).decide(prompt)
            val rebuilt = SnapshotProposalSource(this).decide(prompt).result
            rebuilt shouldBe live
            val decision = live.shouldBeInstanceOf<PromptDecisionResult.Chosen>().decision.shouldBeInstanceOf<SimDecision.SelectTargets>()
            val chosen =
                decision.targetGroups.values
                    .flatten()
                    .single()
            return bridge.cardRepository.findNameByGrpId(accumulator.objects.getValue(chosen).grpId)
        }

        session(
            "an entering trigger aims at the creature Forge AI picks",
            puzzle = board("Mountain;Mountain;Mountain;Mountain", "Flametongue Kavu"),
        ) {
            castSpellByName("Flametongue Kavu").shouldBeTrue()
            agreedTarget() shouldBe "Serra Angel"
        }

        // Forge AI saves the blocker only while the stack is empty; otherwise it blinks Elvish Visionary for its own trigger.
        fun combat(hand: String) =
            """
            ActivePlayer=AI
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanhand=$hand
            humanbattlefield=Plains;Plains;Plains;Plains;Mountain;Mountain;Mountain;Grizzly Bears;Elvish Visionary
            humanlibrary=Plains;Plains;Plains
            aibattlefield=Hill Giant
            ailibrary=Forest;Forest;Forest
            """.trimIndent()

        fun MatchFlowHarness.castRestorationAngelAfterBlocks() {
            advanceToPhase("COMBAT_DECLARE_BLOCKERS")
            declareBlockers(mapOf(human.battlefield.iid("Grizzly Bears") to ai.battlefield.iid("Hill Giant")))
            castSpellByName("Restoration Angel").shouldBeTrue()
        }

        session(
            "Restoration Angel's trigger saves the blocker that would die",
            puzzle = combat("Restoration Angel"),
            aiScript = listOf(ScriptedAction.Attack(listOf("Hill Giant"))),
            fullControl = true,
        ) {
            castRestorationAngelAfterBlocks()
            agreedTarget() shouldBe "Grizzly Bears"
        }

        session(
            "Restoration Angel's trigger stays on the stack while Deflecting Swat changes its target",
            puzzle = combat("Restoration Angel;Deflecting Swat"),
            aiScript = listOf(ScriptedAction.Attack(listOf("Hill Giant"))),
            fullControl = true,
        ) {
            castRestorationAngelAfterBlocks()
            passUntil(maxPasses = 4) { allMessages.any { it.hasSelectTargetsReq() } }.shouldBeTrue()
            val trigger = allMessages.last { it.hasSelectTargetsReq() }.selectTargetsReq.sourceId
            selectTargets(listOf(human.battlefield.iid("Grizzly Bears")))
            castSpellByName("Deflecting Swat").shouldBeTrue()
            selectTargets(listOf(trigger))
            passUntil(maxPasses = 10) { allMessages.any { it.hasOptionalActionMessage() } }.shouldBeTrue()
            val accepted = messageSnapshot()
            respondToOptionalAction(accept = true)
            passUntil(maxPasses = 5) { messagesSince(accepted).any { it.hasSelectTargetsReq() } }.shouldBeTrue()
            agreedTarget() shouldBe "Elvish Visionary"
        }

        session(
            "of two attack triggers, the one the prompt names is asked about",
            puzzle = board("Araña, Heart of the Spider;Frost Titan"),
        ) {
            passUntil(maxPasses = 5) { allMessages.any { it.hasDeclareAttackersReq() } }.shouldBeTrue()
            declareAllAttackers()
            passUntil(maxPasses = 3) { allMessages.any { it.hasSelectNReq() } }.shouldBeTrue()
            val order = allMessages.last { it.hasSelectNReq() }.selectNReq.idsList
            respondToSelectN(listOf(order.first()))
            agreedTarget() shouldBe "Frost Titan"
        }
    })
