package leyline.session.combat

import forge.game.phase.PhaseType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import leyline.copilot.DefaultDecisions
import leyline.copilot.SimDecision
import leyline.game.mapping.PromptIds
import leyline.testkit.MatchFlowHarness
import leyline.testkit.ScriptedAction
import leyline.testkit.SessionTest
import leyline.testkit.clientMessage
import leyline.tooling.headless.planeswalkerDamageRecipient
import wotc.mtgo.gre.external.messaging.Messages.AssignDamageResp
import wotc.mtgo.gre.external.messaging.Messages.ClientMessageType
import wotc.mtgo.gre.external.messaging.Messages.DamageAssigner
import wotc.mtgo.gre.external.messaging.Messages.DamageAssignment
import wotc.mtgo.gre.external.messaging.Messages.DamageRecType
import wotc.mtgo.gre.external.messaging.Messages.DamageRecipient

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

// Grizzly Bears blocks Thorn Elemental, then Thorn's controller Shocks it before damage.
private val SHOCKED_BLOCKER_PUZZLE =
    """
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20
    humanhand=Shock
    humanbattlefield=Mountain;Thorn Elemental
    humanlibrary=Forest;Forest;Forest
    aibattlefield=Grizzly Bears
    ailibrary=Forest;Forest;Forest
    """.trimIndent()

private val GHALTA_BLOCKS_THORN =
    listOf(ScriptedAction.Block(mapOf("Ghalta, Primal Hunger" to "Thorn Elemental")), ScriptedAction.PassPriority)

private val BEARS_BLOCK_THORN = listOf(ScriptedAction.Block(mapOf("Grizzly Bears" to "Thorn Elemental")), ScriptedAction.PassPriority)

