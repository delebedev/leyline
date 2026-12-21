package leyline.session.combat

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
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
            passUntil(maxPasses = 8) { allMessages.any { it.hasDeclareBlockersReq() } }.shouldBeTrue()
            val orgg = human.battlefield.iid("Butcher Orgg")
            val elves = human.battlefield.iid("Llanowar Elves")
            val ownSeat = 1
            holdNextOptionalAction()
            declareBlockers(mapOf(orgg to ai.battlefield.iid("Centaur Courser")))
            passUntil(maxPasses = 6) { allMessages.any { it.hasOptionalActionMessage() } }.shouldBeTrue()
            respondToOptionalAction(true)
            passUntil(maxPasses = 6) { allMessages.any { it.hasAssignDamageReq() } }.shouldBeTrue()
            val assigner = lastDamageRequest()
            assertSoftly {
                assigner.instanceId shouldBe orgg
                assigner.assignmentsList.map { it.instanceId } shouldContainExactly listOf(orgg, elves, ownSeat)
            }
            assignDamage(listOf(orgg to listOf(orgg to 0, elves to 0, ownSeat to 6)))
            passThroughCombat()
            assertSoftly {
                human.life shouldBe 14
                ai.battlefield.card("Centaur Courser").damage shouldBe 0
            }
        }
    })
