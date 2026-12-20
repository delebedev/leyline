package leyline.session.combat

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import leyline.copilot.DefaultDecisions
import leyline.copilot.SimDecision
import leyline.game.mapping.PromptIds
import leyline.testkit.MatchFlowHarness
import leyline.testkit.ScriptedAction
import leyline.testkit.SessionTest
import wotc.mtgo.gre.external.messaging.Messages.DamageAssigner

private const val AI_SEAT = 2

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
 * player once the attacker is blocked, as its damage request: all of the damage on the defending
 * player accepts; a division among the blockers, or an automated answer, declines and is the
 * division Forge asks for next, so no second request follows.
 */
class AssignDamageAsUnblockedTest :
    SessionTest({

        /** Attacks with [attackers] and returns [asked]'s damage request, which offers to ignore its blockers. */
        fun MatchFlowHarness.attackUntilAsked(
            attackers: List<Int>,
            asked: Int,
        ): DamageAssigner {
            passUntil(maxPasses = 5) { allMessages.any { it.hasDeclareAttackersReq() } }.shouldBeTrue()
            declareAttackers(attackers)
            passUntil(maxPasses = 6) { allMessages.any { it.hasAssignDamageReq() } }.shouldBeTrue()
            val assigner =
                allMessages
                    .last { it.hasAssignDamageReq() }
                    .assignDamageReq.damageAssignersList
                    .single()
            // protocol: AssignDamageReq.ignore-blockers
            val defenderSlot = assigner.assignmentsList.last()
            assertSoftly {
                assigner.instanceId shouldBe asked
                assigner.canIgnoreBlockers.shouldBeTrue()
                assigner.decisionPrompt.promptId shouldBe PromptIds.ASSIGN_DAMAGE_IGNORE_BLOCKERS
                assigner.decisionPrompt.parametersList
                    .single()
                    .numberValue shouldBe asked
                defenderSlot.instanceId shouldBe AI_SEAT
                defenderSlot.maxDamage shouldBe assigner.totalDamage
                defenderSlot.assignedDamage shouldBe 0
                allMessages.none { it.hasOptionalActionMessage() }.shouldBeTrue()
            }
            return assigner
        }

        /** Answers [assigner]: all of its damage to the defending player, or the division Leyline proposes. */
        fun MatchFlowHarness.answer(
            assigner: DamageAssigner,
            ignoreBlockers: Boolean,
        ) {
            val last = assigner.assignmentsCount - 1
            assignDamage(
                listOf(
                    assigner.instanceId to
                        assigner.assignmentsList.mapIndexed { index, slot ->
                            slot.instanceId to
                                when {
                                    !ignoreBlockers -> slot.assignedDamage
                                    index == last -> assigner.totalDamage
                                    else -> 0
                                }
                        },
                ),
            )
            passThroughCombat()
        }

        session("all of the damage on the defending player assigns it as though unblocked", puzzleFile = PUZZLE, aiScript = DOUBLE_BLOCK) {
            val thorn = human.battlefield.iid("Thorn Elemental")
            answer(attackUntilAsked(listOf(thorn), thorn), ignoreBlockers = true)
            assertSoftly {
                ai.life shouldBe 13
                ai.battlefield.card("Grizzly Bears").damage shouldBe 0
                ai.battlefield.card("Runeclaw Bear").damage shouldBe 0
                allMessages.count { it.hasAssignDamageReq() } shouldBe 1
            }
        }

        session("a division among the blockers declines and is the division, asked once", puzzleFile = PUZZLE, aiScript = DOUBLE_BLOCK) {
            val thorn = human.battlefield.iid("Thorn Elemental")
            val assigner = attackUntilAsked(listOf(thorn), thorn)
            assigner.totalDamage shouldBe 7
            answer(assigner, ignoreBlockers = false)
            assertSoftly {
                allMessages.count { it.hasAssignDamageReq() } shouldBe 1
                ai.life shouldBe 20
                ai.graveyard.card("Grizzly Bears").shouldNotBeNull()
                ai.graveyard.card("Runeclaw Bear").shouldNotBeNull()
            }
        }

        session(
            "a blocked attacker with the divide keyword is still asked to assign as though unblocked",
            puzzle = ORGG_PUZZLE,
            aiScript = ORGG_BLOCK,
        ) {
            val orgg = human.battlefield.iid("Butcher Orgg")
            answer(attackUntilAsked(listOf(orgg, human.battlefield.iid("Siege Behemoth")), orgg), ignoreBlockers = true)
            assertSoftly {
                ai.life shouldBe 7
                ai.battlefield.card("Grizzly Bears").damage shouldBe 0
            }
        }

        session(
            "declining as though unblocked with a lone blocker deals it all and declines the divide question without asking",
            puzzle = ORGG_PUZZLE,
            aiScript = ORGG_BLOCK,
        ) {
            val orgg = human.battlefield.iid("Butcher Orgg")
            answer(attackUntilAsked(listOf(orgg, human.battlefield.iid("Siege Behemoth")), orgg), ignoreBlockers = false)
            assertSoftly {
                allMessages.count { it.hasAssignDamageReq() } shouldBe 1
                allMessages.none { it.hasOptionalActionMessage() }.shouldBeTrue()
                ai.life shouldBe 13
                ai.graveyard.card("Grizzly Bears").shouldNotBeNull()
            }
        }

        session("the automated answer declines", puzzleFile = PUZZLE, aiScript = DOUBLE_BLOCK) {
            val thorn = human.battlefield.iid("Thorn Elemental")
            val request = attackUntilAsked(listOf(thorn), thorn)
            val automated = DefaultDecisions.assignDamage(allMessages.last { it.hasAssignDamageReq() }) as SimDecision.AssignDamage
            assignDamage(
                automated.assigners.map { assigner ->
                    assigner.instanceId to assigner.assignments.map { it.instanceId to it.assignedDamage }
                },
            )
            passThroughCombat()
            assertSoftly {
                request.assignmentsList.last().assignedDamage shouldBe 0
                ai.life shouldBe 20
                ai.graveyard.card("Grizzly Bears").shouldNotBeNull()
                ai.graveyard.card("Runeclaw Bear").shouldNotBeNull()
            }
        }

        session("a split between the blockers and the defending player is refused", puzzleFile = PUZZLE, aiScript = DOUBLE_BLOCK) {
            val thorn = human.battlefield.iid("Thorn Elemental")
            val assigner = attackUntilAsked(listOf(thorn), thorn)
            val (bears, runeclaw, player) = assigner.assignmentsList.map { it.instanceId }
            val before = allMessages.count { it.hasAssignDamageReq() }
            assignDamage(listOf(thorn to listOf(bears to 2, runeclaw to 2, player to 3)))
            allMessages.count { it.hasAssignDamageReq() } shouldBe before + 1
            answer(assigner, ignoreBlockers = false)
            ai.life shouldBe 20
        }
    })
