package leyline.session.combat

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import leyline.bridge.coord.afterActionInstall
import leyline.bridge.coord.beforeActionInstall
import leyline.bridge.types.SeatId
import leyline.game.PlaybackTerminalFailure
import leyline.testkit.MatchFlowHarness
import leyline.testkit.ScriptedAction
import leyline.testkit.SessionTest
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.BlockWarningType
import wotc.mtgo.gre.external.messaging.Messages.DeclareBlockersReq
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage

private val GOBLIN_ATTACK_AI_SCRIPT =
    listOf(
        ScriptedAction.PlayLand("Mountain"),
        ScriptedAction.CastSpell("Raging Goblin"),
        ScriptedAction.Attack(listOf("Raging Goblin")),
        ScriptedAction.PassPriority,
        ScriptedAction.PlayLand("Mountain"),
        ScriptedAction.DeclareNoAttackers,
        ScriptedAction.PassPriority,
    )

private val MULTI_BLOCKER_AI_SCRIPT =
    listOf(
        ScriptedAction.Attack(listOf("Centaur Courser")),
        ScriptedAction.PassPriority,
    )

/**
 * Returns (humanBlockerIid, aiAttackerIid) at COMBAT_DECLARE_BLOCKERS,
 * ready for the human to respond to DeclareBlockersReq.
 *
 * DO NOT call passPriority() after declareNoAttackers() to "advance" —
 * it submits Pass to the COMBAT_DECLARE_BLOCKERS pending (= no blockers)
 * and skips the entire DeclareBlockersReq flow. Use advanceToPhase plus a
 * client-output wait instead, as below.
 */
private fun MatchFlowHarness.setupAiAttacksHumanCanBlock(): Pair<Int, Int> {
    // Human turn 1: play Mountain, cast Raging Goblin (haste → potential blocker)
    playLand("Mountain").shouldBeTrue()
    castSpellByName("Raging Goblin").shouldBeTrue()
    passUntilResolved()

    // Human combat: decline if prompted. Runtime horizons may process the AI
    // turn (land, cast, attack) and publish DeclareBlockersReq in the same call.
    if (allMessages.any { it.hasDeclareAttackersReq() }) declareNoAttackers()

    // If DeclareBlockersReq isn't in messages yet, the AI turn hasn't
    // completed. Use bridge-level advanceTo to reach COMBAT_DECLARE_BLOCKERS
    // without intercepting the pending (passPriority would submit Pass
    // to the blocker pending = "no blockers"). The next runtime horizon then
    // publishes DeclareBlockersReq before any action is submitted.
    if (allMessages.none { it.hasDeclareBlockersReq() }) {
        advanceToPhase("COMBAT_DECLARE_BLOCKERS")
        drainSink()
    }

    allMessages.any { it.hasDeclareBlockersReq() }.shouldBeTrue()

    val humanCreatures = humanBattlefieldCreatures()
    humanCreatures.shouldNotBeEmpty()
    val blockerIid = humanCreatures.first().first

    // Find the AI attacker instanceId from the DeclareBlockersReq
    val blockReq = allMessages.last { it.hasDeclareBlockersReq() }.declareBlockersReq
    blockReq.blockersCount shouldBeGreaterThan 0

    // The blocker should reference attacker instanceIds
    val blocker = blockReq.blockersList.first { it.blockerInstanceId == blockerIid }
    blocker.attackerInstanceIdsCount shouldBeGreaterThan 0
    val attackerIid = blocker.attackerInstanceIdsList.first()

    return blockerIid to attackerIid
}

private fun MatchFlowHarness.advanceToMultiBlockerPrompt(): Triple<Int, Int, Int> {
    passUntil(maxPasses = 6) { allMessages.any { it.hasDeclareBlockersReq() } }.shouldBeTrue()

    val req = allMessages.last { it.hasDeclareBlockersReq() }.declareBlockersReq
    req.blockersCount shouldBe 2
    val blockerIids = req.blockersList.map { it.blockerInstanceId }
    val attackerIid =
        req.blockersList
            .first()
            .attackerInstanceIdsList
            .first()
    return Triple(blockerIids[0], blockerIids[1], attackerIid)
}

/**
 * Non-validating harness: combat zone transfers can produce transient
 * instanceId gaps (known StateMapper issue tracked separately).
 */
