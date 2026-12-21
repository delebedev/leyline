package leyline.session.combat

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import leyline.bridge.types.SeatId
import leyline.copilot.ForgeAiPolicy
import leyline.copilot.PromptDecisionAdvisor
import leyline.copilot.PromptDecisionResult
import leyline.copilot.SimDecision
import leyline.game.mapping.PromptIds
import leyline.testkit.MatchFlowHarness
import leyline.testkit.ScriptedAction
import leyline.testkit.SessionTest
import wotc.mtgo.gre.external.messaging.Messages.DamageAssigner

private const val AI_SEAT = 2

private val ORGG_PUZZLE =
    """
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20
    humanbattlefield=Butcher Orgg
    humanlibrary=Mountain;Mountain;Mountain
    aibattlefield=Grizzly Bears;Llanowar Elves
    ailibrary=Forest;Forest;Forest
    """.trimIndent()

private val GIANT_PUZZLE =
    """
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20
    humanbattlefield=Cunning Giant
    humanlibrary=Mountain;Mountain;Mountain
    aibattlefield=Grizzly Bears;Llanowar Elves
    ailibrary=Forest;Forest;Forest
    """.trimIndent()

// Centaur Courser attacks into a blocking Butcher Orgg: Orgg's controller is the defending player.
private val ORGG_BLOCKS_PUZZLE =
    """
    ActivePlayer=AI
    ActivePhase=Main1
    HumanLife=20
    AILife=20
    humanbattlefield=Butcher Orgg;Llanowar Elves
    humanlibrary=Mountain;Mountain;Mountain
    aibattlefield=Centaur Courser
    ailibrary=Forest;Forest;Forest
    """.trimIndent()

// Benalish Hero has banding, so Butcher Orgg and Hero form a band: the attacking player assigns Orgg's damage.
// On the next turn Turn to Frog takes Orgg's ability, so no divide question precedes its damage
// into Grizzly Bears and Llanowar Elves.
private val ORGG_BLOCKS_WITH_BAND_PUZZLE =
    """
    [metadata]
    Name:Orgg blocks beside a band
    Goal:Survive
    Turns:4
    Difficulty:Tutorial
    Description:Butcher Orgg blocks beside Benalish Hero, then attacks.
    [state]
    ActivePlayer=AI
    ActivePhase=Main1
    HumanLife=20
    AILife=20
    humanbattlefield=Butcher Orgg;Benalish Hero;Island;Island
    humanhand=Turn to Frog
    humanlibrary=Mountain;Mountain;Mountain
    aibattlefield=Centaur Courser;Grizzly Bears;Llanowar Elves
    ailibrary=Forest;Forest;Forest
    """.trimIndent()

private val BEARS_BLOCK_ORGG = listOf(ScriptedAction.Block(mapOf("Grizzly Bears" to "Butcher Orgg")), ScriptedAction.PassPriority)
private val NO_BLOCKS = listOf(ScriptedAction.DeclareNoBlockers, ScriptedAction.PassPriority)
private val COURSER_ATTACKS = listOf(ScriptedAction.Attack(listOf("Centaur Courser")), ScriptedAction.PassPriority)

/**
 * Butcher Orgg's "divided as you choose among defending player and/or any number of creatures they
 * control" and Cunning Giant's "if unblocked, you may have it assign its combat damage to a creature
 * defending player controls" ask as an optional action with no prompt of their own. Yes is followed by
 * the division (every creature slot without a lethal order, a slot for the defending player without
 * trample) or the creature choice; no keeps the ordinary assignment.
 */
