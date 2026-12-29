package leyline.session.combat

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.maps.shouldNotContainKey
import io.kotest.matchers.shouldBe
import leyline.bridge.types.SeatId
import leyline.copilot.CombatDeclarationDiff
import leyline.copilot.CopilotProposal
import leyline.copilot.CopilotProposalService
import leyline.copilot.SuppliedBlock
import leyline.copilot.SuppliedDecision
import leyline.testkit.MatchFlowHarness
import leyline.testkit.ScriptedAction
import leyline.testkit.SessionTest
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage

private fun board(
    mine: String,
    attackers: String,
) = """
    ActivePlayer=AI
    ActivePhase=Main1
    HumanLife=20
    AILife=20
    humanbattlefield=$mine
    humanlibrary=Forest;Forest;Forest;Forest;Forest
    aibattlefield=$attackers
    ailibrary=Island;Island;Island;Island;Island
    """

private fun attackWith(vararg names: String) = listOf(ScriptedAction.Attack(names.toList()), ScriptedAction.PassPriority)

/** Copilot's block steps, delivered to the session until it submits or has no step. */
private class BlockWalk(
    private val harness: MatchFlowHarness,
) {
    val service = CopilotProposalService(harness.bridge, SeatId(1))

    init {
        harness.passUntil(maxPasses = 40) { harness.allMessages.any { it.hasDeclareBlockersReq() } }.shouldBeTrue()
    }

    fun request(): GREToClientMessage = harness.allMessages.last { it.hasDeclareBlockersReq() }

    fun committed(): Map<Int, Int> = CombatDeclarationDiff.committedBlocks(request().declareBlockersReq)

    /** The intents of the steps taken, the last one not delivered; the declaration then is [committed]. */
    fun intents(step: (GREToClientMessage) -> CopilotProposal): List<String> {
        val intents = mutableListOf<String>()
        repeat(6) {
            val proposal = step(request())
            intents += proposal.intent
            when {
                proposal.intent == "unblock" -> harness.deselectBlocker(proposal.responseIds.single())
                proposal.intent == "block" && proposal.blocks.isNotEmpty() ->
                    harness.toggleBlockers(proposal.blocks.associate { it.blocker.instanceId to it.attacker.instanceId })
                else -> return intents
            }
        }
        return intents
    }

    fun supply(vararg blocks: Pair<Int, Int>): List<String> {
        val plan = SuppliedDecision(intent = "block", blocks = blocks.map { SuppliedBlock(it.first, it.second) })
        return intents { service.realize(it, plan) }
    }
}

