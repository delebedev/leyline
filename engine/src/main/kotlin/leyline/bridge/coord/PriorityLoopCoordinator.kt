package leyline.bridge.coord

import forge.game.Game
import forge.game.GameEntity
import forge.game.GameObject
import forge.game.IEntityMap
import forge.game.card.Card
import forge.game.card.CardCollectionView
import forge.game.combat.Combat
import forge.game.combat.CombatUtil
import forge.game.phase.PhaseType
import forge.game.player.Player
import forge.game.spellability.SpellAbility
import leyline.bridge.PriorityActionCandidates
import leyline.bridge.findCard
import leyline.bridge.handoff.BlockingInteractionRuntime
import leyline.bridge.handoff.CastChoices
import leyline.bridge.handoff.DamageAssignmentGate
import leyline.bridge.handoff.GameActionBridge
import leyline.bridge.handoff.OwnerContext
import leyline.bridge.handoff.PendingActionKind
import leyline.bridge.handoff.PendingActionState
import leyline.bridge.handoff.PlayerAction
import leyline.bridge.handoff.RuntimeHorizonMode
import leyline.bridge.handoff.SynchronizationContinuation
import leyline.bridge.handoff.SynchronizationPresentation
import leyline.bridge.resolveAttackDefender
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.ForgePlayerId
import leyline.bridge.types.PriorityDecision
import leyline.game.data.KeywordAbilityIds
import org.slf4j.LoggerFactory
import kotlin.collections.iterator

/**
 * Owns the engine-thread priority loop and the combat callbacks.
 *
 * Priority, combat declarations, and damage assignment block the engine thread
 * on [GameActionBridge], not [leyline.bridge.handoff.InteractivePromptBridge].
 * Optional attack-cost callbacks consume the alternatives retained by the
 * declaration without publishing another interaction.
 *
 * See `PlayerController`'s KDoc for the coordinator pattern.
 */