// `should beInGraveyardOf(player, count = N)` carries equality semantics — the
// detekt heuristic just doesn't recognize custom matchers as equality-shape.
@Suppress("WeakAssertionOnly")
class BlockerDeclarationInteractionTest :
    SessionTest({

        // ─── Single-blocker block / decline / trade ──────────────────────────

        session(
            "human declines blocking takes damage",
            deckList = COMBAT_DECK,
            aiScript = GOBLIN_ATTACK_AI_SCRIPT,
        ) {
            setupAiAttacksHumanCanBlock() // advances to DeclareBlockersReq

            val lifeBefore = human.life

            // Human declines to block
            declareNoBlockers()

            passThroughCombat()

            assertSoftly {
                // Human should have taken exactly 1 damage (Raging Goblin is 1/1)
                human.life shouldBe lifeBefore - 1

                // Human's creature should still be alive
                humanBattlefieldCreatures() shouldHaveSize 1

                isGameOver().shouldBeFalse()
            }
        }

        session(
            "nonlethal blocked double strike preserves separate damage steps and continuation",
            deckList = COMBAT_DECK,
            aiScript = GOBLIN_ATTACK_AI_SCRIPT,
        ) {
            val (blockerIid, attackerIid) = setupAiAttacksHumanCanBlock()
            human.battlefield.card("Raging Goblin").apply {
                addNewPT(1, 4, 123L, 0L)
                addIntrinsicKeyword("Double Strike")
            }
            ai.battlefield.card("Raging Goblin").addNewPT(1, 4, 124L, 0L)
            val start = messageSnapshot()

            declareBlockers(mapOf(blockerIid to attackerIid))
            passThroughCombat()

            val damageFrames =
                messagesSince(start)
                    .filter { it.hasGameStateMessage() }
                    .map { it.gameStateMessage }
                    .filter { gsm -> gsm.annotationsList.any { AnnotationType.DamageDealt_af5a in it.typeList } }
            assertSoftly {
                damageFrames.map { it.turnInfo.step } shouldBe
                    listOf(
                        wotc.mtgo.gre.external.messaging.Messages.Step.FirstStrikeDamage_a2cb,
                        wotc.mtgo.gre.external.messaging.Messages.Step.CombatDamage_a2cb,
                    )
                damageFrames.map { gsm -> gsm.annotationsList.count { AnnotationType.DamageDealt_af5a in it.typeList } } shouldBe
                    listOf(1, 2)
                damageFrames
                    .last()
                    .gameObjectsList
                    .single { it.instanceId == blockerIid }
                    .damage shouldBe 1
                human.battlefield.card("Raging Goblin").damage shouldBe 0
                damageFrames
                    .last()
                    .gameObjectsList
                    .single { it.instanceId == attackerIid }
                    .damage shouldBe 2
                ai.battlefield.card("Raging Goblin").damage shouldBe 0
                isGameOver().shouldBeFalse()
            }
        }

        session(
            "blocker confirmation installs before the engine token is submitted",
            deckList = COMBAT_DECK,
            aiScript = GOBLIN_ATTACK_AI_SCRIPT,
        ) {
            setupAiAttacksHumanCanBlock()
            val pending = bridge.actionBridge(SeatId(1)).getPending().shouldNotBeNull()
            bridge.cutCoordinator.drain(SeatId(1))
            var installed = emptyList<GREToClientMessage>()
            var engineAlreadyResumed = true
            bridge.cutCoordinator.afterActionInstall = {
                installed = bridge.cutCoordinator.drain(SeatId(1)).flatten()
                engineAlreadyResumed = pending.future.isDone
            }

            val completed =
                bridge.cutCoordinator.submitDeclaredAction(
                    pending.actionId,
                    pending.promptGameStateId.shouldNotBeNull(),
                )
            bridge.cutCoordinator.afterActionInstall = null

            assertSoftly {
                completed.shouldBeTrue()
                installed.single().type shouldBe GREMessageType.SubmitBlockersResp_695e
                engineAlreadyResumed.shouldBeFalse()
            }
        }

        session(
            "blocker confirmation install failure publishes nothing and does not resume the engine",
            deckList = COMBAT_DECK,
            aiScript = GOBLIN_ATTACK_AI_SCRIPT,
        ) {
            setupAiAttacksHumanCanBlock()
            val pending = bridge.actionBridge(SeatId(1)).getPending().shouldNotBeNull()
            bridge.cutCoordinator.drain(SeatId(1))
            bridge.cutCoordinator.beforeActionInstall = { error("blocker confirmation install unavailable") }

            val failure =
                shouldThrow<PlaybackTerminalFailure> {
                    bridge.cutCoordinator.submitDeclaredAction(
                        pending.actionId,
                        pending.promptGameStateId.shouldNotBeNull(),
                    )
                }

            assertSoftly {
                failure.cause?.message shouldBe "blocker confirmation install unavailable"
                bridge.cutCoordinator
                    .drain(SeatId(1))
                    .shouldBeEmpty()
                pending.future.isCompletedExceptionally.shouldBeTrue()
            }
        }

        // ─── Iterative multi-blocker toggle ──────────────────────────────────

        session(
            "second iterative blocker toggle does not wipe first assignment",
            puzzleFile = "test-puzzles/multi-blocker.pzl",
            aiScript = MULTI_BLOCKER_AI_SCRIPT,
        ) {
            val (b1, b2, attackerIid) = advanceToMultiBlockerPrompt()

            // protocol: DeclareBlockersReq.resp-delta, DeclareBlockersReq.echo
            val echo1 = toggleBlockers(mapOf(b1 to attackerIid))
            val req1 = echo1.last { it.hasDeclareBlockersReq() }.declareBlockersReq
            assertSoftly {
                req1.blockersList
                    .first { it.blockerInstanceId == b1 }
                    .selectedAttackerInstanceIdsCount shouldBe 1
                req1.blockersList
                    .first { it.blockerInstanceId == b2 }
                    .selectedAttackerInstanceIdsCount shouldBe 0
            }

            val echo2 = toggleBlockers(mapOf(b2 to attackerIid))
            val req2 = echo2.last { it.hasDeclareBlockersReq() }.declareBlockersReq
            assertSoftly {
                req2.blockersList
                    .first { it.blockerInstanceId == b1 }
                    .selectedAttackerInstanceIdsCount shouldBe 1
                req2.blockersList
                    .first { it.blockerInstanceId == b2 }
                    .selectedAttackerInstanceIdsCount shouldBe 1
            }
        }

        session(
            "deselect blocker removes only that assignment",
            puzzleFile = "test-puzzles/multi-blocker.pzl",
            aiScript = MULTI_BLOCKER_AI_SCRIPT,
        ) {
            val (b1, b2, attackerIid) = advanceToMultiBlockerPrompt()

            toggleBlockers(mapOf(b1 to attackerIid))
            toggleBlockers(mapOf(b2 to attackerIid))

            // protocol: DeclareBlockersReq.resp-delta, DeclareBlockersReq.echo
            val echo = deselectBlocker(b1)
            val req = echo.last { it.hasDeclareBlockersReq() }.declareBlockersReq

            assertSoftly {
                req.blockersList
                    .first { it.blockerInstanceId == b1 }
                    .selectedAttackerInstanceIdsCount shouldBe 0
                req.blockersList
                    .first { it.blockerInstanceId == b1 }
                    .attackerInstanceIdsCount shouldBeGreaterThanOrEqual 1
                req.blockersList
                    .first { it.blockerInstanceId == b2 }
                    .selectedAttackerInstanceIdsCount shouldBe 1
            }
        }

        session(
            "a lure is named until every creature able to block the attacker does",
            puzzle = """
            ActivePlayer=AI
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=Grizzly Bears;Savannah Lions
            humanlibrary=Forest;Forest;Forest;Forest;Forest
            aibattlefield=Colossal Dreadmaw|Id:1;Craw Wurm;Lure|AttachedTo:1
            ailibrary=Island;Island;Island;Island;Island
            """,
            aiScript = listOf(ScriptedAction.Attack(listOf("Colossal Dreadmaw", "Craw Wurm")), ScriptedAction.PassPriority),
        ) {
            passUntil(maxPasses = 40) { allMessages.any { it.hasDeclareBlockersReq() } }.shouldBeTrue()

            fun request(): DeclareBlockersReq = allMessages.last { it.hasDeclareBlockersReq() }.declareBlockersReq

            fun DeclareBlockersReq.warned() = blockWarningsList.map { it.instanceId to it.type }

            val dreadmaw = ai.battlefield.iid("Colossal Dreadmaw")
            val bears = human.battlefield.iid("Grizzly Bears")
            val lions = human.battlefield.iid("Savannah Lions")

            val first = request()
            toggleBlockers(mapOf(bears to dreadmaw))
            val one = request()
            toggleBlockers(mapOf(lions to dreadmaw))
            val both = request()
            submitBlockers()

            assertSoftly {
                first.warned() shouldContainExactlyInAnyOrder
                    listOf(
                        dreadmaw to BlockWarningType.MustBeBlockedByAll,
                        bears to BlockWarningType.MustBlock,
                        lions to BlockWarningType.MustBlock,
                    )
                one.warned() shouldContainExactlyInAnyOrder
                    listOf(dreadmaw to BlockWarningType.MustBeBlockedByAll, lions to BlockWarningType.MustBlock)
                both.warned().shouldBeEmpty()
                both.blockersList.all { it.mustBlock }.shouldBeTrue()
                // Craw Wurm deals 6 and Colossal Dreadmaw tramples 3 past its two blockers.
                human.life shouldBe 11
            }
        }

        session(
            "declare-blockers step sends exactly one DeclareBlockersReq",
            puzzle = """
            ActivePlayer=AI
            ActivePhase=COMBAT_DECLARE_ATTACKERS
            HumanLife=20
            AILife=20

            humanbattlefield=Mountain;Raging Goblin
            humanlibrary=Mountain;Mountain;Mountain
            aibattlefield=Mountain;Raging Goblin|Attacking|Tapped
            ailibrary=Mountain;Mountain;Mountain
            """,
            turns = 1,
        ) {
            advanceToPhase("COMBAT_DECLARE_BLOCKERS")
            declareNoBlockers()

            allMessages.count { it.hasDeclareBlockersReq() } shouldBe 1
        }
    })