// Thrasta tramples over planeswalkers; Siege Behemoth, attacking the player, lets it assign as though unblocked.
private val PLANESWALKER_PUZZLE =
    """
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20
    humanbattlefield=Thrasta, Tempest's Roar;Siege Behemoth
    humanlibrary=Forest;Forest;Forest
    aibattlefield=Grizzly Bears;Liliana of the Veil|Counters:LOYALTY=3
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

        /** Attacks with Thorn Elemental, Shocks its lone blocker and returns the request that follows. */
        fun MatchFlowHarness.askAfterBlockerShocked(): DamageAssigner {
            val thorn = human.battlefield.iid("Thorn Elemental")
            passUntil(maxPasses = 5) { allMessages.any { it.hasDeclareAttackersReq() } }.shouldBeTrue()
            declareAttackers(listOf(thorn))
            passUntil(maxPasses = 6) { game().phaseHandler.phase == PhaseType.COMBAT_DECLARE_BLOCKERS }.shouldBeTrue()
            castSpellByName("Shock").shouldBeTrue()
            selectTargets(listOf(ai.battlefield.iid("Grizzly Bears")))
            passUntil(maxPasses = 6) { allMessages.any { it.hasAssignDamageReq() } }.shouldBeTrue()
            val assigner =
                allMessages
                    .last { it.hasAssignDamageReq() }
                    .assignDamageReq.damageAssignersList
                    .single()
            // protocol: AssignDamageReq.ignore-blockers-slot
            assertSoftly {
                ai.graveyard.card("Grizzly Bears").shouldNotBeNull()
                assigner.instanceId shouldBe thorn
                assigner.canIgnoreBlockers.shouldBeTrue()
                assigner.assignmentsList.map { Triple(it.instanceId, it.maxDamage, it.assignedDamage) } shouldBe
                    listOf(Triple(AI_SEAT, 7, 0))
            }
            return assigner
        }

        session(
            "with its blockers gone, assigning as though unblocked deals all of the damage",
            puzzle = SHOCKED_BLOCKER_PUZZLE,
            aiScript = BEARS_BLOCK_THORN,
        ) {
            val assigner = askAfterBlockerShocked()
            assignDamage(listOf(assigner.instanceId to listOf(AI_SEAT to 7)))
            passThroughCombat()
            ai.life shouldBe 13
        }

        session(
            "with its blockers gone, the automated answer declines and deals no damage",
            puzzle = SHOCKED_BLOCKER_PUZZLE,
            aiScript = BEARS_BLOCK_THORN,
        ) {
            askAfterBlockerShocked()
            val automated = DefaultDecisions.assignDamage(allMessages.last { it.hasAssignDamageReq() }) as SimDecision.AssignDamage
            assignDamage(automated.assigners.map { it.instanceId to it.assignments.map { slot -> slot.instanceId to slot.assignedDamage } })
            passThroughCombat()
            assertSoftly {
                ai.life shouldBe 20
                allMessages.count { it.hasAssignDamageReq() } shouldBe 1
            }
        }

        session(
            "declined with trample over planeswalkers, the excess stays on the attacked planeswalker",
            puzzle = PLANESWALKER_PUZZLE,
            aiScript = listOf(ScriptedAction.Block(mapOf("Grizzly Bears" to "Thrasta, Tempest's Roar")), ScriptedAction.PassPriority),
        ) {
            val thrasta = human.battlefield.iid("Thrasta, Tempest's Roar")
            val liliana = ai.battlefield.iid("Liliana of the Veil")
            passUntil(maxPasses = 5) { allMessages.any { it.hasDeclareAttackersReq() } }.shouldBeTrue()
            val behemoth = human.battlefield.iid("Siege Behemoth")
            declareAttackers(
                listOf(thrasta, behemoth),
                mapOf(
                    thrasta to planeswalkerDamageRecipient(liliana),
                    behemoth to
                        DamageRecipient
                            .newBuilder()
                            .setType(DamageRecType.Player_a0e5)
                            .setPlayerSystemSeatId(AI_SEAT)
                            .build(),
                ),
            )
            passUntil(maxPasses = 6) { allMessages.any { it.hasAssignDamageReq() } }.shouldBeTrue()
            val assigner =
                allMessages
                    .last { it.hasAssignDamageReq() }
                    .assignDamageReq.damageAssignersList
                    .single()
            // protocol: AssignDamageReq.ignore-blockers-slot
            assigner.assignmentsList.map { it.instanceId to it.maxDamage }.last() shouldBe (liliana to assigner.totalDamage)
            // Lethal to the Bears, the excess to Liliana.
            answer(assigner, ignoreBlockers = false)
            assertSoftly {
                allMessages.count { it.hasAssignDamageReq() } shouldBe 1
                ai.graveyard.card("Grizzly Bears").shouldNotBeNull()
                ai.graveyard.card("Liliana of the Veil").shouldNotBeNull()
                // Siege Behemoth's 7 only; none of Thrasta's damage reaches the player.
                ai.life shouldBe 13
            }
        }

        listOf(true to 13, false to 20).forEach { (ignoreBlockers, life) ->
            session(
                "the client's own ${if (ignoreBlockers) "Yes" else "No"} answer, with its extra slot fields, is accepted",
                puzzleFile = PUZZLE,
                aiScript = GHALTA_BLOCKS_THORN,
            ) {
                val thorn = human.battlefield.iid("Thorn Elemental")
                val asked = attackUntilAsked(listOf(thorn), thorn)
                val (blocker, seat) = asked.assignmentsList
                blocker.minDamage shouldBe 12
                // protocol: AssignDamageReq.resp-slots
                // The client leaves the unchosen slot's assignedDamage unset and adds maxDamage to the blocker slot.
                val total = asked.totalDamage
                val answer =
                    DamageAssigner
                        .newBuilder()
                        .setInstanceId(thorn)
                        .setTotalDamage(total)
                        .setCanIgnoreBlockers(true)
                        .addAssignments(
                            DamageAssignment
                                .newBuilder()
                                .setInstanceId(blocker.instanceId)
                                .setMinDamage(blocker.minDamage)
                                .setMaxDamage(total)
                                .apply { if (!ignoreBlockers) assignedDamage = total },
                        ).addAssignments(
                            DamageAssignment
                                .newBuilder()
                                .setInstanceId(seat.instanceId)
                                .setMaxDamage(total)
                                .apply { if (ignoreBlockers) assignedDamage = total },
                        )
                send(
                    submitWithGsId(
                        clientMessage(ClientMessageType.AssignDamageResp_097b) {
                            setAssignDamageResp(AssignDamageResp.newBuilder().addAssigners(answer))
                        },
                    ),
                )
                passThroughCombat()
                assertSoftly {
                    allMessages.count { it.hasAssignDamageReq() } shouldBe 1
                    ai.life shouldBe life
                    game()
                        .gameLog
                        .getLogEntries(null)
                        .map { it.message() }
                        .single { it.startsWith("Thorn Elemental") && " deals " in it } shouldContain
                        if (ignoreBlockers) "deals $total combat damage to AI" else "deals $total damage to Ghalta"
                }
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