class PriorityLoopCoordinator(
    private val owner: OwnerContext,
    private val game: Game,
    private val player: Player,
    private val actionBridge: GameActionBridge,
    private val priorityPolicy: PriorityPolicyRuntime,
    private val runtimeHorizonMode: RuntimeHorizonMode,
    private val smartPhaseSkip: Boolean,
    private val spellExecutor: SpellExecutor,
    /** Concedes for the players who left the table; true when Forge still has to remove one. */
    private val concedeLeavers: () -> Boolean,
    interactionRuntime: BlockingInteractionRuntime,
    promptDeadlines: Boolean,
) {
    private val log = LoggerFactory.getLogger(PriorityLoopCoordinator::class.java)
    private val damageAssignmentGate = DamageAssignmentGate(actionBridge, interactionRuntime, promptDeadlines)
    private var pendingAttackAlternativeByAttacker: Map<ForgeCardId, Int> = emptyMap()

    private val steps = StepPriority()
    private val ownStack = OwnStackPriority()

    /** The player's last window closed on a mana ability or a recheck, not a pass; the next one stays visible. */
    private var keepNextVisible = false
    private var submittedCast: Pair<SpellAbility, CastChoices>? = null
    private var teamBlockCombat: Combat? = null
    private val teamBlockSubmissions = mutableMapOf<Int, PlayerAction.DeclareBlockers>()

    private fun observePriority(priorityCandidates: PriorityActionCandidates): PriorityWindowObservation {
        val handler = game.phaseHandler
        val isOwnTurn = handler.isPlayerTurn(player)
        val promptJustResolved = actionBridge.prioritySignal?.consumePromptResolved() == true
        val hasAction = priorityCandidates.hasLegalNonManaAction(player, isOwnTurn)
        val stepStop = steps.reason(player, priorityCandidates, hasAction)
        return PriorityWindowObservation(
            isOwnTurn = isOwnTurn,
            turn = handler.turn,
            playerId = player.id,
            stopOwnerId = player.controllingPlayer?.takeIf { player.isControlled }?.id ?: player.id,
            stack = game.stack.map { PriorityStackObject(it.id, it.activatingPlayer.id) },
            phase = handler.phase,
            smartPhaseSkip = smartPhaseSkip,
            promptJustResolved = promptJustResolved,
            stackEmpty = game.stack.isEmpty,
            forceVisible = keepNextVisible,
            smartStop =
                when {
                    canSacrificeBlocker(player, priorityCandidates) -> SmartStop.SACRIFICE_BLOCKER
                    game.stack.firstOrNull()?.activatingPlayer == player -> ownStack.reason(player, priorityCandidates)
                    else -> stepStop
                },
            hasMeaningfulAction = hasAction,
            onlySpells =
                isOwnTurn &&
                    handler.phase == PhaseType.COMBAT_BEGIN &&
                    game.stack.isEmpty &&
                    priorityCandidates.hasOnlyUnrestrictedSpells(player),
        )
    }

    /**
     * Main priority window entry point. Notify state, block until the client
     * responds, translate the response into a Forge [SpellAbility] (or null
     * for pass). A mana ability resolves here and returns an empty choice, so
     * Forge's priority loop gives the same player priority again after state-based
     * actions and pending triggers, such as a death trigger from a sacrifice cost
     * (CR 117.5), instead of when the player next passes.
     */
    fun chooseSpellAbility(): List<SpellAbility>? {
        if (leaverConceded()) return emptyList()
        val handler = game.phaseHandler

        if (actionBridge.autoPassUntilEndOfTurn) {
            actionBridge.setAutoPassUntilEndOfTurn(false)
            priorityPolicy.requestTurnYield(handler.turn)
        }

        val priorityCandidates = PriorityActionCandidates.query(game, player)
        actionBridge.consumeSynchronizationContinuation()
        val decision = priorityPolicy.classifyPriorityWindow(observePriority(priorityCandidates))
        keepNextVisible = false
        val skipped = decision is PriorityWindowDecision.Skip
        if (skipped) {
            priorityPolicy.recordDecision(game, PriorityDecision.Skip(decision.reason))
        }
        var mode =
            when (decision) {
                is PriorityWindowDecision.Present -> decision.mode
                is PriorityWindowDecision.Skip -> PriorityWindowMode.SyncOnly
            }
        if (mode == PriorityWindowMode.SyncOnly && runtimeHorizonMode == RuntimeHorizonMode.Direct) {
            if (skipped) return null
            mode = PriorityWindowMode.Visible
        }
        owner.notifyStateChanged()

        val state =
            PendingActionState(
                phase = handler.phase?.name ?: "UNKNOWN",
                turn = handler.turn,
                activePlayerId = handler.playerTurn?.id ?: -1,
                priorityPlayerId = player.id,
                kind = if (mode == PriorityWindowMode.SyncOnly) PendingActionKind.SYNC_ONLY else PendingActionKind.PRIORITY,
                synchronizationPresentation =
                    if (skipped) SynchronizationPresentation.PhaseTransition else SynchronizationPresentation.StateOnly,
                synchronizationContinuation =
                    if (skipped) {
                        SynchronizationContinuation.Reevaluate
                    } else {
                        synchronizationContinuation(
                            mode = mode,
                            stackEmpty = game.stack.isEmpty,
                            autoResolve = (decision as PriorityWindowDecision.Present).autoResolve,
                        )
                    },
                stackSize = game.stack.size(),
            )
        val action = actionBridge.awaitAction(state, priorityCandidates.takeIf { mode == PriorityWindowMode.Visible })
        actionBridge.armSynchronizationContinuation(state.synchronizationContinuation)
        when (action) {
            is PlayerAction.PassPriority -> {
                priorityPolicy.actionCompleted(true)
                return if (concedeLeavers()) emptyList() else null
            }
            is PlayerAction.Recheck -> {
                keepNextVisible = true
                return emptyList()
            }
            is PlayerAction.EndTurn -> {
                priorityPolicy.actionCompleted(true)
                priorityPolicy.requestTurnYield(handler.turn)
                return null
            }
            is PlayerAction.CastSpell -> return submitCast(action)
            is PlayerAction.ActivateAbility -> return spellExecutor.activateAbility(
                action.cardId,
                action.abilityId,
                action.targets,
                action.ability,
            )
            is PlayerAction.ActivateMana -> return activateMana(action)
            is PlayerAction.PlayLand -> return spellExecutor.playLand(action.cardId, action.ability)
            is PlayerAction.DeclareAttackers,
            is PlayerAction.DeclareBlockers,
            -> return null
        }
    }

    private fun activateMana(action: PlayerAction.ActivateMana): List<SpellAbility> {
        val success = spellExecutor.activateMana(action.cardId, action.abilityId, action.selectedColor, action.ability)
        if (success) {
            // CR 117.4: an activated ability is an action, so players must pass in succession again.
            // Forge resets its pass sequence only for an ability its own loop plays.
            game.phaseHandler.setPriority(player)
        } else {
            log.debug("Mana activation failed for card {}", action.cardId.value)
        }
        priorityPolicy.actionCompleted(success)
        keepNextVisible = true
        return emptyList()
    }

    private fun submitCast(cast: PlayerAction.CastSpell): List<SpellAbility>? =
        spellExecutor
            .castSpell(cast.cardId, cast.abilityId, cast.targets, cast.ability)
            ?.also { submittedCast = it.single() to cast.choices }

    /** The choices submitted with [ability], which Forge plays next. */
    internal fun takeCastChoices(ability: SpellAbility): CastChoices =
        submittedCast.also { submittedCast = null }?.takeIf { it.first === ability }?.second ?: CastChoices()

    internal fun actionCompleted(success: Boolean) = priorityPolicy.actionCompleted(success)

    companion object {
        internal fun synchronizationContinuation(
            mode: PriorityWindowMode,
            stackEmpty: Boolean,
            autoResolve: Boolean,
        ): SynchronizationContinuation =
            when {
                mode != PriorityWindowMode.SyncOnly || stackEmpty -> SynchronizationContinuation.Reevaluate
                autoResolve -> SynchronizationContinuation.AllowSyncOnly
                else -> SynchronizationContinuation.RequireVisible
            }
    }

    private var submittedAttack: PlayerAction.DeclareAttackers? = null
    private var restoreAttack = false

    fun retryAttackDeclaration() {
        restoreAttack = true
    }

    fun declareAttackers(
        attacker: Player,
        combat: Combat,
    ) {
        // protocol: Priority.yield-skips-attack
        // Only when attacking with nothing is legal: Forge asks again after an invalid declaration.
        val retry = submittedAttack.takeIf { restoreAttack }
        restoreAttack = false
        submittedAttack = null
        if (retry == null &&
            attacker == player &&
            priorityPolicy.yieldsTurn(game.phaseHandler.turn) &&
            CombatUtil.validateAttackers(combat)
        ) {
            log.info("declareAttackers: {} yielded the turn, no attackers", attacker.name)
            return
        }
        log.info("declareAttackers: waiting for {}", attacker.name)
        owner.notifyStateChanged()
        pendingAttackAlternativeByAttacker = emptyMap()

        val state =
            PendingActionState(
                phase = "COMBAT_DECLARE_ATTACKERS",
                turn = game.phaseHandler.turn,
                activePlayerId = attacker.id,
                priorityPlayerId = attacker.id,
                kind = PendingActionKind.DECLARE_ATTACKERS,
                combatant = ForgePlayerId(attacker.id),
                retryAttack = retry,
            )
        when (val action = actionBridge.awaitAction(state)) {
            is PlayerAction.DeclareAttackers -> {
                submittedAttack = action
                pendingAttackAlternativeByAttacker = action.attackAlternativeByAttacker
                val fallbackDefender = resolveAttackDefender(game, attacker, action.defender)
                for (cardId in action.attackerIds) {
                    val card = findCard(game, cardId) ?: continue
                    // The declaring seat may be another player's chooser; only the attacking player's creatures attack.
                    if (card.controller != attacker || !CombatUtil.canAttack(card)) continue
                    val defender =
                        action.defenderByAttacker[cardId]?.let { resolveAttackDefender(game, attacker, it) }
                            ?: fallbackDefender
                            ?: continue
                    combat.addAttacker(card, defender)
                }
            }
            is PlayerAction.PassPriority -> if (actionBridge.playerLeft) declareRequiredAttackers(combat)
            else -> {}
        }
    }

    /** True when somebody who left just conceded: Forge has to check state-based actions before anyone acts. */
    private fun leaverConceded(): Boolean {
        actionBridge.recheckStarted()
        return concedeLeavers()
    }

    /** Forge asks again until the declaration is legal, so one for a player who left meets every attack requirement. */
    private fun declareRequiredAttackers(combat: Combat) {
        if (CombatUtil.validateAttackers(combat)) return
        combat.attackConstraints.legalAttackers.left
            .forEach(combat::addAttacker)
    }

    fun enlistAttackers(attackers: List<Card>): List<Card> = consumeAttackAlternative(attackers, KeywordAbilityIds.ENLIST)

    fun exertAttackers(attackers: List<Card>): List<Card> = consumeAttackAlternative(attackers, KeywordAbilityIds.EXERT)

    private fun consumeAttackAlternative(
        attackers: List<Card>,
        alternative: Int,
    ): List<Card> {
        val selected = pendingAttackAlternativeByAttacker
        // Forge queries Exert before Enlist; each callback retires only its own choices.
        pendingAttackAlternativeByAttacker = selected.filterValues { it != alternative }
        return attackers.filter { card -> selected[ForgeCardId(card.id)] == alternative }
    }

    fun declareBlockers(
        defender: Player,
        combat: Combat,
    ) {
        val joint = defender.sharedTeam.size > 1
        if (teamBlockCombat !== combat) {
            teamBlockSubmissions.clear()
            teamBlockCombat = combat.takeIf { joint }
        }
        val prior = teamBlockSubmissions.remove(defender.id)
        val retained =
            prior?.blockAssignments.orEmpty().flatMap { (blockerId, attackers) ->
                val blocker = findCard(game, blockerId) ?: return@flatMap emptyList()
                attackers.mapNotNull { attackerId ->
                    findCard(game, attackerId)?.takeIf { combat.isBlocking(blocker, it) }?.let { it to blocker }
                }
            }
        // Forge retained another legal part of this team's draft. Take this player's rows
        // out while they edit so those blockers have their normal available block slots.
        retained.forEach { (attacker, blocker) -> combat.removeBlockAssignment(attacker, blocker) }
        val retry =
            prior?.copy(
                blockAssignments =
                    retained.groupBy({ ForgeCardId(it.second.id) }, { ForgeCardId(it.first.id) }),
                submission = prior.submission.takeIf { retained.size < prior.blockAssignments.values.sumOf(List<ForgeCardId>::size) },
            )
        log.info("declareBlockers: waiting for {}", defender.name)
        owner.notifyStateChanged()

        val state =
            PendingActionState(
                phase = "COMBAT_DECLARE_BLOCKERS",
                turn = game.phaseHandler.turn,
                activePlayerId = defender.id,
                priorityPlayerId = defender.id,
                kind = PendingActionKind.DECLARE_BLOCKERS,
                combatant = ForgePlayerId(defender.id),
                retryBlock = retry,
            )
        var next = state
        while (true) {
            val proposal =
                when (val action = actionBridge.awaitAction(next)) {
                    is PlayerAction.DeclareBlockers -> action
                    is PlayerAction.PassPriority -> {
                        retained.forEach { (attacker, blocker) -> combat.addBlocker(attacker, blocker) }
                        return
                    }
                    else -> continue
                }
            val named =
                proposal.blockAssignments.flatMap { (blocker, attackers) ->
                    attackers.map {
                        findCard(game, it) to
                            findCard(game, blocker)
                    }
                }
            val pairs =
                named.mapNotNull { (attacker, blocker) ->
                    if (blocker?.controller == defender && attacker != null && combat.isAttacking(attacker)) attacker to blocker else null
                }
            val refused = if (pairs.size == named.size) combat.addAcceptedBlocks(pairs) else pairs
            val validPairs = pairs.size == named.size && refused.isEmpty()
            if (validPairs && CombatUtil.validateBlocks(combat, defender) == null) {
                if (joint) teamBlockSubmissions[defender.id] = proposal
                return
            }

            // Declaration does not fire block triggers until this callback returns.
            // Undo only this proposal before publishing the next declaration window.
            for ((attacker, blocker) in pairs - refused.toSet()) combat.removeBlockAssignment(attacker, blocker)
            log.info("declareBlockers: rejected completed declaration for {}", defender.name)
            owner.notifyStateChanged()
            next = state.copy(retryBlock = retry?.copy(submission = null))
        }
    }

    /** Asks whether [attacker] assigns its combat damage as though it weren't blocked; see [DamageAssignmentGate.awaitIgnoreBlockers]. */
    fun promptToIgnoreBlockers(
        attacker: Card,
        blockers: CardCollectionView,
        damageDealt: Int,
        defender: GameEntity?,
        forgeDivision: () -> Map<Card?, Int>?,
    ): Boolean = damageAssignmentGate.awaitIgnoreBlockers(attacker, blockers, damageDealt, defender, forgeDivision)

    /** The division an earlier damage answer left for [attacker], or null. */
    fun takeCachedCombatDamage(
        attacker: Card,
        blockers: CardCollectionView,
    ): MutableMap<Card?, Int>? = damageAssignmentGate.takeCached(attacker, blockers)

    /**
     * Prompt for manual combat damage distribution and block the engine thread
     * on a dedicated future. [fallback] is invoked when the future times out or
     * errors — the caller is expected to pass the matching `super` call so the
     * engine continues with the default assignment.
     */
    fun promptForCombatDamage(
        attacker: Card,
        blockers: CardCollectionView,
        damageDealt: Int,
        defender: GameEntity?,
        dividesAsChosen: Boolean = false,
        fallback: () -> MutableMap<Card?, Int>?,
    ): MutableMap<Card?, Int>? =
        damageAssignmentGate.await(
            attacker = attacker,
            blockers = blockers,
            damageDealt = damageDealt,
            defender = defender,
            dividesAsChosen = dividesAsChosen,
            fallback = fallback,
        )
}

internal enum class PriorityWindowMode { Visible, SyncOnly, Skip }

/**
 * Adds the (attacker, blocker) [pairs] Forge accepts and returns the ones it refuses.
 *
 * Forge checks each block against the ones already made (a creature blocking a Lure attacker may
 * then block others), so this adds the pairs it accepts until none is left, whatever order the
 * player picked them in.
 */
internal fun Combat.addAcceptedBlocks(pairs: List<Pair<Card, Card>>): List<Pair<Card, Card>> {
    var pending = pairs
    while (pending.isNotEmpty()) {
        val (now, later) = pending.partition { (attacker, blocker) -> CombatUtil.canBlock(attacker, blocker, this) }
        if (now.isEmpty()) break
        for ((attacker, blocker) in now) addBlocker(attacker, blocker)
        pending = later
    }
    return pending
}

/** A copy to try a declaration on, over the same cards and players. */
internal fun Combat.copyInSameGame(): Combat {
    val game = attackingPlayer.game
    return Combat(
        this,
        object : IEntityMap {
            override fun getGame(): Game = game

            override fun map(o: GameObject?): GameObject? = o
        },
    )
}
