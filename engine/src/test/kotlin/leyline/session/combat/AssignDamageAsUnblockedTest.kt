package leyline.session.combat

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import leyline.game.mapping.PromptIds
import leyline.testkit.MatchFlowHarness
import leyline.testkit.ScriptedAction
import leyline.testkit.SessionTest
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage

private const val PUZZLE = "data/puzzles/assign-damage-as-unblocked.pzl"

private val DOUBLE_BLOCK =
    listOf(
        ScriptedAction.Block(mapOf("Grizzly Bears" to "Thorn Elemental", "Runeclaw Bear" to "Thorn Elemental")),
        ScriptedAction.PassPriority,
    )

// Siege Behemoth lets each attacker assign as though unblocked; Butcher Orgg also has the divide keyword.
private val ORGG_PUZZLE =
    """
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20
    humanbattlefield=Butcher Orgg;Siege Behemoth
    humanlibrary=Mountain;Mountain;Mountain
    aibattlefield=Grizzly Bears
    ailibrary=Forest;Forest;Forest
    """.trimIndent()

private val ORGG_BLOCK = listOf(ScriptedAction.Block(mapOf("Grizzly Bears" to "Butcher Orgg")), ScriptedAction.PassPriority)

/**
 * "You may have it assign its combat damage as though it weren't blocked" asks the attacking
 * player once the attacker is blocked, before any division among its blockers. Yes deals all of
 * the damage to the defending player; no, or an automated answer, divides it among the blockers.
 */
class AssignDamageAsUnblockedTest :
    SessionTest({

        /** Attacks with Thorn Elemental and returns the optional request Forge asks once it is blocked. */
        fun MatchFlowHarness.attackUntilAsked(): GREToClientMessage {
            val thorn = human.battlefield.iid("Thorn Elemental")
            passUntil(maxPasses = 5) { allMessages.any { it.hasDeclareAttackersReq() } }.shouldBeTrue()
            holdNextOptionalAction()
            declareAttackers(listOf(thorn))
            passUntil(maxPasses = 6) { allMessages.any { it.hasOptionalActionMessage() } }.shouldBeTrue()
            val request = allMessages.last { it.hasOptionalActionMessage() }
            assertSoftly {
                request.optionalActionMessage.sourceId shouldBe thorn
                request.prompt.promptId shouldBe PromptIds.OPTIONAL_ACTION
                allMessages.none { it.hasAssignDamageReq() }.shouldBeTrue()
            }
            return request
        }

        /** Answers the division Leyline proposes, lethal damage to each blocker in order, and finishes combat. */
        fun MatchFlowHarness.acceptProposedDivision() {
            passUntil(maxPasses = 4) { allMessages.any { it.hasAssignDamageReq() } }.shouldBeTrue()
            val assigner =
                allMessages
                    .last { it.hasAssignDamageReq() }
                    .assignDamageReq.damageAssignersList
                    .single()
            assigner.totalDamage shouldBe 7
            assignDamage(listOf(assigner.instanceId to assigner.assignmentsList.map { it.instanceId to it.assignedDamage }))
            passThroughCombat()
        }

        session("yes deals the blocked attacker's damage to the defending player", puzzleFile = PUZZLE, aiScript = DOUBLE_BLOCK) {
            attackUntilAsked()
            respondToOptionalAction(accept = true)
            passThroughCombat()
            assertSoftly {
                ai.life shouldBe 13
                ai.battlefield.card("Grizzly Bears").damage shouldBe 0
                ai.battlefield.card("Runeclaw Bear").damage shouldBe 0
                allMessages.none { it.hasAssignDamageReq() }.shouldBeTrue()
            }
        }

        session("no divides the damage among the blockers", puzzleFile = PUZZLE, aiScript = DOUBLE_BLOCK) {
            attackUntilAsked()
            respondToOptionalAction(accept = false)
            acceptProposedDivision()
            assertSoftly {
                ai.life shouldBe 20
                ai.graveyard.card("Grizzly Bears").shouldNotBeNull()
                ai.graveyard.card("Runeclaw Bear").shouldNotBeNull()
            }
        }

        /** Attacks with Butcher Orgg and Siege Behemoth and returns the Orgg once its blocker makes Forge ask. */
        fun MatchFlowHarness.attackWithOrggUntilAsked(): Int {
            val orgg = human.battlefield.iid("Butcher Orgg")
            passUntil(maxPasses = 5) { allMessages.any { it.hasDeclareAttackersReq() } }.shouldBeTrue()
            holdNextOptionalAction()
            declareAttackers(listOf(orgg, human.battlefield.iid("Siege Behemoth")))
            passUntil(maxPasses = 6) { allMessages.any { it.hasOptionalActionMessage() } }.shouldBeTrue()
            allMessages.last { it.hasOptionalActionMessage() }.optionalActionMessage.sourceId shouldBe orgg
            return orgg
        }

        session(
            "a blocked attacker with the divide keyword is still asked to assign as though unblocked",
            puzzle = ORGG_PUZZLE,
            aiScript = ORGG_BLOCK,
        ) {
            attackWithOrggUntilAsked()
            respondToOptionalAction(accept = true)
            passThroughCombat()
            assertSoftly {
                ai.life shouldBe 7
                ai.battlefield.card("Grizzly Bears").damage shouldBe 0
            }
        }

        session(
            "declining as though unblocked declines the divide question without asking",
            puzzle = ORGG_PUZZLE,
            aiScript = ORGG_BLOCK,
        ) {
            attackWithOrggUntilAsked()
            respondToOptionalAction(accept = false)
            passThroughCombat()
            assertSoftly {
                allMessages.count { it.hasOptionalActionMessage() } shouldBe 1
                ai.life shouldBe 13
                ai.graveyard.card("Grizzly Bears").shouldNotBeNull()
            }
        }

        session("an automated answer declines", puzzleFile = PUZZLE, aiScript = DOUBLE_BLOCK) {
            val thorn = human.battlefield.iid("Thorn Elemental")
            passUntil(maxPasses = 5) { allMessages.any { it.hasDeclareAttackersReq() } }.shouldBeTrue()
            declareAttackers(listOf(thorn))
            acceptProposedDivision()
            assertSoftly {
                allMessages.single { it.hasOptionalActionMessage() }.optionalActionMessage.sourceId shouldBe thorn
                ai.life shouldBe 20
                ai.graveyard.card("Grizzly Bears").shouldNotBeNull()
            }
        }
    })