class CopilotBlockRestrictionTest :
    SessionTest({
        session(
            "one blocker satisfies a shared requirement and the plan survives the echo",
            puzzle = board("Grizzly Bears;Savannah Lions", "Gaea's Protector"),
            aiScript = attackWith("Gaea's Protector"),
        ) {
            val walk = BlockWalk(this)
            val none = SuppliedDecision("block")
            val before = walk.service.realize(walk.request(), none)
            val protector = ai.battlefield.iid("Gaea's Protector")
            assertSoftly {
                before.combatPlan?.values?.toList() shouldBe listOf(protector)
                walk.supply() shouldBe listOf("block", "block")
                walk.committed() shouldBe before.combatPlan
                walk.service.realize(walk.request(), none).combatPlan shouldBe before.combatPlan
                val other = listOf("Grizzly Bears", "Savannah Lions").map { human.battlefield.iid(it) }.single { it !in walk.committed() }
                val swap = none.copy(blocks = listOf(SuppliedBlock(other, protector)))
                walk.service.realize(walk.request(), swap).combatPlan shouldBe mapOf(other to protector)
            }
        }

        session(
            "a supplied lone block on a menace attacker is corrected or taken back",
            puzzle = board("Grizzly Bears;Hill Giant", "Boggart Brute"),
            aiScript = attackWith("Boggart Brute"),
        ) {
            val walk = BlockWalk(this)
            val brute = ai.battlefield.iid("Boggart Brute")
            val bears = human.battlefield.iid("Grizzly Bears")
            val giant = human.battlefield.iid("Hill Giant")
            assertSoftly {
                val pair = SuppliedDecision("block", blocks = listOf(SuppliedBlock(bears, brute), SuppliedBlock(giant, brute)))
                walk.service.realize(walk.request(), pair).combatPlan shouldBe mapOf(bears to brute, giant to brute)
                walk.supply(bears to brute) shouldBe listOf("block", "unrealizable")
                val partial = walk.request()
                walk.service.realize(partial, pair).combatPlan shouldBe mapOf(bears to brute, giant to brute)
                walk.supply(bears to brute, giant to brute) shouldBe listOf("block", "submit_blockers")
                walk.committed() shouldBe mapOf(bears to brute, giant to brute)
                val req = walk.request().declareBlockersReq
                val index = req.blockersList.indexOfFirst { it.blockerInstanceId == bears }
                val forced =
                    walk
                        .request()
                        .toBuilder()
                        .setDeclareBlockersReq(
                            req.toBuilder().setBlockers(index, req.getBlockers(index).toBuilder().setMustBlock(true)),
                        ).build()
                walk.service.realize(forced, SuppliedDecision("block")).combatPlan shouldBe mapOf(bears to brute)
                walk.service.realize(walk.request(), SuppliedDecision("submit_blockers")).combatPlan shouldBe null
                walk.service.realize(walk.request(), SuppliedDecision("block")).combatPlan shouldBe emptyMap<Int, Int>()
                walk.supply() shouldBe listOf("unblock", "unblock", "block")
                walk.committed() shouldBe emptyMap()
            }
        }

        session(
            "a supplied block by a creature that can't block alone is replaced or taken back",
            puzzle = board("Mogg Flunkies;Hill Giant", "Colossal Dreadmaw"),
            aiScript = attackWith("Colossal Dreadmaw"),
        ) {
            val walk = BlockWalk(this)
            val dreadmaw = ai.battlefield.iid("Colossal Dreadmaw")
            val flunkies = human.battlefield.iid("Mogg Flunkies")
            val giant = human.battlefield.iid("Hill Giant")
            assertSoftly {
                walk.supply(flunkies to dreadmaw) shouldBe listOf("block", "unrealizable")
                walk.supply() shouldBe listOf("unblock", "block")
                walk.supply(flunkies to dreadmaw)
                walk.supply(giant to dreadmaw) shouldBe listOf("unblock", "block", "submit_blockers")
                walk.committed() shouldBe mapOf(giant to dreadmaw)
            }
        }

        session(
            "Forge AI can choose to take damage and keep its creature",
            puzzle = board("Grizzly Bears", "Craw Wurm"),
            aiScript = attackWith("Craw Wurm"),
        ) {
            val walk = BlockWalk(this)
            val advice = walk.service.propose(walk.request())
            advice.combatPlan shouldBe emptyMap<Int, Int>()
            advice.decisionSource shouldBe "ForgeAi"
        }

        session(
            "an advised block never breaks a restriction, and one already declared is taken back",
            puzzle = board("Okk", "Raging Goblin"),
            aiScript = attackWith("Raging Goblin"),
        ) {
            val walk = BlockWalk(this)
            val goblin = ai.battlefield.iid("Raging Goblin")
            val okk = human.battlefield.iid("Okk")
            assertSoftly {
                val advice = walk.service.propose(walk.request())
                advice.combatPlan shouldBe emptyMap<Int, Int>()
                advice.decisionSource shouldBe "Default"
                walk.intents(walk.service::propose) shouldBe listOf("block")
                walk.committed() shouldNotContainKey okk
                toggleBlockers(mapOf(okk to goblin))
                walk.intents(walk.service::propose) shouldBe listOf("unblock", "block")
                walk.committed() shouldBe emptyMap()
            }
        }

        session(
            "a declared lone block on a menace attacker is taken back when the AI plans none",
            puzzle = board("Grizzly Bears", "Boggart Brute"),
            aiScript = attackWith("Boggart Brute"),
        ) {
            val walk = BlockWalk(this)
            toggleBlockers(mapOf(human.battlefield.iid("Grizzly Bears") to ai.battlefield.iid("Boggart Brute")))
            walk.intents(walk.service::propose) shouldBe listOf("unblock", "block")
            walk.committed() shouldBe emptyMap()
        }

        session(
            "a supplied plan moves a declared creature to another attacker",
            puzzle = board("Mogg Flunkies;Hill Giant", "Colossal Dreadmaw;Craw Wurm"),
            aiScript = attackWith("Colossal Dreadmaw", "Craw Wurm"),
        ) {
            val walk = BlockWalk(this)
            val dreadmaw = ai.battlefield.iid("Colossal Dreadmaw")
            val wurm = ai.battlefield.iid("Craw Wurm")
            val flunkies = human.battlefield.iid("Mogg Flunkies")
            val giant = human.battlefield.iid("Hill Giant")
            assertSoftly {
                walk.supply(giant to dreadmaw) shouldBe listOf("block", "submit_blockers")
                walk.supply(giant to wurm, flunkies to dreadmaw) shouldBe listOf("unblock", "block", "submit_blockers")
                walk.committed() shouldBe mapOf(giant to wurm, flunkies to dreadmaw)

                toggleBlockers(mapOf(giant to wurm))
                deselectBlocker(giant)
                walk.intents(walk.service::propose).first() shouldBe "unblock"
            }
        }
    })
