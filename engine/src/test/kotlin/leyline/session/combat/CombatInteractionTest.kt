package leyline.session.combat

import forge.game.card.CounterEnumType
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.comparables.shouldBeGreaterThanOrEqualTo
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import leyline.bridge.coord.afterActionInstall
import leyline.bridge.coord.beforeActionInstall
import leyline.bridge.handoff.PendingActionKind
import leyline.bridge.types.SeatId
import leyline.copilot.CopilotProposalService
import leyline.game.PlaybackTerminalFailure
import leyline.game.annotations.AnnotationConstants
import leyline.game.bundle.InvariantCheck
import leyline.game.bundle.InvariantSelection
import leyline.game.mapping.ZoneIds
import leyline.testkit.MatchFlowHarness
import leyline.testkit.ScriptedAction
import leyline.testkit.SessionTest
import leyline.testkit.TestCardInjector
import leyline.testkit.after
import leyline.testkit.allGameObjects
import leyline.testkit.annotationsOfType
import leyline.testkit.assertAccumulatorConsistent
import leyline.testkit.assertGsIdChain
import leyline.testkit.battlefield
import leyline.testkit.declareAttackersResp
import leyline.testkit.detailInt
import leyline.tooling.headless.planeswalkerDamageRecipient
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.AttackState
import wotc.mtgo.gre.external.messaging.Messages.BlockState
import wotc.mtgo.gre.external.messaging.Messages.DamageRecType
import wotc.mtgo.gre.external.messaging.Messages.FailureReason
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameStateType
import wotc.mtgo.gre.external.messaging.Messages.GameStateUpdate
import wotc.mtgo.gre.external.messaging.Messages.Phase
import wotc.mtgo.gre.external.messaging.Messages.Step
import kotlin.time.Duration.Companion.seconds

const val COMBAT_DECK = """
20 Raging Goblin
4 Llanowar Elves
4 Giant Growth
16 Mountain
16 Forest
"""

/**
 * Raging Goblin (haste) + Mountain enables turn-1 combat without multi-turn
 * advancement — exact horizon delivery keeps this setup at turn one.
 */