class AlternativeDamageAssignmentTest :
    SessionTest({

        /** Attacks with [attacker] and answers the optional question it asks with [accept]. */
        fun MatchFlowHarness.attackAndAnswer(
            attacker: Int,
            accept: Boolean,
        ) {
            passUntil(maxPasses = 5) { allMessages.any { it.hasDeclareAttackersReq() } }.shouldBeTrue()
            holdNextOptionalAction()
            declareAttackers(listOf(attacker))
            passUntil(maxPasses = 6) { allMessages.any { it.hasOptionalActionMessage() } }.shouldBeTrue()
            val question = allMessages.last { it.hasOptionalActionMessage() }
            question.optionalActionMessage.sourceId shouldBe attacker
            question.hasPrompt() shouldBe false
            respondToOptionalAction(accept)
        }

        /** Blocks Centaur Courser with Butcher Orgg and waits for Orgg's divide question. */
        fun MatchFlowHarness.blockWithOrgg() {
            passUntil(maxPasses = 8) { allMessages.any { it.hasDeclareBlockersReq() } }.shouldBeTrue()
            holdNextOptionalAction()
            declareBlockers(mapOf(human.battlefield.iid("Butcher Orgg") to ai.battlefield.iid("Centaur Courser")))
            passUntil(maxPasses = 6) { allMessages.any { it.hasOptionalActionMessage() } }.shouldBeTrue()
        }

        fun MatchFlowHarness.lastDamageRequest(): DamageAssigner =
            allMessages
                .last { it.hasAssignDamageReq() }
                .assignDamageReq.damageAssignersList
                .single()

        session(
            "Butcher Orgg divides its damage among the defending player and their creatures",
            puzzle = ORGG_PUZZLE,
            aiScript = BEARS_BLOCK_ORGG,
        ) {
            val orgg = human.battlefield.iid("Butcher Orgg")
            val bears = ai.battlefield.iid("Grizzly Bears")
            val elves = ai.battlefield.iid("Llanowar Elves")
            attackAndAnswer(orgg, accept = true)
            passUntil(maxPasses = 6) { allMessages.any { it.hasAssignDamageReq() } }.shouldBeTrue()
            val assigner = lastDamageRequest()
            // protocol: AssignDamageReq.divide-as-chosen
            assertSoftly {
                assigner.instanceId shouldBe orgg
                assigner.totalDamage shouldBe 6
                assigner.canIgnoreBlockers shouldBe false
                assigner.decisionPrompt.promptId shouldBe PromptIds.ASSIGN_DAMAGE
                assigner.assignmentsList.map { it.instanceId } shouldContainExactly listOf(bears, elves, AI_SEAT)
                assigner.assignmentsList.map { it.minDamage } shouldContainExactly listOf(0, 0, 0)
                assigner.assignmentsList.last().maxDamage shouldBe 6
                assigner.assignmentsList.last().assignedDamage shouldBe 6
            }
            assignDamage(listOf(orgg to listOf(bears to 1, elves to 1, AI_SEAT to 4)))
            passThroughCombat()
            assertSoftly {
                ai.life shouldBe 16
                ai.battlefield.card("Grizzly Bears").shouldNotBeNull()
                ai.graveyard.card("Llanowar Elves").shouldNotBeNull()
            }
        }

        session(
            "declining to divide keeps Butcher Orgg's damage on its blocker",
            puzzle = ORGG_PUZZLE,
            aiScript = BEARS_BLOCK_ORGG,
        ) {
            attackAndAnswer(human.battlefield.iid("Butcher Orgg"), accept = false)
            passThroughCombat()
            assertSoftly {
                allMessages.none { it.hasAssignDamageReq() }.shouldBeTrue()
                ai.life shouldBe 20
                ai.graveyard.card("Grizzly Bears").shouldNotBeNull()
                ai.battlefield.card("Llanowar Elves").damage shouldBe 0
            }
        }

        session(
            "unblocked Cunning Giant assigns its damage to the chosen creature",
            puzzle = GIANT_PUZZLE,
            aiScript = NO_BLOCKS,
        ) {
            val bears = ai.battlefield.iid("Grizzly Bears")
            val elves = ai.battlefield.iid("Llanowar Elves")
            attackAndAnswer(human.battlefield.iid("Cunning Giant"), accept = true)
            passUntil(maxPasses = 6) { allMessages.any { it.hasSelectNReq() } }.shouldBeTrue()
            allMessages.last { it.hasSelectNReq() }.selectNReq.idsList shouldContainExactly listOf(bears, elves)
            respondToSelectN(listOf(bears))
            passThroughCombat()
            assertSoftly {
                ai.life shouldBe 20
                ai.graveyard.card("Grizzly Bears").shouldNotBeNull()
                ai.battlefield.card("Llanowar Elves").shouldNotBeNull()
            }
        }

        session(
            "declining keeps unblocked Cunning Giant's damage on the defending player",
            puzzle = GIANT_PUZZLE,
            aiScript = NO_BLOCKS,
        ) {
            attackAndAnswer(human.battlefield.iid("Cunning Giant"), accept = false)
            passThroughCombat()
            assertSoftly {
                allMessages.none { it.hasSelectNReq() }.shouldBeTrue()
                ai.life shouldBe 16
                ai.battlefield.card("Grizzly Bears").shouldNotBeNull()
            }
        }

        session(
            "a blocking Butcher Orgg divides among its own controller and their creatures",
            puzzle = ORGG_BLOCKS_PUZZLE,
            aiScript = COURSER_ATTACKS,
        ) {
            val orgg = human.battlefield.iid("Butcher Orgg")
            val elves = human.battlefield.iid("Llanowar Elves")
            val ownSeat = 1
            blockWithOrgg()
            respondToOptionalAction(true)
            passUntil(maxPasses = 6) { allMessages.any { it.hasAssignDamageReq() } }.shouldBeTrue()
            val assigner = lastDamageRequest()
            assertSoftly {
                assigner.instanceId shouldBe orgg
                assigner.assignmentsList.map { it.instanceId } shouldContainExactly listOf(orgg, elves, ownSeat)
                // None proposed to the asker's own seat: lethal damage to each creature in order. Orgg's
                // lethal counts the 3 Centaur Courser has already assigned to it.
                assigner.assignmentsList.map { it.assignedDamage } shouldContainExactly listOf(3, 3, 0)
            }
            assignDamage(listOf(orgg to listOf(orgg to 0, elves to 0, ownSeat to 6)))
            passThroughCombat()
            assertSoftly {
                human.life shouldBe 14
                ai.battlefield.card("Centaur Courser").damage shouldBe 0
            }
        }

        session(
            "a blocking Butcher Orgg's division without damage to its own controller",
            puzzle = ORGG_BLOCKS_PUZZLE,
            aiScript = COURSER_ATTACKS,
        ) {
            val orgg = human.battlefield.iid("Butcher Orgg")
            val elves = human.battlefield.iid("Llanowar Elves")
            blockWithOrgg()
            respondToOptionalAction(true)
            passUntil(maxPasses = 6) { allMessages.any { it.hasAssignDamageReq() } }.shouldBeTrue()
            assignDamage(listOf(orgg to listOf(orgg to 0, elves to 6, 1 to 0)))
            passThroughCombat()
            assertSoftly {
                human.life shouldBe 20
                human.graveyard.card("Llanowar Elves").shouldNotBeNull()
                human.battlefield.card("Butcher Orgg").shouldNotBeNull()
            }
        }

        session(
            "a blocking Butcher Orgg's division among a band is assigned by the attacking player",
            puzzle = ORGG_BLOCKS_WITH_BAND_PUZZLE,
            aiScript =
                COURSER_ATTACKS +
                    ScriptedAction.Block(mapOf("Grizzly Bears" to "Butcher Orgg", "Llanowar Elves" to "Butcher Orgg")),
        ) {
            val orgg = human.battlefield.iid("Butcher Orgg")
            blockWithOrgg()
            respondToOptionalAction(true)
            passThroughCombat()
            // protocol: AssignDamageReq.divide-as-chosen
            assertSoftly {
                // The attacking player's split of Orgg's 6 damage reaches the band: combat damage was dealt.
                human.graveyard.card("Benalish Hero").shouldNotBeNull()
                allMessages.none { it.hasAssignDamageReq() }.shouldBeTrue()
                ai.battlefield.card("Centaur Courser").damage shouldBe 0
            }
            // On the next turn Orgg loses its ability and attacks into two blockers: with no new question,
            // the earlier yes must not turn this request into a division with a player slot.
            passUntil { !isAiTurn() && phase() == "MAIN1" }.shouldBeTrue()
            castSpellUntilSelectTargetsReq("Turn to Frog")
            selectTargets(listOf(orgg))
            passUntilResolved()
            val attack = messageSnapshot()
            passUntil { messagesSince(attack).any { it.hasDeclareAttackersReq() } }.shouldBeTrue()
            declareAttackers(listOf(orgg))
            passUntil(maxPasses = 6) { allMessages.any { it.hasAssignDamageReq() } }.shouldBeTrue()
            assertSoftly {
                allMessages.count { it.hasOptionalActionMessage() } shouldBe 1
                lastDamageRequest().assignmentsList.map { it.instanceId } shouldContainExactly
                    listOf(ai.battlefield.iid("Grizzly Bears"), ai.battlefield.iid("Llanowar Elves"))
            }
        }

        session(
            "an automated answer declines a blocking Butcher Orgg's divide question",
            puzzle = ORGG_BLOCKS_PUZZLE,
            aiScript = COURSER_ATTACKS,
        ) {
            blockWithOrgg()
            val advisor = PromptDecisionAdvisor(ForgeAiPolicy({ bridge }, SeatId(1)))
            val answer = advisor.decide(allMessages.last { it.hasOptionalActionMessage() })
            (answer as PromptDecisionResult.Chosen).decision shouldBe SimDecision.OptionalAction(accept = false)
            respondToOptionalAction(false)
            passThroughCombat()
            assertSoftly {
                human.life shouldBe 20
                ai.graveyard.card("Centaur Courser").shouldNotBeNull()
            }
        }

        session(
            "an automated answer declines an unblocked Cunning Giant's question",
            puzzle = GIANT_PUZZLE,
            aiScript = NO_BLOCKS,
        ) {
            passUntil(maxPasses = 5) { allMessages.any { it.hasDeclareAttackersReq() } }.shouldBeTrue()
            holdNextOptionalAction()
            declareAttackers(listOf(human.battlefield.iid("Cunning Giant")))
            passUntil(maxPasses = 6) { allMessages.any { it.hasOptionalActionMessage() } }.shouldBeTrue()
            val advisor = PromptDecisionAdvisor(ForgeAiPolicy({ bridge }, SeatId(1)))
            val answer = advisor.decide(allMessages.last { it.hasOptionalActionMessage() })
            (answer as PromptDecisionResult.Chosen).decision shouldBe SimDecision.OptionalAction(accept = false)
            respondToOptionalAction(false)
            passThroughCombat()
            assertSoftly {
                ai.life shouldBe 16
                ai.battlefield.card("Grizzly Bears").shouldNotBeNull()
            }
        }
    })