// LargeClass: attacker-side tests share three setup helpers; splitting
// further fragments them.
@Suppress("LargeClass")
class CombatInteractionTest :
    SessionTest({

        val combatValidation =
            InvariantSelection.protocolFactsExcept(
                "combat playback can skip queued gsIds in some lanes",
                InvariantCheck.GsIdMonotonicity,
            )

        // aiScript for tests built on a single haste attacker (setupSingleAttacker).
        val singleAttackerAiScript =
            listOf(
                ScriptedAction.PlayLand("Mountain"),
                ScriptedAction.DeclareNoAttackers,
                ScriptedAction.PassPriority,
                ScriptedAction.PlayLand("Mountain"),
                ScriptedAction.DeclareNoAttackers,
                ScriptedAction.PassPriority,
            )

        // aiScript for tests built on two haste attackers (setupMultipleAttackers).
        val multipleAttackersAiScript =
            listOf(
                ScriptedAction.PlayLand("Mountain"),
                ScriptedAction.DeclareNoAttackers,
                ScriptedAction.PassPriority,
                ScriptedAction.PlayLand("Mountain"),
                ScriptedAction.DeclareNoAttackers,
                ScriptedAction.PassPriority,
                ScriptedAction.PlayLand("Mountain"),
                ScriptedAction.DeclareNoAttackers,
                ScriptedAction.PassPriority,
            )

        // aiScript for tests where the AI fields its own blocker (setupWithAiBlocker).
        val aiBlockerAiScript =
            listOf(
                ScriptedAction.PlayLand("Mountain"),
                ScriptedAction.CastSpell("Raging Goblin"),
                ScriptedAction.DeclareNoAttackers,
                ScriptedAction.PassPriority,
                ScriptedAction.PlayLand("Mountain"),
                ScriptedAction.DeclareNoAttackers,
                ScriptedAction.PassPriority,
            )

        // ─── Setup helpers ────────────────────────────────────────────────────

        fun aiTurnActionsAvailableReqs(messages: List<GREToClientMessage>): List<GREToClientMessage> {
            val aars = mutableListOf<GREToClientMessage>()
            var lastActivePlayer = OPPONENT_SEAT
            for (msg in messages) {
                if (msg.hasGameStateMessage() && msg.gameStateMessage.hasTurnInfo()) {
                    lastActivePlayer = msg.gameStateMessage.turnInfo.activePlayer
                }
                if (msg.type == GREMessageType.ActionsAvailableReq_695e && lastActivePlayer == OPPONENT_SEAT) {
                    aars.add(msg)
                }
            }
            return aars
        }

        fun MatchFlowHarness.passBackToHumanMain1() {
            repeat(80) {
                if (!isAiTurn() && phase() == "MAIN1" && turn() > 1) return
                if (!isAiTurn() && phase() == "COMBAT_DECLARE_ATTACKERS") {
                    declareNoAttackers()
                } else {
                    passPriority()
                }
            }
            check(!isAiTurn() && phase() == "MAIN1" && turn() > 1) {
                "Expected to return to human MAIN1 after setup passes; turn=${turn()} phase=${phase()} aiTurn=${isAiTurn()}"
            }
        }

        // Post-connect half of the old setupSingleAttacker: the deckList/aiScript
        // that used to start the game now lives on each caller's session(...).
        fun MatchFlowHarness.setupSingleAttacker(): Int {
            // Turn 1: play Mountain, cast Raging Goblin (R)
            assertSoftly {
                playLand("Mountain").shouldBeTrue()
                resolveSpell("Raging Goblin").shouldBeTrue()

                // Still turn 1 — Raging Goblin has haste, can attack this turn
                turn() shouldBe 1
                isAiTurn().shouldBeFalse()
            }

            val creatures = humanBattlefieldCreatures()
            creatures shouldHaveSize 1
            return creatures.first().first
        }

        fun MatchFlowHarness.setupMultipleAttackers(): List<Int> {
            // Turn 1: play Mountain, cast Raging Goblin #1
            playLand("Mountain").shouldBeTrue()
            castSpellByName("Raging Goblin").shouldBeTrue()
            passUntilResolved()

            // Advance through opponent-turn priority windows back to our Main1.
            passBackToHumanMain1()

            // Play second land + cast second creature
            playLand("Mountain")
            val cast2 = castSpellByName("Raging Goblin")
            if (cast2) passUntilResolved()

            val creatures = humanBattlefieldCreatures()
            creatures.size shouldBeGreaterThanOrEqualTo 2
            return creatures.map { it.first }
        }

        fun MatchFlowHarness.setupWithAiBlocker(): Int {
            // Human turn 1: play Mountain, cast Raging Goblin
            playLand("Mountain").shouldBeTrue()
            castSpellByName("Raging Goblin").shouldBeTrue()
            passUntilResolved()

            val creatures = humanBattlefieldCreatures()
            creatures shouldHaveSize 1
            return creatures.first().first
        }

        // ─── Declare attackers ────────────────────────────────────────────────

        session(
            "human declares single attacker",
            deckList = COMBAT_DECK,
            validation = combatValidation,
            aiScript = singleAttackerAiScript,
        ) {
            val attackerIid = setupSingleAttacker()

            // Pass-only phase stops are skipped before the declaration window.
            val pending =
                bridge
                    .actionBridge(SeatId(1))
                    .getPending()
                    .shouldNotBeNull()
            pending.state.kind shouldBe PendingActionKind.DECLARE_ATTACKERS
            val requestMessage = allMessages.last { it.hasDeclareAttackersReq() }
            requestMessage.gameStateId shouldBe pending.promptGameStateId
            val req = requestMessage.declareAttackersReq
            req.attackersCount shouldBeGreaterThan 0

            // The Raging Goblin (haste) should be among eligible attackers
            val eligibleIds = req.attackersList.map { it.attackerInstanceId }
            eligibleIds.count { it == attackerIid } shouldBe 1

            // Declare the attack
            val postAttack = after { declareAttackers(listOf(attackerIid)) }.messages

            // The client taps attackers off the annotation, not off the object
            // diff, so both have to be present.
            val tapAnnotations =
                postAttack
                    .annotationsOfType(AnnotationType.TappedUntappedPermanent)
                    .filter { attackerIid in it.affectedIdsList }

            assertSoftly {
                // Declaring taps the attacker before anything else touches it.
                // The slice runs on into the next untap step, so only the first
                // annotation is pinned.
                tapAnnotations.shouldNotBeEmpty()
                tapAnnotations.first().detailInt("tapped") shouldBe 1
                assertAccumulatorConsistent("after single attacker declared")
                isGameOver().shouldBeFalse()
            }
        }

        session(
            "human declares multiple attackers",
            deckList = COMBAT_DECK,
            validation = combatValidation,
            aiScript = multipleAttackersAiScript,
        ) {
            val attackerIids = setupMultipleAttackers()

            advanceToCombat()

            val pending =
                bridge
                    .actionBridge(SeatId(1))
                    .getPending()
                    .shouldNotBeNull()
            pending.state.kind shouldBe PendingActionKind.DECLARE_ATTACKERS
            val requestMessage = allMessages.last { it.hasDeclareAttackersReq() }
            requestMessage.gameStateId shouldBe pending.promptGameStateId
            val req = requestMessage.declareAttackersReq
            val eligibleIds = req.attackersList.map { it.attackerInstanceId }.toSet()

            // Both Raging Goblins (haste) should be eligible
            val ourEligible = attackerIids.filter { it in eligibleIds }
            ourEligible.size shouldBeGreaterThanOrEqualTo 2

            // Declare 2 attackers
            val twoAttackers = ourEligible.take(2)
            after { declareAttackers(twoAttackers) }.messages.shouldNotBeEmpty()

            assertAccumulatorConsistent("after multiple attackers declared")
        }

        session(
            "attacker cancellation requires the exact prompt game state",
            deckList = COMBAT_DECK,
            validation = combatValidation,
            aiScript = singleAttackerAiScript,
        ) {
            setupSingleAttacker()
            val pending = bridge.actionBridge(SeatId(1)).getPending().shouldNotBeNull()
            pending.state.kind shouldBe PendingActionKind.DECLARE_ATTACKERS
            val promptGameStateId = pending.promptGameStateId.shouldNotBeNull()

            assertSoftly {
                bridge.cutCoordinator.submitDeclaredAction(pending.actionId, promptGameStateId - 1) shouldBe false
                bridge.actionBridge(SeatId(1)).getPending()?.actionId shouldBe pending.actionId

                bridge.cutCoordinator.submitDeclaredAction(pending.actionId, promptGameStateId) shouldBe true
            }
        }

        session(
            "attacker confirmation installs before the engine token is submitted",
            deckList = COMBAT_DECK,
            validation = combatValidation,
            aiScript = singleAttackerAiScript,
        ) {
            setupSingleAttacker()
            val pending = bridge.actionBridge(SeatId(1)).getPending().shouldNotBeNull()
            bridge.cutCoordinator.drain(SeatId(1))
            var installed = emptyList<GREToClientMessage>()
            var engineAlreadyResumed = true
            bridge.cutCoordinator.beforeActionInstall = null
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
                installed.single().type shouldBe GREMessageType.SubmitAttackersResp_695e
                installed.single().messageCase shouldBe GREToClientMessage.MessageCase.MESSAGE_NOT_SET
                engineAlreadyResumed.shouldBeFalse()
            }
        }

        session(
            "attacker confirmation install failure publishes nothing and does not resume the engine",
            deckList = COMBAT_DECK,
            validation = combatValidation,
            aiScript = singleAttackerAiScript,
        ) {
            setupSingleAttacker()
            val pending = bridge.actionBridge(SeatId(1)).getPending().shouldNotBeNull()
            bridge.cutCoordinator.drain(SeatId(1))
            bridge.cutCoordinator.beforeActionInstall = { error("attacker confirmation install unavailable") }

            val failure =
                shouldThrow<PlaybackTerminalFailure> {
                    bridge.cutCoordinator.submitDeclaredAction(
                        pending.actionId,
                        pending.promptGameStateId.shouldNotBeNull(),
                    )
                }

            assertSoftly {
                failure.cause?.message shouldBe "attacker confirmation install unavailable"
                bridge.cutCoordinator
                    .drain(SeatId(1))
                    .shouldBeEmpty()
                pending.future.isCompletedExceptionally.shouldBeTrue()
            }
        }

        session(
            "AI declares blockers",
            deckList = COMBAT_DECK,
            validation = combatValidation,
            aiScript = aiBlockerAiScript,
        ) {
            setupWithAiBlocker()

            // End human turn → AI turn (AI casts Raging Goblin via script) → back to human
            passBackToHumanMain1()

            // Now on human's turn 2 (or still turn 1 if AI turn was fast)
            playLand("Mountain")

            // Need a creature to attack — only the human's haste Raging Goblin
            val creatures = humanBattlefieldCreatures()
            creatures shouldHaveSize 1
            val iid = creatures.first().first

            // Keep passing until we see DeclareAttackersReq
            val snap = messageSnapshot()
            val reachedAttackers =
                passUntil(maxPasses = 15) {
                    messagesSince(snap).any { it.hasDeclareAttackersReq() }
                }
            assertSoftly {
                reachedAttackers.shouldBeTrue()
                messagesSince(snap).count { it.hasDeclareAttackersReq() } shouldBe 1
            }

            val attackMessages = after { declareAttackers(listOf(iid)) }.messages
            assertSoftly {
                attackMessages.shouldNotBeEmpty()
                assertAccumulatorConsistent("after combat with AI blocker")
                isGameOver().shouldBeFalse()
            }
        }

        val atraxa = "Atraxa, Praetors' Voice"
        // A reversible mana ability witnesses whether an attacking creature is eligible to fund the tax.
        val elf = "Llanowar Elves"
        val prisonAttacks =
            listOf(
                listOf(elf, atraxa) to false,
                listOf(atraxa, elf) to false,
                listOf(atraxa) to false,
                listOf(atraxa) to true,
            )
        for ((attackers, funded) in prisonAttacks) {
            val forest = if (funded) "Forest" else "Forest|Tapped"
            session(
                "Ghostly Prison payment with $forest after declaring ${attackers.joinToString()}",
                puzzle =
                    """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20

                    humanhand=Forest
                    humanbattlefield=$atraxa;$elf;$forest
                    humanlibrary=Forest;Forest;Forest
                    aibattlefield=Ghostly Prison
                    ailibrary=Plains;Plains;Plains
                    """,
                fullControl = true,
                validation = combatValidation,
            ) {
                passUntil { allMessages.any { it.hasDeclareAttackersReq() } }.shouldBeTrue()
                human.manaPool.totalMana() shouldBe 0
                val attackTurn = turn()
                val selected = attackers.map { human.battlefield.iid(it) }
                declareAttackers(selected)
                respondToPaymentDone()
                assertSoftly {
                    human.battlefield.card(elf).isTapped shouldBe funded
                    human.battlefield.card("Forest").isTapped shouldBe true
                    human.manaPool.totalMana() shouldBe 0
                }
                if (!funded) {
                    deselectAttackers(selected)
                    submitAttackers()
                }
                passThroughCombat(attackTurn)
                ai.life shouldBe if (funded) 16 else 20
            }
        }

        session(
            "combat damage frame carries persistent DamagedThisTurn badge",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanbattlefield=Mountain;Raging Goblin
                humanlibrary=Mountain;Mountain;Mountain
                aibattlefield=Forest;Grizzly Bears
                ailibrary=Forest;Forest;Forest
                """,
            validation = combatValidation,
            aiScript =
                listOf(
                    ScriptedAction.DeclareNoAttackers,
                    ScriptedAction.Block(mapOf("Grizzly Bears" to "Raging Goblin")),
                    ScriptedAction.PassPriority,
                ),
        ) {
            val attackerIid = humanBattlefieldCreatures().single().first

            val snap = messageSnapshot()
            passUntil { messagesSince(snap).any { it.hasDeclareAttackersReq() } }.shouldBeTrue()

            val attackTurn = turn()
            declareAttackers(listOf(attackerIid))
            passThroughCombat(attackTurn)

            val damageGsm =
                allMessages
                    .filter { it.hasGameStateMessage() }
                    .map { it.gameStateMessage }
                    .firstOrNull {
                        it.turnInfo.step == Step.CombatDamage_a2cb &&
                            it.annotationsList.any { ann ->
                                AnnotationType.DamageDealt_af5a in ann.typeList
                            }
                    }
            damageGsm.shouldNotBeNull()

            val badge = damageGsm.persistentAnnotationsList.single { AnnotationType.DamagedThisTurn in it.typeList }
            assertSoftly {
                badge.affectorId shouldBe AnnotationConstants.BATTLEFIELD_ZONE_AFFECTOR.value
                badge.affectedIdsList.last() shouldBe attackerIid
                damageGsm.annotationsList.count { AnnotationType.DamagedThisTurn in it.typeList } shouldBe 0
            }
        }

        session(
            "combat damage resolves correctly",
            deckList = COMBAT_DECK,
            validation = combatValidation,
            aiScript = singleAttackerAiScript,
        ) {
            val attackerIid = setupSingleAttacker()

            // Record AI life before combat
            val lifeBefore = ai.life
            val startTurn = turn()

            // Declare attack with haste creature (Raging Goblin, 1/1)
            declareAttackers(listOf(attackerIid))

            passThroughCombat(startTurn)

            // Verify AI took damage (1/1 unblocked = 1 damage)
            assertSoftly {
                ai.life shouldBeLessThan lifeBefore
                allMessages
                    .allGameObjects()
                    .filter { it.instanceId == attackerIid && it.attackState == AttackState.Attacking }
                    .map { it.attackInfo.targetId }
                    .toSet() shouldBe setOf(OPPONENT_SEAT)
            }

            assertAccumulatorConsistent("after combat damage")
        }

        session(
            "human can destroy opposing planeswalker in combat",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanbattlefield=Mountain
                humanlibrary=Mountain;Mountain;Mountain
                ailibrary=Mountain;Mountain;Mountain
                """,
            turns = 5,
            validation = combatValidation,
            fullControl = true,
        ) {
            val attacker =
                TestCardInjector.inject(
                    bridge,
                    HUMAN_SEAT,
                    "Raging Goblin",
                    ZoneType.Battlefield,
                    sick = false,
                )
            val planeswalker =
                TestCardInjector.inject(
                    bridge,
                    OPPONENT_SEAT,
                    "Liliana of the Veil",
                    ZoneType.Battlefield,
                )
            planeswalker.card.setCounters(CounterEnumType.LOYALTY, 1)
            val attackerIid = attacker.instanceId
            val planeswalkerIid = planeswalker.instanceId
            val startTurn = turn()

            val promptSnap = messageSnapshot()
            val sawPrompt =
                passUntil(maxPasses = 5) {
                    messagesSince(promptSnap).any { it.hasDeclareAttackersReq() }
                }
            val attackerPrompts = messagesSince(promptSnap).filter { it.hasDeclareAttackersReq() }
            assertSoftly {
                sawPrompt.shouldBeTrue()
                attackerPrompts.size shouldBe 1
            }
            val req = attackerPrompts.last().declareAttackersReq
            val attackerPrompt = req.attackersList.first { it.attackerInstanceId == attackerIid }
            assertSoftly {
                attackerPrompt.legalDamageRecipientsList.map { it.type } shouldBe
                    listOf(DamageRecType.Player_a0e5, DamageRecType.PlanesWalker)
                attackerPrompt.legalDamageRecipientsList.last().planeswalkerInstanceId shouldBe planeswalkerIid
            }

            val recipient = planeswalkerDamageRecipient(planeswalkerIid)
            val echoReq =
                after {
                    toggleAttackers(listOf(attackerIid), damageRecipients = mapOf(attackerIid to recipient))
                }.expectOneDeclareAttackersReq()
            val selectedAttacker =
                echoReq.attackersList.firstOrNull { it.attackerInstanceId == attackerIid }
            withClue("echo attackers=${echoReq.attackersList.map { it.attackerInstanceId }} expected=$attackerIid") {
                selectedAttacker.shouldNotBeNull()
            }
            assertSoftly {
                selectedAttacker!!.hasSelectedDamageRecipient().shouldBeTrue()
                selectedAttacker.selectedDamageRecipient.type shouldBe DamageRecType.PlanesWalker
                selectedAttacker.selectedDamageRecipient.planeswalkerInstanceId shouldBe planeswalkerIid
            }

            submitAttackers()
            passUntil(12) {
                accumulator.turnInfo?.phase == Phase.Combat_a549 &&
                    planeswalkerIid in accumulator.zones[ZoneIds.LIMBO]?.objectInstanceIdsList.orEmpty()
            }.shouldBeTrue()
            val attacking = accumulator.objects.getValue(attackerIid)
            assertSoftly {
                attacking.attackState shouldBe AttackState.Attacking
                attacking.attackInfo.targetId shouldBe planeswalkerIid
            }

            // The second refresh consumes the cursor installed by the first.
            repeat(2) { index ->
                val beforeRefresh = messageSnapshot()
                val publishedGameStateId = publishFullState()
                drainSink()
                val full = gameStateMessagesSince(beforeRefresh).single { it.gameStateId == publishedGameStateId }
                val attackerAfterRefresh = full.gameObjectsList.single { it.instanceId == attackerIid }
                assertSoftly {
                    full.type shouldBe GameStateType.Full
                    full.turnInfo.phase shouldBe Phase.Combat_a549
                    full.zonesList
                        .single { it.zoneId == ZoneIds.LIMBO }
                        .objectInstanceIdsList shouldContain planeswalkerIid
                    attackerAfterRefresh.attackState shouldBe AttackState.Attacking
                    withClue("Full refresh ${index + 1}") {
                        attackerAfterRefresh.attackInfo.targetId shouldBe planeswalkerIid
                    }
                }
            }
            reconnectLocalSeat()
            passUntil(15) { turn() > startTurn }.shouldBeTrue()
            accumulator.objects
                .getValue(attackerIid)
                .hasAttackInfo()
                .shouldBeFalse()

            val battlefieldPlaneswalker =
                ai.getZone(ZoneType.Battlefield).cards.firstOrNull { it.id == planeswalker.forgeCardId }
            val graveyardPlaneswalker =
                ai.getZone(ZoneType.Graveyard).cards.firstOrNull { it.id == planeswalker.forgeCardId }
            assertSoftly {
                ai.life shouldBe 20
                withClue(
                    "aiBattlefield=${ai.getZone(ZoneType.Battlefield).cards.map { it.name to it.currentLoyalty }} " +
                        "aiGraveyard=${ai.getZone(ZoneType.Graveyard).cards.map { it.name }}",
                ) {
                    battlefieldPlaneswalker.shouldBeNull()
                    graveyardPlaneswalker.shouldNotBeNull()
                }
            }
        }

        session(
            "combat retains the original recipient when the planeswalker survives",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Raging Goblin
                aibattlefield=Liliana of the Veil|Counters:LOYALTY=2
                humanlibrary=Mountain;Mountain
                ailibrary=Mountain;Mountain
                """.trimIndent(),
            validation = combatValidation,
        ) {
            val goblin = human.battlefield.iid("Raging Goblin")
            val liliana = ai.battlefield.iid("Liliana of the Veil")
            passUntil(8) { allMessages.any { it.hasDeclareAttackersReq() } }.shouldBeTrue()
            val startTurn = turn()
            declareAttackers(listOf(goblin), damageRecipients = mapOf(goblin to planeswalkerDamageRecipient(liliana)))
            passThroughCombat(startTurn)

            assertSoftly {
                ai.battlefield.card("Liliana of the Veil").currentLoyalty shouldBe 1
                ai.life shouldBe 20
                allMessages
                    .allGameObjects()
                    .filter { it.instanceId == goblin && it.attackState == AttackState.Attacking }
                    .map { it.attackInfo.targetId }
                    .toSet() shouldBe setOf(liliana)
            }
        }

        session(
            "combat damage GSM has correct phase and annotation shape",
            deckList = COMBAT_DECK,
            validation = combatValidation,
            aiScript = singleAttackerAiScript,
        ) {
            val attackerIid = setupSingleAttacker()

            declareAttackers(listOf(attackerIid))

            // Pass through combat — damage happens during these passes
            val startTurn = turn()
            passThroughCombat(startTurn)

            // Also capture messages from post-combat (turn advance triggers GSM build)
            // Search ALL messages, not just since snapshot — damage GSM may precede turn advance
            val allGsms =
                allMessages
                    .filter { it.hasGameStateMessage() }
                    .map { it.gameStateMessage }
            val damageGsm =
                allGsms.firstOrNull { gsm ->
                    gsm.annotationsList.any { ann ->
                        ann.typeList.any { it == AnnotationType.DamageDealt_af5a }
                    }
                } ?: error("Expected combat damage GSM")
            assertSoftly {
                damageGsm.shouldNotBeNull()

                // turnInfo must report CombatDamage phase (not Main2)
                damageGsm.turnInfo.phase shouldBe Phase.Combat_a549
                damageGsm.turnInfo.step shouldBe Step.CombatDamage_a2cb

                // Annotation ordering: PhaseOrStepModified first
                val annTypes = damageGsm.annotationsList.map { ann -> ann.typeList.first() }
                annTypes.first() shouldBe AnnotationType.PhaseOrStepModified
            }

            val phaseAnnotations =
                damageGsm.annotationsList.filter { ann ->
                    ann.typeList.any { it == AnnotationType.PhaseOrStepModified }
                }
            phaseAnnotations.size shouldBe 1
            phaseAnnotations
                .single()
                .detailsList
                .first { it.key == "step" }
                .valueInt32List
                .single() shouldBe Step.CombatDamage_a2cb.number

            // DamageDealt has correct affectorId (attacker) and affectedIds (target seat)
            val dmgAnn =
                damageGsm.annotationsList.first { ann ->
                    ann.typeList.any { it == AnnotationType.DamageDealt_af5a }
                }
            dmgAnn.affectorId shouldBe attackerIid
            dmgAnn.affectedIdsList shouldBe listOf(OPPONENT_SEAT)

            // ModifiedLife has affectorId set (not 0)
            val lifeAnn =
                damageGsm.annotationsList.firstOrNull { ann ->
                    ann.typeList.any { it == AnnotationType.ModifiedLife }
                }
            if (lifeAnn != null) {
                lifeAnn.affectorId shouldBeGreaterThan 0
            }

            assertSoftly {
                damageGsm.annotationsList.count { ann -> AnnotationType.DamagedThisTurn in ann.typeList } shouldBe 0
                allMessages.count { it.hasActionsAvailableReq() && it.gameStateId == damageGsm.gameStateId } shouldBe 0
            }

            val damageIndex = allGsms.indexOfFirst { it.gameStateId == damageGsm.gameStateId }
            damageIndex shouldBeGreaterThanOrEqualTo 0
            val echoGsm = allGsms.getOrNull(damageIndex + 1)
            assertSoftly {
                echoGsm.shouldNotBeNull()
                echoGsm.annotationsCount shouldBe 0
                echoGsm.prevGameStateId shouldBe damageGsm.gameStateId
            }

            val endCombatGsm =
                allGsms.drop(damageIndex + 2).firstOrNull { gsm ->
                    gsm.annotationsList.any { ann ->
                        ann.typeList.any { it == AnnotationType.PhaseOrStepModified } &&
                            ann.detailsList.any { detail ->
                                detail.key == "step" && detail.valueInt32List.contains(Step.EndCombat_a2cb.number)
                            }
                    }
                } ?: error("Expected end combat GSM")
            assertSoftly {
                endCombatGsm.shouldNotBeNull()
                endCombatGsm.annotationsList.count { ann -> AnnotationType.DamageDealt_af5a in ann.typeList } shouldBe 0
            }
        }

        session(
            "first strike combat damage uses first-strike damage step",
            deckList = COMBAT_DECK,
            validation = combatValidation,
            aiScript = singleAttackerAiScript,
        ) {
            val attackerIid = setupSingleAttacker()
            human
                .getZone(ZoneType.Battlefield)
                .cards
                .filter { it.isCreature }
                .single()
                .addIntrinsicKeyword("First Strike")

            declareAttackers(listOf(attackerIid))
            passThroughCombat(turn())

            val damageGsm =
                allMessages
                    .filter { it.hasGameStateMessage() }
                    .map { it.gameStateMessage }
                    .firstOrNull { gsm ->
                        gsm.annotationsList.any { AnnotationType.DamageDealt_af5a in it.typeList }
                    } ?: error("Expected first-strike damage GSM")
            assertSoftly {
                damageGsm.shouldNotBeNull()
                damageGsm.turnInfo.phase shouldBe Phase.Combat_a549
                damageGsm.turnInfo.step shouldBe Step.FirstStrikeDamage_a2cb
                damageGsm.annotationsList
                    .single { AnnotationType.PhaseOrStepModified in it.typeList }
                    .detailsList
                    .first { it.key == "step" }
                    .valueInt32List
                    .single() shouldBe Step.FirstStrikeDamage_a2cb.number
            }
        }

        session(
            "double strike combat damage uses first-strike and regular damage steps",
            deckList = COMBAT_DECK,
            validation = combatValidation,
            aiScript = singleAttackerAiScript,
        ) {
            val attackerIid = setupSingleAttacker()
            human
                .getZone(ZoneType.Battlefield)
                .cards
                .filter { it.isCreature }
                .single()
                .addIntrinsicKeyword("Double Strike")

            declareAttackers(listOf(attackerIid))
            passThroughCombat(turn())

            val damageGsms =
                allMessages
                    .filter { it.hasGameStateMessage() }
                    .map { it.gameStateMessage }
                    .filter { gsm ->
                        gsm.annotationsList.any { AnnotationType.DamageDealt_af5a in it.typeList }
                    }
            assertSoftly {
                damageGsms shouldHaveSize 2
                damageGsms.map { it.turnInfo.step } shouldBe listOf(Step.FirstStrikeDamage_a2cb, Step.CombatDamage_a2cb)
                damageGsms.map { gsm ->
                    gsm.playersList.single { it.systemSeatNumber == OPPONENT_SEAT }.lifeTotal
                } shouldBe listOf(19, 18)
            }

            for (gsm in damageGsms) {
                val damage = gsm.annotationsList.single { AnnotationType.DamageDealt_af5a in it.typeList }
                damage.detailInt("damage") shouldBe 1
                val life = gsm.annotationsList.single { AnnotationType.ModifiedLife in it.typeList }
                life.detailInt("life") shouldBe -1
            }
        }

        session(
            "full combat turn cycle",
            deckList = COMBAT_DECK,
            validation = combatValidation,
            aiScript = singleAttackerAiScript,
        ) {
            val attackerIid = setupSingleAttacker()
            val startTurn = turn()

            val allMsgs =
                after {
                    // Declare attack, then resolve combat.
                    declareAttackers(listOf(attackerIid))
                    passThroughCombat(startTurn)
                }.messages
            assertSoftly {
                allMsgs.size shouldBeGreaterThanOrEqualTo 3
                assertGsIdChain(allMessages, context = "full combat turn cycle")
                assertAccumulatorConsistent("after full combat cycle")
            }
        }

        // ─── Iterative attacker toggle (echo back) ────────────────────────────

        session(
            "attacker selection echo declares recipient before acceptance",
            deckList = COMBAT_DECK,
            validation = combatValidation,
            aiScript = singleAttackerAiScript,
        ) {
            val attackerIid = setupSingleAttacker()

            allMessages.count { it.hasDeclareAttackersReq() } shouldBe 1

            // Send iterative toggle (DeclareAttackersResp only, no Submit)
            val echoMsgs = toggleAttackers(listOf(attackerIid))

            // Echo should contain a GSM with the toggled creature
            val echoGsm = echoMsgs.firstOrNull { it.hasGameStateMessage() }
            echoGsm.shouldNotBeNull()

            val gsm = echoGsm.gameStateMessage
            val objects = gsm.gameObjectsList
            objects.shouldNotBeEmpty()

            val attackerObj = objects.firstOrNull { it.instanceId == attackerIid } ?: error("Expected attacker object")
            assertSoftly {
                attackerObj.shouldNotBeNull()

                attackerObj.attackState shouldBe AttackState.Declared_a3a9
                attackerObj.attackInfo.targetId shouldBe 2
                attackerObj.isTapped shouldBe false
                attackerObj.blockState shouldBe BlockState.None_aa2d

                // Conformance: SendAndRecord, no pendingMessageCount
                gsm.update shouldBe GameStateUpdate.SendAndRecord
                gsm.pendingMessageCount shouldBe 0
            }

            // Echo should also contain a fresh DeclareAttackersReq
            val echoReq = echoMsgs.firstOrNull { it.hasDeclareAttackersReq() }
            echoReq.shouldNotBeNull()
            echoReq.msgId shouldBeGreaterThan echoMsgs.first { it.hasGameStateMessage() }.msgId

            // protocol: DeclareAttackersReq.echo
            // Conformance: committed attackers have selectedDamageRecipient set
            val echoAttacker =
                echoReq.declareAttackersReq.attackersList
                    .first { it.attackerInstanceId == attackerIid }
            echoAttacker.hasSelectedDamageRecipient().shouldBeTrue()
            echoAttacker.selectedDamageRecipient.type shouldBe DamageRecType.Player_a0e5

            // protocol: DeclareAttackersReq.qualified
            // Conformance: qualifiedAttackers never has selectedDamageRecipient
            val qualAttacker =
                echoReq.declareAttackersReq.qualifiedAttackersList
                    .first { it.attackerInstanceId == attackerIid }
            qualAttacker.hasSelectedDamageRecipient().shouldBeFalse()

            // Conformance: manaCost present (empty entry)
            echoReq.declareAttackersReq.manaCostCount shouldBeGreaterThan 0
        }

        session(
            "re-drive preserves iterative attacker selection",
            deckList = COMBAT_DECK,
            validation = combatValidation,
            aiScript = singleAttackerAiScript,
        ) {
            val attackerIid = setupSingleAttacker()
            toggleAttackers(listOf(attackerIid))
            drainSink()

            val prompt = allMessages.last { it.hasDeclareAttackersReq() }
            prompt.declareAttackersReq.attackersList
                .single { it.attackerInstanceId == attackerIid }
                .hasSelectedDamageRecipient()
                .shouldBeTrue()
            CopilotProposalService(bridge, SeatId(1)).propose(prompt).intent shouldBe "submit_attackers"
        }

        session(
            "unselected attacker without a damage recipient is rejected",
            deckList = COMBAT_DECK,
            validation = combatValidation,
            aiScript = singleAttackerAiScript,
        ) {
            val attackerIid = setupSingleAttacker()
            val before = messageSnapshot()

            send(
                submitWithGsId(declareAttackersResp(attackers = listOf(attackerIid))),
            )
            drainSink()

            val messages = messagesSince(before)
            val rejection = messages.single { it.type == GREMessageType.IllegalRequest }
            rejection.illegalRequestMessage.reason shouldBe FailureReason.UnexpectedMessage
            val rePrompt = messages.last { it.hasDeclareAttackersReq() }
            rePrompt.declareAttackersReq.attackersList
                .first { it.attackerInstanceId == attackerIid }
                .hasSelectedDamageRecipient()
                .shouldBeFalse()
        }

        session(
            "echo back deselect clears selectedDamageRecipient",
            deckList = COMBAT_DECK,
            validation = combatValidation,
            aiScript = singleAttackerAiScript,
        ) {
            val attackerIid = setupSingleAttacker()

            allMessages.lastOrNull { it.hasDeclareAttackersReq() }.shouldNotBeNull()

            // Select with an explicit damage recipient.
            val onMsgs = toggleAttackers(listOf(attackerIid))
            val onReq = onMsgs.first { it.hasDeclareAttackersReq() }.declareAttackersReq
            onReq.attackersList.map { it.hasSelectedDamageRecipient() } shouldBe listOf(true)

            // Deselect by omitting selectedDamageRecipient.
            // protocol: DeclareAttackersReq.resp-select
            val offMsgs = deselectAttackers(listOf(attackerIid))
            val offReq = offMsgs.first { it.hasDeclareAttackersReq() }.declareAttackersReq
            offReq.attackersList.map { it.hasSelectedDamageRecipient() } shouldBe listOf(false)
        }

        session(
            "echo back deselect restores state",
            deckList = COMBAT_DECK,
            validation = combatValidation,
            aiScript = singleAttackerAiScript,
        ) {
            val attackerIid = setupSingleAttacker()

            allMessages.count { it.hasDeclareAttackersReq() } shouldBe 1

            // Toggle ON
            toggleAttackers(listOf(attackerIid))

            // Deselect by omitting selectedDamageRecipient.
            val echoMsgs = deselectAttackers(listOf(attackerIid))

            val echoGsm = echoMsgs.firstOrNull { it.hasGameStateMessage() }
            echoGsm.shouldNotBeNull()

            val objects = echoGsm.gameStateMessage.gameObjectsList
            objects.shouldNotBeEmpty()

            val attackerObj = objects.firstOrNull { it.instanceId == attackerIid }
            attackerObj.shouldNotBeNull()
            attackerObj.attackState shouldBe AttackState.None_a3a9
        }

        session(
            "multi toggle before submit",
            deckList = COMBAT_DECK,
            validation = combatValidation,
            aiScript = multipleAttackersAiScript,
        ) {
            val attackerIids = setupMultipleAttackers()
            attackerIids.size shouldBeGreaterThanOrEqualTo 2
            val (iidA, iidB) = attackerIids

            val lifeBefore = ai.life
            val startTurn = turn()

            advanceToCombat()
            allMessages.lastOrNull { it.hasDeclareAttackersReq() }.shouldNotBeNull()

            // Select A.
            toggleAttackers(listOf(iidA))
            // Select B while retaining A.
            toggleAttackers(listOf(iidB))
            // Deselect A.
            deselectAttackers(listOf(iidA))

            // Submit with B only
            submitAttackers()

            passThroughCombat(startTurn)

            // B is 1/1 Raging Goblin → 1 damage (not 2)
            ai.life shouldBe lifeBefore - 1
        }

        session(
            "toggle then submit deals damage",
            deckList = COMBAT_DECK,
            validation = combatValidation,
            aiScript = singleAttackerAiScript,
        ) {
            val attackerIid = setupSingleAttacker()

            val lifeBefore = ai.life
            val startTurn = turn()

            // Verify DeclareAttackersReq was sent with our creature
            val daReq = checkNotNull(allMessages.lastOrNull { it.hasDeclareAttackersReq() }) { "Should receive DeclareAttackersReq" }
            val eligible = daReq.declareAttackersReq.attackersList.map { it.attackerInstanceId }
            eligible.count { it == attackerIid } shouldBe 1

            // Toggle creature ON (iterative DeclareAttackersResp)
            toggleAttackers(listOf(attackerIid))

            // Send SubmitAttackersReq (type-only, no payload) — the client's
            // "Done" button.
            val postSubmit = after { submitAttackers() }.messages

            // The attacker must carry both halves of combat state in the diff:
            // tapped, and marked as attacking.
            val attackerObj =
                postSubmit
                    .allGameObjects()
                    .first { it.instanceId == attackerIid && it.attackState == AttackState.Attacking }
            attackerObj.isTapped.shouldBeTrue()

            passThroughCombat(startTurn)

            // Verify AI took damage — Raging Goblin 1/1 unblocked = 1 damage
            ai.life shouldBeLessThan lifeBefore
        }

        session(
            "attack all then submit deals damage",
            deckList = COMBAT_DECK,
            validation = combatValidation,
            aiScript = singleAttackerAiScript,
        ) {
            setupSingleAttacker()

            val lifeBefore = ai.life
            val startTurn = turn()

            // Verify DeclareAttackersReq was sent
            allMessages.count { it.hasDeclareAttackersReq() } shouldBe 1

            // Send "Attack All" (DeclareAttackersResp with auto_declare=true)
            declareAllAttackers()

            // Send "Done" (SubmitAttackersReq, empty)
            submitAttackers()

            passThroughCombat(startTurn)

            // Verify AI took damage
            ai.life shouldBeLessThan lifeBefore
        }

        session(
            "declare no attackers skips combat",
            deckList = COMBAT_DECK,
            validation = combatValidation,
            aiScript = singleAttackerAiScript,
        ) {
            setupSingleAttacker()

            // Verify we got DeclareAttackersReq
            allMessages.lastOrNull { it.hasDeclareAttackersReq() }.shouldNotBeNull()

            // Declare no attackers — should advance past combat
            val messages = after { declareNoAttackers() }.messages
            assertSoftly {
                messages.shouldNotBeEmpty()
                assertAccumulatorConsistent("after declining combat")
                isGameOver().shouldBeFalse()
            }
        }

        // ─── Assign damage (multi-blocker / trample) ──────────────────────────

        session(
            "trample damage assignment sends AssignDamageReq and completes combat",
            puzzleFile = "data/puzzles/trample-damage-assign.pzl",
            validation = combatValidation,
            aiScript =
                listOf(
                    ScriptedAction.DeclareNoAttackers,
                    ScriptedAction.Block(
                        mapOf(
                            "Grizzly Bears" to "Charging Monstrosaur",
                            "Runeclaw Bear" to "Charging Monstrosaur",
                        ),
                    ),
                    ScriptedAction.PassPriority,
                ),
        ) {
            val creatures = humanBattlefieldCreatures()
            creatures shouldHaveSize 1 // Charging Monstrosaur — the trample attacker
            val dreadmawIid = creatures.first().first

            // Pass to combat → DeclareAttackersReq
            passUntil(maxPasses = 5) { allMessages.any { it.hasDeclareAttackersReq() } }.shouldBeTrue()
            allMessages.count { it.hasDeclareAttackersReq() } shouldBe 1

            // Attack. After submit, engine processes AI blockers → COMBAT_DAMAGE →
            // WPC.assignCombatDamage blocks on dedicated future; the runtime horizon
            // resumes through checkPendingDamageAssignment and sends AssignDamageReq.
            declareAttackers(listOf(dreadmawIid))
            passUntil(maxPasses = 4) { allMessages.any { it.hasAssignDamageReq() } }.shouldBeTrue()

            // AssignDamageReq should be in messages (sent before session lock released)
            val assignReq = allMessages.lastOrNull { it.hasAssignDamageReq() }
            assignReq.shouldNotBeNull()

            val req = assignReq.assignDamageReq
            req.damageAssignersCount shouldBeGreaterThan 0

            val assigner = req.damageAssignersList.first()
            assigner.totalDamage shouldBe 5 // Charging Monstrosaur 5/5
            withClue("trample assigners carry no canIgnoreBlockers") { assigner.canIgnoreBlockers.shouldBeFalse() }

            // Blocker slots: minDamage=lethal(2), assignedDamage=lethal(2)
            // Defender slot: no minDamage, maxDamage=overflow(1), assignedDamage=overflow(1)
            val blockerSlots = assigner.assignmentsList.filter { it.minDamage > 0 }
            val defenderSlot = assigner.assignmentsList.find { it.minDamage == 0 && it.maxDamage > 0 }

            // protocol: AssignDamageReq.blocker-slots
            blockerSlots.size shouldBe 2
            blockerSlots.forEach {
                it.minDamage shouldBe 2
                it.assignedDamage shouldBe 2
            }

            assertSoftly {
                defenderSlot.shouldNotBeNull()
                // protocol: AssignDamageReq.trample-slot
                defenderSlot.instanceId shouldBe OPPONENT_SEAT
                defenderSlot.maxDamage shouldBe 1 // 5 - 2 - 2 = 1 overflow
                defenderSlot.assignedDamage shouldBe 1
            }

            // Send back the pre-filled assignments (lethal to blockers + overflow to defender)
            val responseAssignments =
                assigner.assignmentsList.map {
                    it.instanceId to it.assignedDamage
                }

            val confirmation =
                after { assignDamage(listOf(assigner.instanceId to responseAssignments)) }
                    .messages
                    .firstOrNull { it.type == GREMessageType.AssignDamageConfirmation_695e }
            confirmation.shouldNotBeNull()
            confirmation.messageCase shouldBe GREToClientMessage.MessageCase.MESSAGE_NOT_SET

            // 1 trample overflow to AI at 1 life → game should end
            if (!isGameOver()) passThroughCombat()
        }

        session(
            "single blocker does not trigger AssignDamageReq",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanbattlefield=Mountain;Mountain;Mountain;Mountain;Mountain;Raging Goblin;Raging Goblin;Raging Goblin
                humanlibrary=Mountain;Mountain;Mountain;Mountain;Mountain
                aibattlefield=Forest;Grizzly Bears
                ailibrary=Forest;Forest;Forest;Forest;Forest
                """,
            turns = 10,
            validation = combatValidation,
            aiScript =
                listOf(
                    ScriptedAction.DeclareNoAttackers,
                    ScriptedAction.Block(mapOf("Grizzly Bears" to "Raging Goblin")),
                    ScriptedAction.PassPriority,
                ),
        ) {
            val creatures = humanBattlefieldCreatures()
            creatures shouldHaveSize 3 // 3× Raging Goblin from the puzzle state
            val attackerIid = creatures.first().first

            passUntil(maxPasses = 5) { allMessages.any { it.hasDeclareAttackersReq() } }.shouldBeTrue()

            declareAttackers(listOf(attackerIid))

            passThroughCombat()

            val assignReq = allMessages.firstOrNull { it.hasAssignDamageReq() }
            assignReq.shouldBeNull()

            isGameOver().shouldBeFalse()
        }

        session(
            "trampler blocked by one creature it cannot kill deals all its damage to it without AssignDamageReq",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanbattlefield=Charging Monstrosaur
                humanlibrary=Island;Island;Island
                aibattlefield=Colossal Dreadmaw
                ailibrary=Forest;Forest;Forest
                """,
            validation = combatValidation,
            aiScript =
                listOf(
                    ScriptedAction.Block(mapOf("Colossal Dreadmaw" to "Charging Monstrosaur")),
                    ScriptedAction.PassPriority,
                ),
        ) {
            val attackerIid = humanBattlefieldCreatures().single().first
            val blockerIid = instanceIdOf("Colossal Dreadmaw", ai)

            passUntil(maxPasses = 5) { allMessages.any { it.hasDeclareAttackersReq() } }.shouldBeTrue()
            declareAttackers(listOf(attackerIid))
            passThroughCombat()

            // 5 damage cannot reach the 6/6's lethal damage, so the only legal division is all of it to the blocker.
            val attackerDamage =
                allMessages
                    .filter { it.hasGameStateMessage() }
                    .flatMap { it.gameStateMessage.annotationsList }
                    .filter { AnnotationType.DamageDealt_af5a in it.typeList && it.affectorId == attackerIid }
            assertSoftly {
                allMessages.firstOrNull { it.hasAssignDamageReq() }.shouldBeNull()
                attackerDamage.map { it.affectedIdsList.single() to it.detailInt("damage") } shouldBe listOf(blockerIid to 5)
                ai.life shouldBe 20
            }
        }

        // A lone blocker whose lethal damage is below the trampler's damage leaves a choice: still asked.
        for ((attackers, blocker, lethal) in listOf(
            Triple("Charging Monstrosaur", "Grizzly Bears", 2),
            Triple("Charging Monstrosaur|Id:501;Basilisk Collar|AttachedTo:501", "Colossal Dreadmaw", 1),
        )) {
            session(
                "trampler ($attackers) blocked only by $blocker is asked to divide its damage",
                puzzle = """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20

                    humanbattlefield=$attackers
                    humanlibrary=Island;Island;Island
                    aibattlefield=$blocker
                    ailibrary=Forest;Forest;Forest
                    """,
                validation = combatValidation,
                aiScript =
                    listOf(
                        ScriptedAction.Block(mapOf(blocker to "Charging Monstrosaur")),
                        ScriptedAction.PassPriority,
                    ),
            ) {
                val attackerIid = humanBattlefieldCreatures().single().first

                passUntil(maxPasses = 5) { allMessages.any { it.hasDeclareAttackersReq() } }.shouldBeTrue()
                declareAttackers(listOf(attackerIid))
                passUntil(maxPasses = 4) { allMessages.any { it.hasAssignDamageReq() } }.shouldBeTrue()

                val assigner =
                    allMessages
                        .last { it.hasAssignDamageReq() }
                        .assignDamageReq.damageAssignersList
                        .single()
                assertSoftly {
                    assigner.assignmentsList.map { it.minDamage to it.maxDamage } shouldBe listOf(lethal to 0, 0 to 5 - lethal)
                    assigner.assignmentsList.last().instanceId shouldBe OPPONENT_SEAT
                }
                assignDamage(listOf(assigner.instanceId to assigner.assignmentsList.map { it.instanceId to it.assignedDamage }))
                passThroughCombat()
                ai.life shouldBe 20 - (5 - lethal)
            }
        }

        // ─── Zero-blocker runtime continuation ───────────────────────────────

        session(
            "zero blockers continue through the next engine horizon without DeclareBlockersReq",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanbattlefield=Plains;Plains
                humanlibrary=Plains;Plains;Plains;Plains;Plains
                aibattlefield=Mountain;Mountain;Raging Goblin;Raging Goblin
                ailibrary=Mountain;Mountain;Mountain;Mountain;Mountain
                """,
            turns = 10,
            validation = combatValidation,
            aiScript =
                listOf(
                    ScriptedAction.Attack(listOf("Raging Goblin")),
                    ScriptedAction.PassPriority,
                ),
        ) {
            after {
                // Pass through human turn into AI combat; the engine publishes
                // the next combat horizon without caller-side progression.
                passPriority()
                passThroughCombat()
            }.expectNoDeclareBlockersReq()

            allMessages.count { it.hasDeclareBlockersReq() } shouldBe 0
            // Game should still be running (not stuck)
            isGameOver().shouldBeFalse()
        }

        // ─── AI combat opponent-turn priority ─────────────────────────────────

        // Puzzle: AI's turn at COMBAT_DECLARE_ATTACKERS. AI has a Raging Goblin
        // marked |Attacking|Tapped. Human has Burst Lightning + untapped Mountain.
        // The client should get an ActionsAvailableReq for the instant instead
        // of silently continuing through combat damage.
        session(
            "AI combat grants priority when human has castable instant",
            puzzle =
                """
                [metadata]
                Name:AI Combat AutoPass
                Goal:Win
                Turns:3
                Difficulty:Easy
                Description:AI attacks while human has instant in hand

                [state]
                ActivePlayer=AI
                ActivePhase=COMBAT_DECLARE_ATTACKERS
                HumanLife=20
                AILife=20

                humanhand=Burst Lightning
                humanbattlefield=Mountain
                humanlibrary=Mountain;Mountain;Mountain
                aibattlefield=Raging Goblin|Attacking|Tapped;Mountain
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
            validation = combatValidation,
            timeout = 30.seconds,
        ) {
            val aiTurnAars = aiTurnActionsAvailableReqs(allMessages)

            assertSoftly {
                aiTurnAars.size shouldBe 1
                aiTurnAars
                    .flatMap { it.actionsAvailableReq.actionsList }
                    .count { it.actionType == ActionType.Cast } shouldBe 1
                human.life shouldBe 20
            }
        }
    })
