package leyline.copilot

import forge.ai.AiCostDecision
import forge.ai.ComputerUtilCard
import forge.ai.ComputerUtilCost
import forge.ai.ComputerUtilMana
import forge.ai.PlayerControllerAi
import forge.ai.SpellApiToAi
import forge.ai.simulation.GameStateEvaluator
import forge.card.ColorSet
import forge.card.MagicColor
import forge.card.mana.ManaCost
import forge.card.mana.ManaCostShard
import forge.game.Game
import forge.game.GameActionUtil
import forge.game.GameObject
import forge.game.ability.AbilityKey
import forge.game.ability.AbilityUtils
import forge.game.ability.ApiType
import forge.game.ability.effects.CharmEffect
import forge.game.card.Card
import forge.game.card.CardCollection
import forge.game.card.CardLists
import forge.game.card.CounterEnumType
import forge.game.combat.Combat
import forge.game.cost.Cost
import forge.game.cost.CostAdjustment
import forge.game.cost.CostDiscard
import forge.game.cost.CostExile
import forge.game.cost.CostPart
import forge.game.cost.CostRemoveAnyCounter
import forge.game.cost.CostRemoveCounter
import forge.game.cost.CostReturn
import forge.game.cost.CostSacrifice
import forge.game.cost.CostTapType
import forge.game.keyword.Keyword
import forge.game.mana.ManaCostBeingPaid
import forge.game.phase.PhaseType
import forge.game.player.Player
import forge.game.player.PlayerActionConfirmMode
import forge.game.player.PlayerController.BinaryChoiceType
import forge.game.spellability.AbilitySub
import forge.game.spellability.LandAbility
import forge.game.spellability.OptionalCostValue
import forge.game.spellability.SpellAbility
import forge.game.spellability.TargetChoices
import forge.game.trigger.WrappedAbility
import forge.game.zone.ZoneType
import forge.util.collect.FCollection
import leyline.bridge.ActionManaCosts
import leyline.bridge.AutomaticPayer
import leyline.bridge.aiPaysUnlessCost
import leyline.bridge.coord.copyInSameGame
import leyline.bridge.forge.PlayerController
import leyline.bridge.getAllCastableAbilities
import leyline.bridge.getNonManaActivatedAbilities
import leyline.bridge.handoff.ForgeQuestion
import leyline.bridge.handoff.OneShotPayCostsWindowKind
import leyline.bridge.handoff.PayCostsRouteKind
import leyline.bridge.interaction.ForgeMessages
import leyline.bridge.types.InstanceId
import leyline.bridge.types.ManaColorMapping
import leyline.bridge.types.SeatId
import leyline.bridge.types.StaticChoiceIds
import leyline.game.codes.CounterTypes
import leyline.game.data.KeywordAbilityIds
import leyline.game.mapping.PromptIds
import leyline.game.state.AbilityRegistry
import leyline.game.state.GameBridge
import org.slf4j.LoggerFactory
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AllowCancel
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionType
import wotc.mtgo.gre.external.messaging.Messages.CounterPair
import wotc.mtgo.gre.external.messaging.Messages.DeclareAttackersReq
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.ManaColor
import wotc.mtgo.gre.external.messaging.Messages.NumericInputReq
import wotc.mtgo.gre.external.messaging.Messages.NumericInputType
import wotc.mtgo.gre.external.messaging.Messages.OptionContext
import wotc.mtgo.gre.external.messaging.Messages.SelectAction
import wotc.mtgo.gre.external.messaging.Messages.SelectNReq
import wotc.mtgo.gre.external.messaging.Messages.SelectTargetsReq
import wotc.mtgo.gre.external.messaging.Messages.SelectionContext
import wotc.mtgo.gre.external.messaging.Messages.StaticList

@Suppress("ReturnCount")
private fun effectCostContexts(
    bridge: GameBridge,
    seatId: SeatId,
    seatPlayer: Player,
    msg: GREToClientMessage,
): List<EffectCostContext> {
    if (!msg.hasPayCostsReq() || !msg.payCostsReq.hasEffectCostReq()) return emptyList()
    if (msg.payCostsReq.effectCostReq.costSelection.idsCount == 0) return emptyList()

    val kind =
        bridge.cutCoordinator
            .promptRuntimes(seatId)
            .currentOneShotPayCosts()
            ?.takeIf { it.windowKind == OneShotPayCostsWindowKind.Select }
            ?.kind
    val sourceId =
        msg.prompt.parametersList
            .firstOrNull { it.parameterName == "CardId" }
            ?.numberValue
            ?: return emptyList()
    val source = bridge.getForgeCardId(InstanceId(sourceId))?.let(bridge::findCard)
    payingTrigger(bridge, sourceId, source)
        ?.let { trigger -> selectableCostParts(trigger, kind) + steps(trigger).flatMap { selectableUnlessCostParts(it, kind) } }
        ?.takeIf { it.isNotEmpty() }
        ?.let { return it }
    if (source == null) return emptyList()
    // A hydrated game's stack can hold imported abilities, so a sorcery-speed spell is rebuilt without a timing check.
    val abilities =
        getAllCastableAbilities(source, seatPlayer, checkTiming = false) + getNonManaActivatedAbilities(source, seatPlayer)
    return abilities
        .distinctBy { it.id }
        .flatMap { sa ->
            sa.activatingPlayer = seatPlayer
            listOf(sa) +
                GameActionUtil.getOptionalCostValues(sa).map { optional ->
                    GameActionUtil.addOptionalCosts(sa, listOf(optional))
                }
        }.flatMap { selectableCostParts(it, kind) }
}

/** A cost [part] paid with chosen cards for [ability]; [unless] is the whole cost when paying it is that step's choice. */
private data class EffectCostContext(
    val ability: SpellAbility,
    val part: CostPart,
    val unless: Cost? = null,
)

private fun selectableCostParts(
    sa: SpellAbility,
    kind: PayCostsRouteKind?,
): List<EffectCostContext> = selectableParts(sa.payCosts, kind).map { EffectCostContext(sa, it) }

private fun selectableUnlessCostParts(
    step: SpellAbility,
    kind: PayCostsRouteKind?,
): List<EffectCostContext> {
    val cost = unlessCost(step)
    return selectableParts(cost, kind).map { EffectCostContext(step, it, cost) }
}

/** The parts of [cost] that take a chosen card: those the open window asks for, or of any [kind] when none is known. */
private fun selectableParts(
    cost: Cost?,
    kind: PayCostsRouteKind?,
): List<CostPart> {
    val types =
        if (kind == null) {
            listOf(CostSacrifice::class.java, CostTapType::class.java, CostReturn::class.java, CostExile::class.java)
        } else {
            listOfNotNull(costPartType(kind))
        }
    return types.flatMap { type -> cost?.costParts.orEmpty().filter(type::isInstance) }
}

/**
 * The trigger whose cost is paid as it resolves, from the stack entry or card the request names. On the running game
 * it must be resolving: a spell or ability is put on the stack only once it is paid for, above older entries.
 */
private fun payingTrigger(
    bridge: GameBridge,
    sourceId: Int,
    source: Card?,
): SpellAbility? {
    val game = bridge.getGame() ?: return null
    val named = SnapshotStackImport.importedAbility(game, sourceId)
    val top =
        game.stack
            .firstOrNull()
            ?.spellAbility
            ?.takeIf { source != null && it.hostCard == source }
    return (named ?: top)
        ?.takeIf { it.isTrigger && (game.stack.isResolving || SnapshotStackImport.isHydrated(game)) }
        ?.let { (it as? WrappedAbility)?.wrappedAbility ?: it }
}

/** The steps of [root]'s chain, with those Forge keeps beside it, as a repeat does. */
private fun steps(root: SpellAbility): List<SpellAbility> =
    generateSequence((root as? WrappedAbility)?.wrappedAbility ?: root) { it.subAbility }
        .flatMap { step ->
            listOf(step) +
                (step.additionalAbilities.values + step.additionalAbilityLists.values.flatten()).flatMap(::steps)
        }.toList()

/**
 * What Forge asks a player to pay while [step] resolves: an "unless" cost, or an echo or upkeep cost, which
 * Forge keeps on the sacrifice. It may name a value Forge resolves before parsing, which is not a cost here.
 */
private fun unlessCost(step: SpellAbility): Cost? {
    val text = listOf("UnlessCost", "Echo", "CumulativeUpkeep").firstNotNullOfOrNull(step::getParam) ?: return null
    val cost = runCatching { Cost(text, false) }.getOrNull() ?: return null
    if (!step.hasParam("CumulativeUpkeep")) return cost
    // Asked once for each age counter, as Forge's SacrificeEffect builds it.
    return Cost(ManaCost.ZERO, false).apply { mergeTo(cost, step.hostCard.getCounters(CounterEnumType.AGE), step) }
}

private fun costPartType(kind: PayCostsRouteKind): Class<out CostPart>? =
    when (kind) {
        PayCostsRouteKind.Sacrifice -> CostSacrifice::class.java
        PayCostsRouteKind.StationTapCost -> CostTapType::class.java
        PayCostsRouteKind.SelectCostReturnAttacker,
        PayCostsRouteKind.SelectCostReturnCreature,
        -> CostReturn::class.java
        PayCostsRouteKind.SelectCostExileFromGrave -> CostExile::class.java
        PayCostsRouteKind.CollectEvidence,
        PayCostsRouteKind.EnlistCost,
        PayCostsRouteKind.TapPayment,
        PayCostsRouteKind.ConvokeCost,
        PayCostsRouteKind.ImproviseCost,
        PayCostsRouteKind.WaterbendCost,
        PayCostsRouteKind.OptionalManaPayment,
        PayCostsRouteKind.AttackManaPayment,
        -> null
    }

private fun choosePayableX(
    ability: SpellAbility,
    player: Player,
    controller: PlayerControllerAi,
    min: Int,
    promptMax: Int,
): Int? {
    val root = ability.rootAbility
    val previous = root.xManaCostPaid
    return try {
        val max = ComputerUtilCost.setMaxXValue(ability, player, ability.isTrigger).coerceAtMost(promptMax)
        if (max < min) null else controller.chooseNumber(ability, "Choose X", min, max).takeIf { it in min..max }
    } finally {
        root.xManaCostPaid = previous
    }
}

/**
 * Forge-AI advisor that picks the response the AI would submit for a pending
 * prompt on behalf of a seat, without displacing leyline's bridged controller.
 *
 * Reads the live [GameBridge] through a supplier so both consumers can share
 * it: the headless simclient (`harness.bridge`) as its volume decision engine,
 * and the copilot proposal surface (`session.gameBridge`) which exposes the
 * AI's chosen action for a human seat as an autoplay intent. The supplier is
 * evaluated lazily so consult gates that never touch the bridge stay cheap and
 * fail closed before a game is initialised.
 *
 * Builds a parallel [PlayerControllerAi] for the seat (NOT registered as the
 * Forge `Player`'s actual controller — leyline's bridged controller stays in
 * place and continues to emit GRE prompts). The advisor is consulted as a
 * read-only decision source: at a priority window we ask the AI what it would
 * play, then translate the chosen [forge.game.spellability.SpellAbility] into
 * a matching `ActionsAvailableReq` action.
 *
 * ## Load-bearing rules — DO NOT BREAK when adding a new translator method
 *
 * 1. **Don't register [PlayerControllerAi] as the player's controller.**
 *    Leyline's bridged `PlayerController` (extends `PlayerControllerHuman`)
 *    MUST stay registered — it's what emits GRE prompts and blocks on
 *    response futures. Swap it out and the seat stops producing prompts.
 *
 * 2. **Wrap every Forge-AI call in [askAi].** Forge AI internals (e.g.
 *    `forge.ai.AiCostDecision`, `forge.ai.ability.AttachAi`) cast
 *    `player.getController()` to `PlayerControllerAi`. Outside that scope
 *    you'll get `ClassCastException` because the registered controller is
 *    leyline's bridge. [askAi] temporarily layers the AI controller at
 *    `Long.MAX_VALUE` above any active player-control effect and removes
 *    only that layer in `finally`.
 *
 * 3. **Skip AI consult on Pass-only AARs** (caller side — see
 *    `SimClientDriver.hasCastableActionsInAar`). Forge AI's search costs
 *    50-200ms; during that window engine continuation can consume the priority
 *    window, and a subsequent submit lands "no pending action", causing a
 *    state resync. The driver's race guard handles this; translators here
 *    don't need to.
 *
 * Scope: one consult method per prompt family (AAR, attackers/blockers,
 * SelectN, SelectTargets, CTO, sacrifice PayCosts). Prompt types without a
 * method — and any consult that fails closed — fall through to the caller's
 * greedy responder.
 */
@Suppress("LargeClass") // Prompt-family adapters share the controller swap and live bridge identity map.
class ForgeAiPolicy(
    private val bridgeSupplier: () -> GameBridge,
    private val seatId: SeatId,
) {
    private val bridge: GameBridge
        get() = bridgeSupplier()

    /** The open prompts of the advised seat, never another person's. */
    private val promptRuntimes get() = bridge.cutCoordinator.promptRuntimes(seatId)

    private fun game(): Game = bridge.getGame() ?: error("ForgeAiPolicy: game was not initialised")

    /**
     * Forge-AI heuristic evaluation of the current game state from this
     * seat's perspective. Positive favours the seat; null when the game is
     * not initialised or the evaluator throws.
     */
    fun evaluateGameState(): GameStateEvaluator.Score? =
        askAi("evaluateGameState") {
            GameStateEvaluator().getScoreForGameState(game(), seatPlayer)
        }

    /** Resolved on first use — bridge/game are not ready at construction. */
    private val seatPlayer: Player by lazy {
        bridge.getPlayer(seatId)
            ?: error("ForgeAiPolicy: seat $seatId has no Forge player")
    }

    private val aiController: PlayerControllerAi by lazy {
        PlayerControllerAi(game(), seatPlayer, seatPlayer.lobbyPlayer)
    }

    /** Resolved action ready to submit as a `PerformAction` GRE message. */
    data class Choice(
        val action: Action,
        val instanceId: Int,
        val grpId: Int,
        val actionType: ActionType,
        val abilityGrpId: Int = 0,
    )

    /**
     * Ask the AI what to play at the current priority window. Returns a
     * [Choice] when the AI picks an ability that matches an available AAR
     * action, or null when the AI passes / no actionable match.
     *
     * Match rules (iteration 1):
     *   - LandAbility → first AAR action with `actionType=Play_add3` and same grpId
     *   - isSpell() → the unique prompt cast offer matching source + displayed cost
     *   - non-spell activated ability → exact `Activate_add3` host iid + abilityGrpId match
     *   - everything else → null (caller falls back to greedy / pass)
     */
    fun chooseAarAction(
        promptActions: List<Action>,
        isSkipped: (Action) -> Boolean = { false },
    ): Choice? {
        // Forge AI writes its preferred targets onto source abilities while choosing an action.
        // Restore them so consulting here cannot consume a later targeting interaction.
        val targetSnapshots = snapshotCardAbilityTargets(game())
        val abilities =
            try {
                askAi("chooseSpellAbilityToPlay") { aiController.chooseSpellAbilityToPlay() }
            } finally {
                targetSnapshots.forEach { (ability, targets) -> ability.setTargets(targets) }
            }
        if (abilities.isNullOrEmpty()) return null

        for (sa in abilities) {
            val hostCard = sa.hostCard ?: continue
            val grpId = bridge.cardRepository.grpIdOf(hostCard) ?: continue
            // Match the action to this exact Forge card instance.
            val mappedInstanceId = bridge.instanceId(hostCard)
            val match =
                if (sa.isSpell) {
                    choosePromptCastOfferForAbility(
                        actions = promptActions.filterNot(isSkipped),
                        sa = sa,
                        player = seatPlayer,
                        cardRepository = bridge.cardRepository,
                        sourceInstanceId = mappedInstanceId,
                        sourceGrpId = grpId,
                        ledger = bridge.abilityIdentities.ledger,
                    )
                } else {
                    val actionType = if (sa is LandAbility) ActionType.Play_add3 else ActionType.Activate_add3
                    chooseMatchingAction(sa, actionType, grpId, mappedInstanceId, promptActions, isSkipped)
                } ?: continue
            return Choice(match, match.instanceId, match.grpId, match.actionType, match.abilityGrpId)
        }
        return null
    }

    /**
     * Last priority-window safeguard for a cast the normal AI declines at the
     * end of its own turn. The AAR supplies legality and affordability: only
     * an active Cast with a non-zero cost without X and a concrete auto-tap
     * solution is eligible. Forge supplies card identity and filters out instants, Flash,
     * and non-permanents.
     *
     * Forge's card evaluator ranks eligible permanents. If that evaluator
     * fails, spending the greatest mana value before passing the turn is the
     * conservative deterministic fallback; source instance id breaks ties.
     */
    internal fun chooseMain2ProactivePermanent(promptActions: List<Action>): Choice? {
        val phase = game().phaseHandler
        if (phase.phase != PhaseType.MAIN2 || phase.playerTurn != seatPlayer || phase.priorityPlayer != seatPlayer) return null

        val payable = promptActions.mapNotNull(::main2ProactiveCandidate)
        // A card's printed cast wins over its alternative casts (face down, foretell, warp); an alternative cast
        // is eligible only as the card's only payable cast.
        val candidates =
            payable.filter { candidate ->
                candidate.choice.action.alternativeGrpId == 0 ||
                    payable.none { it.card === candidate.card && it.choice.action.alternativeGrpId == 0 }
            }
        if (candidates.isEmpty()) return null

        val forgeBest =
            askAi("rankMain2ProactivePermanent") {
                ComputerUtilCard.getBestAI(candidates.map { it.card })
            }
        return candidates.firstOrNull { it.card === forgeBest }?.choice
            ?: candidates
                .sortedWith(
                    compareByDescending<ProactiveCandidate> { it.card.getCMC() }
                        .thenBy { it.choice.instanceId },
                ).first()
                .choice
    }

    private fun main2ProactiveCandidate(action: Action): ProactiveCandidate? {
        if (action.actionType != ActionType.Cast) return null
        // The auto-tap solution plans only the smallest legal X, so it does not show what X is affordable.
        if (action.manaCostList.sumOf { it.count } <= 0 || action.manaCostList.any { ManaColor.X in it.colorList }) return null
        if (!action.hasAutoTapSolution() || action.autoTapSolution.autoTapActionsCount == 0) return null

        val card = cardForInstance(action.instanceId) ?: return null
        if (!card.isPermanent || card.isInstant) return null
        val grpId = bridge.cardRepository.grpIdOf(card) ?: return null
        val mappedInstanceId = bridge.instanceId(card)
        val hasSorcerySpeedAbility =
            getAllCastableAbilities(card, seatPlayer).any { sa ->
                sa.activatingPlayer = seatPlayer
                sa.isSpell &&
                    !sa.withFlash(card, seatPlayer) &&
                    chooseMatchingAction(
                        sa = sa,
                        actionType = ActionType.Cast,
                        grpId = grpId,
                        mappedInstanceId = mappedInstanceId,
                        promptActions = listOf(action),
                        isSkipped = { false },
                    ) != null
            }
        if (!hasSorcerySpeedAbility) return null
        return ProactiveCandidate(
            card = card,
            choice = Choice(action, action.instanceId, action.grpId, ActionType.Cast, action.abilityGrpId),
        )
    }

    private data class ProactiveCandidate(
        val card: Card,
        val choice: Choice,
    )

    private fun chooseMatchingAction(
        sa: SpellAbility,
        actionType: ActionType,
        grpId: Int,
        mappedInstanceId: Int,
        promptActions: List<Action>,
        isSkipped: (Action) -> Boolean,
    ): Action? {
        if (actionType != ActionType.Activate_add3) {
            // Match by grpId OR the mapped instanceId: a basic land (or any card
            // with multiple printings) resolves findGrpIdByName to a different
            // printing than the one the AAR offers, so a grpId-only filter drops
            // the play. The hydrated card is rebound to the source instanceId,
            // making it the reliable key when the grpId diverges.
            val candidates =
                promptActions.filter {
                    it.actionType == actionType &&
                        !isSkipped(it) &&
                        (it.grpId == grpId || it.instanceId == mappedInstanceId)
                }
            val ledger = bridge.abilityIdentities.ledger
            return chooseCastVariant(sa, grpId, bridge.cardRepository, candidates, mappedInstanceId, ledger)
        }

        val hostCard = sa.hostCard ?: return null
        val cardData = bridge.cardRepository.findByGrpId(grpId) ?: return null
        val abilityGrpId =
            bridge
                .abilityRegistryFor(hostCard, cardData)
                ?.forSpellAbility(sa.id)
                ?.let { AbilityRegistry.activationOfferGrpId(sa, it) } ?: return null
        return promptActions.firstOrNull {
            it.actionType == ActionType.Activate_add3 &&
                it.instanceId == mappedInstanceId &&
                it.abilityGrpId == abilityGrpId &&
                !isSkipped(it)
        }
    }

    /**
     * Ask the AI which creatures should attack. Uses a throwaway [Combat]
     * object so the consult does not mutate Forge's live combat before the
     * bridge receives a DeclareAttackers response.
     */
    internal fun chooseAttackers(request: DeclareAttackersReq): SimDecision.DeclareAttackers? {
        val probeCombat = Combat(seatPlayer)
        askAi("declareAttackers") { aiController.declareAttackers(seatPlayer, probeCombat) } ?: return null
        val required = CombatDeclarationDiff.requiredAttackers(request)
        val recipients =
            probeCombat.attackers.associate { attacker ->
                val attackerId = bridge.instanceId(attacker)
                val defender = probeCombat.getDefenderByAttacker(attacker) ?: return null
                val target = targetInstanceId(defender) ?: return null
                val offered = request.offeredRecipients(attackerId)
                val recipient =
                    offered.firstOrNull { it.recipientId == target }
                        // The consult game can lack the effect that says whom this creature must attack.
                        ?: offered.firstOrNull().takeIf { attackerId in required }
                        ?: return null
                attackerId to recipient
            }
        return SimDecision.DeclareAttackers(recipients.keys.toList(), recipients)
    }

    /**
     * Ask the AI which of the seat's creatures should block the current
     * attackers. Uses a probe [Combat] so the consult does not mutate Forge's
     * live combat before the bridge receives a DeclareBlockers response.
     * Returns a `blockerInstanceId → attackerInstanceId` map ready for
     * [leyline.tooling.headless.MatchFlowHarness.declareBlockers], empty when
     * the AI chose no blocks, or null when the consult could not answer.
     */
    fun chooseBlockers(msg: GREToClientMessage? = null): Map<Int, Int>? {
        val probeCombat = liveProbeCombat() ?: rebuiltCombat(msg) ?: return null
        askAi("declareBlockers") { aiController.declareBlockers(seatPlayer, probeCombat) } ?: return null
        val pairs = mutableListOf<Pair<Int, Int>>()
        for (attacker in probeCombat.getAttackers()) {
            val blockers = probeCombat.getBlockers(attacker)
            if (blockers.isNullOrEmpty()) continue
            for (blocker in blockers) {
                val blockerId = bridge.instanceId(blocker)
                val attackerId = bridge.instanceId(attacker)
                pairs += blockerId to attackerId
            }
        }
        // declareBlockers takes Map<blockerInstanceId, attackerInstanceId>; the
        // multi-block case (same blocker → multiple attackers) collapses to the
        // last assignment per blocker. Acceptable for iteration 2; refine if AI
        // ever banding-blocks.
        return pairs.toMap()
    }

    /** Clone of the live combat, when one is actually underway. */
    private fun liveProbeCombat(): Combat? {
        val combat: Combat = game().combat ?: return null
        if (combat.getAttackers().isEmpty()) return null
        return combat.copyInSameGame()
    }

    /**
     * Rebuild combat from the DeclareBlockersReq itself: the prompt lists every
     * attacker each of our creatures could block. A game with no combat under way
     * (a consult against a hydrated game) still holds the attacking cards on the
     * battlefield, so registering them attacking us reconstructs the decision
     * the prompt is asking about — the same prompt-derived pattern target
     * consults use for their ability.
     */
    private fun rebuiltCombat(msg: GREToClientMessage?): Combat? {
        val req = msg?.takeIf { it.hasDeclareBlockersReq() }?.declareBlockersReq ?: return null
        val attackerIds =
            req.blockersList
                .flatMap { it.attackerInstanceIdsList + it.selectedAttackerInstanceIdsList }
                .distinct()
        val attackers = attackerIds.mapNotNull { cardForInstance(it) }
        if (attackers.isEmpty()) return null
        val combat = Combat(attackers.first().controller ?: return null)
        for (card in attackers) combat.addAttacker(card, seatPlayer)
        // Register blocks already committed on the (re-)prompt: the AI must see
        // them the way it sees them on a live combat clone, or it re-proposes
        // blocks past the point where the declaration has converged.
        for (blocker in req.blockersList) {
            if (blocker.selectedAttackerInstanceIdsCount == 0) continue
            val blockerCard = cardForInstance(blocker.blockerInstanceId) ?: continue
            for (attackerId in blocker.selectedAttackerInstanceIdsList) {
                val attackerCard = cardForInstance(attackerId) ?: continue
                combat.addBlocker(attackerCard, blockerCard)
            }
        }
        return combat
    }

    /**
     * Forge AI's cards for a selection from one hand; null when it was not asked or gave no usable answer.
     * A selection that may be left empty is only answered for a discard, by what asked for it ([DiscardAsk]).
     * Empty means Forge AI chose no card.
     */
    fun chooseSelectN(req: SelectNReq): List<Int>? {
        val min = selectNCount(req)
        val candidates = selectableFromHand(req) ?: return null
        val paying =
            game()
                .costPaymentStack
                .peek()
                ?.payment
                ?.ability
        val ask = if (min > 0 || paying != null) DiscardAsk.InFull else discardAsk(req.sourceId) ?: return null
        if (ask is DiscardAsk.Unless && !(willPayUnless(ask) ?: return null)) return emptyList()
        val range =
            when {
                ask is DiscardAsk.Effect -> 0..req.maxSel
                min == 0 -> req.maxSel..req.maxSel
                else -> min..min
            }
        val sourceSa = (ask as? DiscardAsk.Effect)?.step ?: paying ?: cardForInstance(req.sourceId)?.spellAbilities?.firstOrNull()
        val chosen =
            askAi("chooseCardsToDiscardFrom") {
                aiController.chooseCardsToDiscardFrom(candidates.first().owner, sourceSa, candidates, range.first, range.last, null)
            } ?: return null
        // Some discard logic reads the whole hand, where a rebuilt board also keeps the resolving spell.
        val chosenIds = chosen.map { instanceIdForCard(it) }.filter { it in req.idsList }
        return chosenIds.takeIf { it.size >= range.first }?.take(range.last)
    }

    /** The offered cards, when they are all in one hand and the request is one [chooseSelectN] answers. */
    private fun selectableFromHand(req: SelectNReq): CardCollection? {
        val discardPayment = req.context == SelectionContext.Discard_a163 && req.optionContext == OptionContext.Payment && req.maxSel > 0
        if (selectNCount(req) == 0 && !discardPayment) return null
        val cards = req.idsList.mapNotNull { cardForInstance(it) }
        val oneHand = cards.all { it.zone?.zoneType == ZoneType.Hand } && cards.map { it.owner }.distinct().size == 1
        return CardCollection(cards).takeIf { oneHand && cards.size == req.idsCount }
    }

    /** What asks for a discard that may be left empty. */
    private sealed interface DiscardAsk {
        /** Paid in full; choosing nothing backs out of it. */
        data object InFull : DiscardAsk

        /** A cost paid while an ability resolves, such as an "unless" or echo cost, which Forge AI may decline. */
        data class Unless(
            val step: SpellAbility,
            val cost: Cost,
        ) : DiscardAsk

        /** An effect that lets the player discard fewer. */
        data class Effect(
            val step: SpellAbility,
        ) : DiscardAsk
    }

    /**
     * What asks behind a prompt from [sourceId] while no cost is being paid on the board: a step of the resolving
     * ability, else of one of the source card's own. A rebuilt board does not know that a cost is being paid, so
     * there it is one when no step asks. Null when several could be behind the prompt, or none on the running game.
     */
    private fun discardAsk(sourceId: Int): DiscardAsk? {
        val hydrated = SnapshotStackImport.isHydrated(game())
        val card = cardForInstance(sourceId)
        val stack = game().stack
        val resolving =
            when {
                !hydrated -> stack.firstOrNull()?.spellAbility
                card == null -> stackAbilityFor(sourceId)
                else -> stack.firstOrNull { it.spellAbility.hostCard == card }?.spellAbility
            }
        val asked = resolving?.let(::discardAsks).orEmpty()
        if (asked.isNotEmpty()) return asked.singleOrNull()
        val roots = card?.let(::cardAbilities).orEmpty()
        val paid = hydrated && roots.any { root -> root.payCosts?.let(::discards) == true }
        val asks = roots.flatMap { discardAsks(it.copy(card, card?.controller, false, true)) }
        val cost = DiscardAsk.InFull.takeIf { hydrated && (paid || asks.isEmpty()) }
        return (asks + listOfNotNull(cost)).singleOrNull()
    }

    /** The steps under [root] that may ask for a discard, with those Forge keeps beside the chain, as a repeat does. */
    private fun discardAsks(root: SpellAbility): List<DiscardAsk> {
        val hydrated = SnapshotStackImport.isHydrated(game())

        fun nested(step: SpellAbility): List<DiscardAsk> {
            // On the running game a trigger's effect is a stack entry of its own, and a chosen mode is in the chain.
            val single = step.additionalAbilities.filterKeys { hydrated || it != "Execute" }.values
            val lists = if (hydrated || step.api != ApiType.Charm) step.additionalAbilityLists.values.flatten() else emptyList()
            val asks = (single + lists).flatMap(::discardAsks)
            // The player already picked this option, so what it costs is paid.
            return if (step.api == ApiType.GenericChoice) asks.map { if (it is DiscardAsk.Unless) DiscardAsk.InFull else it } else asks
        }

        return generateSequence((root as? WrappedAbility)?.wrappedAbility ?: root) { it.subAbility }
            .flatMap { step ->
                val unless = unlessCost(step)?.takeIf(::discards)?.let { DiscardAsk.Unless(step, it) }
                val mayDiscardFewer = step.api == ApiType.Discard && (step.hasParam("AnyNumber") || step.hasParam("Optional"))
                listOfNotNull(unless ?: DiscardAsk.Effect(step).takeIf { mayDiscardFewer }) + nested(step)
            }.toList()
    }

    private fun discards(cost: Cost): Boolean = cost.costParts.any { it is CostDiscard }

    /** The card's spells, activated abilities, triggers and replacements. */
    private fun cardAbilities(card: Card): List<SpellAbility> =
        card.spellAbilities +
            card.triggers.mapNotNull { it.ensureAbility() } +
            card.replacementEffects.mapNotNull { it.overridingAbility }

    /** Whether Forge AI would pay; null when it could not be asked. */
    private fun willPayUnless(ask: DiscardAsk.Unless): Boolean? {
        val step = ask.step
        // A rebuilt board does not hold the spell being countered, and Forge AI declines to save a missing one.
        if (step.api == ApiType.Counter && SnapshotStackImport.isHydrated(game())) return null
        // Forge AI weighs who else may pay. The seat is being asked, so it is one of them.
        val payers = unlessPayers(step).takeIf { seatPlayer in it } ?: FCollection(seatPlayer)
        return askAi("willPayUnlessCost") {
            SpellApiToAi.Converter.get(step).willPayUnlessCost(seatPlayer, step, ask.cost, false, payers)
        }
    }

    /**
     * Forge AI's yes or no to the question Forge asked behind an optional action. A rebuilt board is not being
     * asked anything, so there the question is the one its ability can ask. Null when no question is found.
     */
    fun confirmOptionalAction(msg: GREToClientMessage): Boolean? {
        if (!msg.hasOptionalActionMessage()) return null
        val question =
            if (SnapshotStackImport.isHydrated(game())) {
                rebuiltQuestion(msg)
            } else {
                (seatPlayer.controller as? PlayerController)?.openQuestion
            }
        return question?.let { askAi("confirmOptionalAction") { it(aiController) } }
    }

    /**
     * What the stack ability named by [msg], else the resolving spell, asks its player: whether to use an optional
     * trigger or an optional step. Null when it can ask several things or offers to cast itself, for a payment,
     * which is another question, and for a card off the stack, which is only offered.
     */
    private fun rebuiltQuestion(msg: GREToClientMessage): ForgeQuestion? {
        if (msg.prompt.promptId == PromptIds.COMMANDER_RETURN_TO_COMMAND) return null
        val sourceId = msg.optionalActionMessage.sourceId
        val card = cardForInstance(sourceId)
        val onStack = stackAbilityFor(sourceId) ?: game().stack.firstOrNull { it.spellAbility.hostCard == card }?.spellAbility
        val roots =
            onStack?.let(::listOf)
                ?: card
                    ?.takeIf { SnapshotStackImport.wasOnStack(game(), sourceId) }
                    ?.spellAbilities
                    .orEmpty()
                    .filter { it.isSpell }
                    .map { it.copy(card, seatPlayer, false, true) }
        val steps = roots.flatMap(::steps)
        if (steps.any { asksSeatToPay(it) || offersItself(it) }) return null
        val trigger = (onStack as? WrappedAbility)?.takeIf { it.decider == seatPlayer && !it.isMandatory }
        val questions =
            buildList<ForgeQuestion> {
                if (trigger != null) add { it.confirmTrigger(trigger) }
                // An offer to cast another card names that card, not this one.
                for (step in steps.filter { it.api != ApiType.Play }.mapNotNull(::askedAbility)) {
                    // Forge names a mode for other steps too, but of these only its discard AI reads it.
                    val mode = PlayerActionConfirmMode.Random.takeIf { step.api == ApiType.Discard }
                    add { it.confirmAction(step, mode, null, null) }
                }
            }
        return questions.singleOrNull()
    }

    /** Whether [step] offers to cast its own card: that offer names the same card as the question before it. */
    private fun offersItself(step: SpellAbility): Boolean =
        step.api == ApiType.Play &&
            step.hasParam("Optional") &&
            !step.usesTargeting() &&
            !step.hasParam("Valid") &&
            step.getParamOrDefault("Defined", "Self") == "Self"

    /** The ability Forge asks its player about before doing [step], or null when it does not ask. */
    private fun askedAbility(step: SpellAbility): SpellAbility? =
        when {
            step.hasParam("RepeatOptionalForEachPlayer") -> step.getAdditionalAbility("RepeatSubAbility")
            OPTIONAL_STEP_PARAMS.any(step::hasParam) -> step
            else -> null
        }

    /** A payer the board cannot name is taken for another player: it is most often the target of the seat's own spell. */
    private fun asksSeatToPay(step: SpellAbility): Boolean = unlessCost(step) != null && seatPlayer in unlessPayers(step)

    /** Who may pay [step]'s unless cost; empty when a rebuilt board does not know who the ability means. */
    private fun unlessPayers(step: SpellAbility): FCollection<Player> =
        runCatching { AbilityUtils.getDefinedPlayers(step.hostCard, step.getParamOrDefault("UnlessPayer", "TargetedController"), step) }
            .getOrNull()
            ?.let { FCollection<Player>(it) }
            ?: FCollection()

    /**
     * An optional action an automated answer declines: a combat damage question without a prompt whose source
     * may divide its damage as it chooses or assign it to a creature. Yes would put the damage somewhere other
     * than where Forge's AI or the ordinary division puts it.
     */
    fun declinesOptionalAction(msg: GREToClientMessage): Boolean =
        !msg.optionalActionMessage.hasPrompt() &&
            runCatching {
                game().phaseHandler.phase in setOf(PhaseType.COMBAT_DAMAGE, PhaseType.COMBAT_FIRST_STRIKE_DAMAGE) &&
                    cardForInstance(msg.optionalActionMessage.sourceId)?.let(ForgeMessages::hasAlternativeCombatDamage) == true
            }.getOrDefault(false)

    fun chooseNumericInput(msg: GREToClientMessage): Int? {
        if (!msg.hasNumericInputReq()) return null
        val req = msg.numericInputReq
        // A named amount is not the card's X, even when the same spell asks for both.
        if (req.numericInputType == NumericInputType.ChooseAnyAmount) return chooseEffectAmount(req)
        // A consult against a hydrated game hosts no cast, so the card's own ability stands in for it.
        val card = cardForInstance(req.sourceId) ?: return null
        // A permanent keeps the spell it was cast with, but asks for the X of an ability.
        val ability = card.castSA?.takeIf { !card.isInPlay && paysX(it) } ?: xAbility(card) ?: return null

        val min = req.minValue.coerceAtLeast(0)
        return askAi("chooseNumericInput") { choosePayableX(ability, seatPlayer, aiController, min, req.maxValue) }
    }

    /**
     * Forge AI's number for the resolving effect that asks for one; null for an amount paid while casting, and on a
     * rebuilt board: its stack holds the ability but not the step that asks, so the minimum is the answer there.
     */
    private fun chooseEffectAmount(req: NumericInputReq): Int? {
        if (SnapshotStackImport.isHydrated(game())) return null
        val question = (seatPlayer.controller as? PlayerController)?.openAmountQuestion ?: return null
        return askAi("chooseEffectAmount") { question(aiController) }?.coerceIn(req.minValue, req.maxValue)
    }

    private fun paysX(ability: SpellAbility): Boolean =
        ability.payCosts?.hasXInAnyCostPart() == true && ability.getSVar("X") == "Count\$xPaid"

    /**
     * [card]'s spell or activated ability with a chosen X in its cost, preferably one for the zone the card
     * is in: a graveyard cast pays the flashback cost, not the printed one.
     */
    private fun xAbility(card: Card): SpellAbility? {
        val payingX =
            (getAllCastableAbilities(card, seatPlayer, checkTiming = false) + card.spellAbilities.filter { it.isActivatedAbility })
                .filter(::paysX)
                .onEach { it.activatingPlayer = seatPlayer }
        return payingX.firstOrNull { it.restrictions?.checkZoneRestrictions(card, it) == true } ?: payingX.firstOrNull()
    }

    fun canChooseStaticColorSelectN(msg: GREToClientMessage): Boolean {
        if (!msg.hasSelectNReq()) return false
        val req = msg.selectNReq
        val colorList = req.staticList == StaticList.Colors || (req.staticList == StaticList.CardColors && req.idsCount > 0)
        return colorList && selectNCount(req) > 0
    }

    fun chooseStaticColorSelectN(msg: GREToClientMessage): List<Int>? {
        if (!canChooseStaticColorSelectN(msg)) return null
        val req = msg.selectNReq
        // A consult against a hydrated game hosts no pending ability, and Forge's colour
        // choice dereferences the one it is given. There, use the stack entry imported under
        // the prompt's source ID, else stand the prompt's source card in for it.
        val sourceId = promptCardId(msg)
        val sa =
            pendingAbility(
                hydrated = SnapshotStackImport.isHydrated(game()),
                imported = { sourceId?.let(::stackAbilityFor)?.let(::colourChoiceStep) },
                stackTop = { game().stack.firstOrNull()?.spellAbility },
                rebuilt = { promptSourceAbility(sourceId) },
            )
        val allowedIds = allowedStaticColorIds(req, emptyList())
        val allowedColors = colorSetFromStaticIds(allowedIds)
        if (allowedColors.isColorless) return null
        val count = selectNCount(req)
        val min = req.minSel.coerceAtLeast(1)
        val max = (if (req.maxSel > 0) req.maxSel else req.minSel).coerceAtLeast(1)
        val aiColors =
            sa?.let { ability ->
                askAi("chooseColors") { aiController.chooseColors("Choose a color", ability, min, max, allowedColors) }
            }
        // An empty or short Forge AI answer falls back to the own-colour ranking; a short
        // ranking leaves the prompt to the validated default.
        return sequenceOf({ aiColors }, { prominentOwnColors(game().cardsInGame, seatPlayer, allowedColors, count) })
            .mapNotNull { it() }
            .map { colors -> colors.toStaticColorIds().filter { it in allowedIds }.take(count) }
            .firstOrNull { it.size >= min }
    }

    /**
     * Forge AI's odd-or-even choice for a single-pick `StaticList_Parities` prompt, as the
     * list's value: `0` even, `1` odd. The ability asked is the prompt's pending
     * `ChooseEvenOdd` step, else its source card's, where the card's parity logic lives.
     */
    fun chooseStaticParitySelectN(msg: GREToClientMessage): List<Int>? {
        if (!msg.hasSelectNReq()) return null
        val req = msg.selectNReq
        if (req.staticList != StaticList.Parities || selectNCount(req) != 1) return null
        val sourceId = promptCardId(msg)
        val sa =
            pendingAbility(
                hydrated = SnapshotStackImport.isHydrated(game()),
                imported = { sourceId?.let(::stackAbilityFor)?.let { choiceStepOrNull(it, ApiType.ChooseEvenOdd) } },
                stackTop = {
                    game()
                        .stack
                        .firstOrNull()
                        ?.spellAbility
                        ?.let { choiceStepOrNull(it, ApiType.ChooseEvenOdd) }
                },
                rebuilt = { promptSourceAbility(sourceId, ApiType.ChooseEvenOdd) },
            ) ?: return null
        val odd = askAi("chooseEvenOdd") { aiController.chooseBinary(sa, "odd or even", BinaryChoiceType.OddsOrEvens) } ?: return null
        val id = StaticChoiceIds.parityIdForName(if (odd) "odd" else "even") ?: return null
        return listOf(id).takeIf { req.idsList.isEmpty() || id in req.idsList }
    }

    /**
     * What the naming effect behind a card-name request accepts: the prompt's pending `NameCard`
     * step, else its source card's. Null when neither is found or its question cannot be read.
     */
    internal fun cardNameAsk(msg: GREToClientMessage): CardNameAsk? =
        runCatching {
            val sourceId = msg.stringInputReq.sourceId
            pendingAbility(
                hydrated = SnapshotStackImport.isHydrated(game()),
                imported = { stackAbilityFor(sourceId)?.let { choiceStepOrNull(it, ApiType.NameCard) } },
                stackTop = {
                    game()
                        .stack
                        .firstOrNull()
                        ?.spellAbility
                        ?.takeIf { it.hostCard?.let(::instanceIdForCard) == sourceId }
                        ?.let { choiceStepOrNull(it, ApiType.NameCard) }
                },
                rebuilt = { promptSourceAbility(sourceId, ApiType.NameCard) },
            )?.let { CardNameAsk.of(it, seatPlayer) }
        }.onFailure { log.warn("could not read what a naming effect accepts", it) }
            .getOrNull()

    /**
     * Forge AI's card name for [ask], as the card spells it. Null when Forge AI has none: its
     * last-resort name weighs nothing.
     */
    internal fun chooseCardName(ask: CardNameAsk): String? =
        askAi("chooseCardName") { withoutFiller { ask.askForgeAi(aiController) } }
            ?.takeUnless(::isLastResort)
            ?.let(ask::accepted)

    /** Forge AI also gives this name when it has none, so it counts only while such a card is in the game. */
    private fun isLastResort(name: String): Boolean = name == FORGE_LAST_RESORT_NAME && game().cardsInGame.none { it.name == name }

    /**
     * Runs [ask] with the filler card out of a hydrated game's libraries and the other players' hands, so
     * Forge AI cannot take a placeholder for a card the player has. A real copy there cannot be told from
     * filler and goes too.
     */
    private fun <T> withoutFiller(ask: () -> T): T {
        if (!SnapshotStackImport.isHydrated(game())) return ask()
        val zones = game().players.map { it.getZone(ZoneType.Library) } + (game().players - seatPlayer).map { it.getZone(ZoneType.Hand) }
        val contents = zones.associateWith { it.cards.toList() }
        contents.forEach { (zone, cards) -> zone.setCards(cards.filter { it.name != SnapshotLibrary.FILLER_CARD }) }
        return try {
            ask()
        } finally {
            contents.forEach { (zone, cards) -> zone.setCards(cards) }
        }
    }

    /**
     * Forge AI's cards for the London mulligan's bottom group, as instance ids. Null when the
     * request is not a mulligan or a hand card has no Forge card.
     */
    fun chooseMulliganBottom(msg: GREToClientMessage): List<Int>? {
        if (!msg.hasGroupReq()) return null
        val count = DefaultDecisions.mulliganBottomCount(msg.groupReq) ?: return null
        val hand = groupCards(msg) ?: return null
        val bottom = askAi("tuckCardsViaMulligan") { aiController.tuckCardsViaMulligan(CardCollection(hand), count) } ?: return null
        return bottom.map(::instanceIdForCard)
    }

    /**
     * Forge AI's first pile for a piles request, as instance ids: the separating step of the
     * prompt's pending `TwoPiles` ability, else of its source card's.
     */
    fun chooseFirstPile(msg: GREToClientMessage): List<Int>? {
        if (!msg.hasGroupReq() || !DefaultDecisions.isPiles(msg.groupReq)) return null
        val cards = groupCards(msg) ?: return null
        val sourceId = promptCardId(msg)
        val sa =
            runCatching {
                pendingAbility(
                    hydrated = SnapshotStackImport.isHydrated(game()),
                    // The stack entry is imported under the ability's own id, which the request's sourceId names.
                    imported = {
                        listOfNotNull(msg.groupReq.sourceId.takeIf { it != 0 }, sourceId)
                            .firstNotNullOfOrNull { id -> stackAbilityFor(id)?.let { choiceStepOrNull(it, ApiType.TwoPiles) } }
                    },
                    stackTop = {
                        game()
                            .stack
                            .firstOrNull()
                            ?.spellAbility
                            ?.takeIf { sourceId != null && it.hostCard?.let(::instanceIdForCard) == sourceId }
                            ?.let { choiceStepOrNull(it, ApiType.TwoPiles) }
                    },
                    // A rebuilt copy makes this seat the activator, so only this seat's own card is rebuilt.
                    rebuilt = {
                        sourceId
                            ?.takeIf { cardForInstance(it)?.controller == seatPlayer }
                            ?.let { promptSourceAbility(it, ApiType.TwoPiles) }
                    },
                )
            }.getOrNull() ?: return null
        val pile =
            askAi("chooseFirstPile") {
                aiController.chooseCardsForEffect(CardCollection(cards), sa, "", 0, cards.size, false, null)
            } ?: return null
        return pile.map(::instanceIdForCard)
    }

    /** The Forge cards of a GroupReq's instance ids; null when any is missing. */
    private fun groupCards(msg: GREToClientMessage): List<Card>? =
        runCatching {
            msg.groupReq.instanceIdsList.map { cardForInstance(it) ?: return@runCatching null }
        }.getOrNull()

    private fun promptCardId(msg: GREToClientMessage): Int? =
        msg.prompt.parametersList
            .firstOrNull { it.parameterName == "CardId" }
            ?.numberValue

    /**
     * The prompt's source card's [api] choice step, in a spell, trigger, replacement or sub-ability,
     * where Forge AI reads the choice's logic. A colour choice without one stands in the card's
     * first ability; any other choice without one has no ability.
     * The consult uses a copy, so a hosted game's own ability keeps its activating player.
     */
    private fun promptSourceAbility(
        cardId: Int?,
        api: ApiType = ApiType.ChooseColor,
    ): SpellAbility? {
        val card = cardId?.let(::cardForInstance) ?: return null
        val roots = cardAbilities(card)
        val ability =
            roots.firstNotNullOfOrNull { choiceStepOrNull(it, api) }
                ?: card.spellAbilities.firstOrNull()?.takeIf { api == ApiType.ChooseColor }
                ?: return null
        return ability.copy(card, seatPlayer, false, true)
    }

    /** The `ChooseColor` step of [root]'s chain, where its colour logic lives, else [root] itself. */
    private fun colourChoiceStep(root: SpellAbility): SpellAbility = choiceStepOrNull(root, ApiType.ChooseColor) ?: root

    /** The [api] step of [root]'s chain, else null. */
    private fun choiceStepOrNull(
        root: SpellAbility,
        api: ApiType,
    ): SpellAbility? =
        generateSequence((root as? WrappedAbility)?.wrappedAbility ?: root) { it.subAbility }
            .firstOrNull { it.api == api }

    /**
     * Forge AI's counters for a `SelectCountersReq` that pays a remove-counter cost, as counter
     * pairs. The cost is the prompt's pending ability's, else the one on its card's abilities;
     * the AI cost visitor picks the counters. Empty when the seat may decline and Forge AI would
     * not pay; null when no such cost exists or the AI picks none.
     */
    fun chooseSelectCounters(msg: GREToClientMessage): List<CounterPair>? {
        if (!msg.hasSelectCountersReq()) return null
        val req = msg.selectCountersReq
        val offered = req.counterPairsList.mapTo(mutableSetOf()) { it.counterTypeValue }
        val cardId = promptCardId(msg)
        val (sa, cost) =
            pendingAbility(
                hydrated = SnapshotStackImport.isHydrated(game()),
                imported = { stackAbilityFor(req.sourceId)?.let { counterRemovalCost(it, offered) } },
                stackTop = {
                    game()
                        .stack
                        .firstOrNull()
                        ?.spellAbility
                        // The ability whose cost this is may not be on the stack yet; another card's entry is not it.
                        ?.takeIf { cardId != null && it.hostCard?.let(::instanceIdForCard) == cardId }
                        ?.let { counterRemovalCost(it, offered) }
                },
                rebuilt = { cardId?.let { cardCounterRemovalCost(it, offered) } },
            ) ?: return null
        // A removal the seat may decline is proposed only when Forge AI would pay it.
        val declinable = msg.allowCancel !in setOf(AllowCancel.None_a526, AllowCancel.No_a526)
        if (declinable) {
            val willing = askAi("selectCountersWilling") { ComputerUtilCost.checkRemoveCounterCost(cost, sa.hostCard, sa) } ?: return null
            if (!willing) return emptyList()
        }
        val part = cost.costParts.first { removesOffered(it, offered) }
        val table = askAi("selectCounters") { part.accept(AiCostDecision(seatPlayer, sa, false)) }?.counterTable ?: return null
        return table
            .cellSet()
            .flatMap { cell ->
                val card = cell.columnKey as? Card ?: return null
                cell.value.entrySet().map { entry ->
                    CounterPair
                        .newBuilder()
                        .setInstanceId(instanceIdForCard(card))
                        .setCounterTypeValue(CounterTypes.counterTypeId(entry.element.name))
                        .setCount(entry.count)
                        .build()
                }
            }.takeIf { it.isNotEmpty() }
    }

    /**
     * The first cost in [root]'s chain that removes counters of a type in [offered], paid or
     * asked as an "unless" cost, with the ability that carries it.
     */
    private fun counterRemovalCost(
        root: SpellAbility,
        offered: Set<Int>,
    ): Pair<SpellAbility, Cost>? =
        generateSequence((root as? WrappedAbility)?.wrappedAbility ?: root) { it.subAbility }.firstNotNullOfOrNull { sa ->
            listOfNotNull(sa.payCosts, unlessCost(sa))
                .firstOrNull { cost -> cost.costParts.any { removesOffered(it, offered) } }
                ?.let { sa to it }
        }

    private fun removesOffered(
        part: CostPart,
        offered: Set<Int>,
    ): Boolean =
        when (part) {
            is CostRemoveAnyCounter -> true
            is CostRemoveCounter -> CounterTypes.counterTypeId(part.counter.name) in offered
            else -> false
        }

    /** A cost removing an offered counter among the card's spells, triggers and replacements, on a copy. */
    private fun cardCounterRemovalCost(
        cardId: Int,
        offered: Set<Int>,
    ): Pair<SpellAbility, Cost>? {
        val card = cardForInstance(cardId) ?: return null
        val roots = cardAbilities(card)
        // With several such abilities, the one behind the prompt is unknown.
        val root = roots.singleOrNull { counterRemovalCost(it, offered) != null } ?: return null
        return counterRemovalCost(root.copy(card, seatPlayer, false, true), offered)
    }

    /** The stack entry a hydrated snapshot imported under [instanceId], when there is one. */
    private fun stackAbilityFor(instanceId: Int): SpellAbility? = SnapshotStackImport.importedAbility(game(), instanceId)

    fun canChooseSacrificeCostPayment(msg: GREToClientMessage): Boolean = effectCostContexts(msg).any { it.part is CostSacrifice }

    /**
     * Recover the Forge-AI cost decision for a sacrifice cost-payment prompt.
     * The pending bridge prompt carries the [SpellAbility] being paid; the AI
     * cost visitor picks the cards it would sacrifice, and those map to the
     * prompt's candidate instance ids. Fails closed (null) when the prompt is
     * not a sacrifice cost selection or the AI choice does not map onto the
     * offered candidates.
     *
     * Assumes the pending prompt corresponds to the SA's first [CostSacrifice]
     * part; an SA with several sacrifice parts would need prompt/part
     * correlation. Candidate-id validation keeps a mismatched decision from
     * being submitted — it degrades to greedy instead.
     */
    fun chooseSacrificeCostPayment(msg: GREToClientMessage): List<Int>? =
        effectCostContexts(msg)
            .asSequence()
            .filter { it.part is CostSacrifice }
            .mapNotNull { chooseEffectCostPayment(msg, it) }
            .firstOrNull()

    /** Whether [msg] is the open mana-source payment and Forge's mana pays the rest of it, so Done completes it. */
    fun manaPaysRestOf(msg: GREToClientMessage): Boolean =
        msg.hasPayCostsReq() &&
            runCatching {
                openManaPayment(msg)?.manaPaysRest == true
            }.getOrDefault(false)

    /** Choose cards for a supported non-mana cost through Forge's cost visitor. */
    fun chooseEffectCostPayment(msg: GREToClientMessage): List<Int>? =
        effectCostContexts(msg)
            .asSequence()
            .mapNotNull { chooseEffectCostPayment(msg, it) }
            .firstOrNull()

    private fun chooseEffectCostPayment(
        msg: GREToClientMessage,
        context: EffectCostContext,
    ): List<Int>? {
        val (sa, costPart, unless) = context
        if (unless != null && !paysUnless(sa, unless)) return null
        val decision =
            askAi("effectCostDecision") {
                costPart.accept(AiCostDecision(seatPlayer, sa, unless != null || sa.isTrigger))
            } ?: return null
        val chosenIds = decision.cards.map { instanceIdForCard(it) }
        return effectCostSelectionIds(
            chosenIds,
            msg.payCostsReq.effectCostReq.costSelection,
            totalPower = costPart is CostTapType && costPart.type.contains("+withTotalPowerGE"),
        )
    }

    /** Whether [msg] asks for the cost of a trigger that is resolving: its player has already said yes to it. */
    fun paysTriggerCost(msg: GREToClientMessage): Boolean = effectCostContexts(msg).any { it.unless == null && it.ability.isTrigger }

    /** Whether Forge AI takes the consequence over the "unless" cost [msg] asks for. */
    fun declinesUnlessCost(msg: GREToClientMessage): Boolean =
        effectCostContexts(msg).any { (step, _, unless) -> unless != null && !paysUnless(step, unless) }

    private fun paysUnless(
        step: SpellAbility,
        cost: Cost,
    ): Boolean {
        val payers = unlessPayers(step).takeIf { seatPlayer in it } ?: FCollection(seatPlayer)
        return askAi("payUnlessCost") { aiPaysUnlessCost(seatPlayer, step, cost, false, payers) } == true
    }

    /** Forge AI's yes or no to the optional payment [msg] asks for; null when no question is found. */
    fun paysOptionalCost(msg: GREToClientMessage): Boolean? {
        if (!SnapshotStackImport.isHydrated(game())) {
            val question = (seatPlayer.controller as? PlayerController)?.openQuestion ?: return null
            return askAi("paysOptionalCost") { question(aiController) }
        }
        val entry = askingEntry(msg) ?: return null
        val step = steps(entry).singleOrNull { unlessCost(it)?.hasManaCost() == true }
        if (step != null) return paysUnlessCost(step, msg)
        // A trigger's own cost is part of using it, and Forge AI weighs both, floating mana included.
        val trigger = (entry as? WrappedAbility)?.takeIf { it.asksForMana() } ?: return null
        return askAi("paysOptionalCost") { aiController.confirmTrigger(trigger) }
    }

    private fun paysUnlessCost(
        step: SpellAbility,
        msg: GREToClientMessage,
    ): Boolean? {
        if (step.api == ApiType.Counter && step.usesTargeting() && !targetsStack(step)) return null
        val payers = unlessPayers(step).takeIf { seatPlayer in it } ?: FCollection(seatPlayer)
        if (msg.payCostsReq.manaCostCount == 0) {
            // Floating mana covers it all, so only the wish to pay is left to ask.
            val whole = unlessCost(step) ?: return null
            return askAi("paysOptionalCost") {
                SpellApiToAi.Converter.get(step).willPayUnlessCost(seatPlayer, step, whole, false, payers)
            }
        }
        val cost = Cost(requestedMana(msg) ?: return null, false)
        return askAi("paysOptionalCost") { withoutFloatingMana { aiPaysUnlessCost(seatPlayer, step, cost, false, payers) } }
    }

    /** Asks [question] with the seat's floating mana set aside: a request names only the mana still missing after it. */
    private fun <T> withoutFloatingMana(question: () -> T): T {
        val pool = seatPlayer.manaPool
        val floating = pool.toList()
        floating.forEach(pool::removeManaNoEvent)
        return try {
            question()
        } finally {
            floating.forEach(pool::addManaNoEvent)
        }
    }

    /**
     * The stack entry that asks for mana. A request names it, or the entry the mana saves: from ward, which that
     * entry set off (protocol: Ward.tax-object), or from a counterspell. Leyline's own request names the permanent
     * that asks. A request that floating mana covers names nothing, and the top of the stack asks.
     */
    private fun askingEntry(msg: GREToClientMessage): SpellAbility? {
        val entries = game().stack.map { it.spellAbility }
        val requirement = msg.payCostsReq.manaCostList.firstOrNull() ?: return SnapshotStackImport.topAbility(game())
        val named =
            stackAbilityFor(requirement.objectId)
                ?: return cardForInstance(requirement.objectId)?.let { card -> entries.firstOrNull { it.hostCard == card } }
        return entries.firstOrNull { entry -> entry.getTriggeringObject(AbilityKey.SourceSA) === named || counters(entry, named) } ?: named
    }

    private fun WrappedAbility.asksForMana(): Boolean =
        decider == seatPlayer && !isMandatory && wrappedAbility.payCosts?.hasManaCost() == true

    private fun counters(
        entry: SpellAbility,
        named: SpellAbility,
    ): Boolean = steps(entry).any { it.api == ApiType.Counter && it.usesTargeting() && named in it.targets }

    private fun targetsStack(step: SpellAbility): Boolean = step.targets.any { it is SpellAbility }

    /**
     * The offered payment of the next permanent Forge AI taps for the convoke or improvise cost in [msg], or Done
     * on a rebuilt board when it leaves the rest to mana. Null when Forge finds no way to pay for the spell.
     */
    internal fun choosePermanentPayment(msg: GREToClientMessage): SimDecision? {
        val offers =
            msg.payCostsReq.paymentActions.actionsList
                .filter { it.actionType == ActionType.MakePayment }
        if (offers.any { it.abilityGrpId !in setOf(KeywordAbilityIds.CONVOKE_PAYMENT, KeywordAbilityIds.IMPROVISE) }) return null
        val cost = requestedMana(msg) ?: return null
        val spell = spellPaidWithPermanents(msg, offers) ?: return null
        val improvise =
            offers.firstOrNull()?.let { it.abilityGrpId == KeywordAbilityIds.IMPROVISE } ?: spell.hostCard.hasKeyword(Keyword.IMPROVISE)
        val offered = offers.mapNotNull { offer -> cardForInstance(offer.instanceId)?.let { it to offer } }.toMap()
        return withoutFloatingMana {
            committedPermanents(msg, spell, cost, improvise).firstNotNullOfOrNull { committed ->
                nextPermanent(PermanentPayment(spell, improvise, committed), cost, offered)
            }
        }
    }

    private fun nextPermanent(
        payment: PermanentPayment,
        cost: ManaCost,
        offered: Map<Card, Action>,
    ): SimDecision? {
        val chosen = payment.choose(cost, offered.keys) ?: return null
        // A live payment has already said that mana alone does not pay the rest; a rebuilt one says nothing.
        if (chosen.isEmpty()) {
            return SimDecision.PassPriority.takeIf { SnapshotStackImport.isHydrated(game()) && payment.manaPays(cost, emptySet()) }
        }
        return offered
            .filterKeys { it in chosen }
            .mapNotNull { (card, offer) -> symbolPaid(offer, card, cost)?.let { Triple(card, offer, it) } }
            // The request gives each permanent one symbol, which may not be the one Forge AI has it pay.
            .sortedByDescending { (card, _, symbol) -> chosen[card] == symbol }
            .firstOrNull { (card, _, symbol) -> payment.completes(cost, card, symbol, offered.keys) }
            ?.let { (_, offer, _) -> SimDecision.PerformAction(offer) }
    }

    /** Forge's answers about paying for [spell] with permanents, of which the [committed] ones are already used. */
    private inner class PermanentPayment(
        private val spell: SpellAbility,
        private val improvise: Boolean,
        private val committed: Set<Card>,
    ) {
        fun choose(
            cost: ManaCost,
            cards: Collection<Card>,
        ): Map<Card, ManaCostShard>? =
            askAi("chooseCardsForConvokeOrImprovise") {
                // The spell's own record of what convoked it stays as it is.
                ActionManaCosts.preservingPaymentProbeState(spell, seatPlayer) {
                    // Those already chosen are still untapped; marked as used, they make no more mana.
                    committed.forEach { it.setUsedToPay(true) }
                    aiController.chooseCardsForConvokeOrImprovise(spell, cost, CardCollection(cards), improvise, !improvise, null)
                }
            }

        fun manaPays(
            cost: ManaCost,
            tapped: Set<Card>,
        ): Boolean = AutomaticPayer.manaPays(cost, spell, seatPlayer, committed + tapped)

        /** Whether the rest of [cost] can still be paid once [card] has paid [symbol]. */
        fun completes(
            cost: ManaCost,
            card: Card,
            symbol: ManaCostShard,
            cards: Set<Card>,
        ): Boolean {
            val rest = ManaCostBeingPaid(cost).apply { decreaseShard(symbol, 1) }
            if (rest.isPaid) return true
            val more = choose(rest.toManaCost(), cards - card) ?: return false
            more.values.forEach { rest.decreaseShard(it, 1) }
            return rest.isPaid || manaPays(rest.toManaCost(), more.keys + card)
        }
    }

    /** The symbol of [cost] that [card] pays when it takes [offer]: one of the offer's colour, or generic. */
    private fun symbolPaid(
        offer: Action,
        card: Card,
        cost: ManaCost,
    ): ManaCostShard? {
        val colors = offer.manaPaymentOptionsList.flatMap { it.manaList }.map { it.color }
        return cost.firstOrNull { ManaColorMapping.paymentWireColor(it, card.color) in colors }
            ?: ManaCostShard.GENERIC.takeIf { cost.genericCost > 0 }
    }

    /**
     * The permanents already used for this payment, untapped until it is done. A rebuilt board only knows which are
     * not offered. First all of those count as used that could have paid a symbol of [spell]'s whole cost, or of the
     * remaining [cost]; for when Forge then finds no way to pay, only as many as symbols are paid, those that make no
     * mana first.
     */
    private fun committedPermanents(
        msg: GREToClientMessage,
        spell: SpellAbility,
        cost: ManaCost,
        improvise: Boolean,
    ): List<Set<Card>> {
        val battlefield = seatPlayer.getCardsIn(ZoneType.Battlefield)
        if (!SnapshotStackImport.isHydrated(game())) {
            val selected = promptRuntimes.manaSourcePayments.chosenPermanents()
            return listOf(battlefield.filterTo(mutableSetOf()) { it.id in selected })
        }
        val offered =
            msg.payCostsReq.paymentActions.actionsList
                .map { cardForInstance(it.instanceId) }
        val whole = CostAdjustment.adjust(spell.payCosts, spell, false).costMana?.getManaCostFor(spell) ?: cost
        val couldHavePaid =
            battlefield.filter { card ->
                card !in offered &&
                    (if (improvise) card.isArtifact else card.isCreature) &&
                    (
                        whole.countX() > 0 ||
                            listOf(whole, cost).any {
                                ComputerUtilMana.getConvokeOrImproviseFromList(it, mutableListOf(card), improvise, !improvise).isNotEmpty()
                            }
                    )
            }
        // How much an X adds to the whole cost is not known.
        val paid = if (whole.countX() > 0) couldHavePaid.size else (whole.cmc - cost.cmc).coerceAtLeast(0)
        return listOf(couldHavePaid.toSet(), couldHavePaid.sortedBy { it.manaAbilities.size }.take(paid).toSet()).distinct()
    }

    /** The spell being cast: the open payment's, or on a rebuilt board the one of the named card. */
    private fun spellPaidWithPermanents(
        msg: GREToClientMessage,
        offers: List<Action>,
    ): SpellAbility? {
        if (!SnapshotStackImport.isHydrated(game())) {
            return openManaPayment(msg)?.let { promptRuntimes.manaSourcePayments.payingAbility() }
        }
        val source =
            msg.payCostsReq.manaCostList
                .firstOrNull()
                ?.let { cardForInstance(it.objectId) }
                // Once nothing more is offered, only the card itself says that permanents may pay for it.
                ?.takeIf { offers.isNotEmpty() || it.hasKeyword(Keyword.CONVOKE) || it.hasKeyword(Keyword.IMPROVISE) }
                ?: return null
        return getAllCastableAbilities(source, seatPlayer, checkTiming = false)
            .firstOrNull { it.isSpell }
            ?.also { it.activatingPlayer = seatPlayer }
    }

    private fun openManaPayment(msg: GREToClientMessage) =
        promptRuntimes.manaSourcePayments.current()?.takeIf { it.gameStateId == msg.gameStateId }

    /** The mana [msg] still asks for; null when it holds a requirement Forge has no symbol for. */
    private fun requestedMana(msg: GREToClientMessage): ManaCost? {
        val shards =
            msg.payCostsReq.manaCostList.map { requirement ->
                (ManaColorMapping.shardForRequirement(requirement.colorList) ?: return null) to requirement.count
            }
        return ManaColorMapping.manaCostOf(shards)
    }

    private fun effectCostContexts(msg: GREToClientMessage): List<EffectCostContext> =
        runCatching { effectCostContexts(bridge, seatId, seatPlayer, msg) }.getOrElse { emptyList() }

    fun canChooseSelectTargets(msg: GREToClientMessage): Boolean {
        if (!msg.hasSelectTargetsReq()) return false
        val req = msg.selectTargetsReq
        if (req.targetsCount == 0) return false
        return req.targetsList.all { group ->
            val saneBounds = group.minTargets >= 0 && group.maxTargets >= group.minTargets
            val availableCount =
                group.targetsList
                    .map { it.targetInstanceId }
                    .distinct()
                    .size
            saneBounds && availableCount >= group.minTargets
        }
    }

    fun chooseSelectTargets(msg: GREToClientMessage): TargetGroupSelections? {
        if (!canChooseSelectTargets(msg)) return null

        val costTargets = chooseTapCostTargets(msg)

        // Preferred path: let Forge's AI pick the target for the bound spell/
        // ability. A consult against a hydrated game hosts no pending prompt:
        // there the source is a stack ability imported under the prompt's
        // source ID, or a card whose ability is rebuilt — the same
        // card-not-stack pattern optional-cost decisions use — so the AI's
        // considered pick survives hydration.
        val sourceId = msg.selectTargetsReq.sourceId
        val sa =
            promptRuntimes.targeting.aiContext()
                ?: pendingAbility(
                    hydrated = SnapshotStackImport.isHydrated(game()),
                    imported = { stackAbilityFor(sourceId) },
                    stackTop = { game().stack.firstOrNull()?.spellAbility },
                    rebuilt = { rebuiltTargetingSa(msg.selectTargetsReq) },
                )
        val preferredIds =
            costTargets
                ?: if (sa != null) {
                    val previousTargets = sa.targets.clone()
                    val chosenTargets =
                        try {
                            sa.targets.clear()
                            val chose =
                                SnapshotStackImport.offStack(game(), sourceId) {
                                    askAi("chooseTargetsFor") { aiController.chooseTargetsFor(sa) }
                                } ?: false
                            if (chose) sa.targets.toList() else null
                        } finally {
                            sa.targets.clear()
                            sa.targets.addAll(previousTargets)
                        }
                    chosenTargets?.mapNotNull { targetInstanceId(it) }.orEmpty()
                } else {
                    emptyList()
                }
        return selectTargetPlan(msg.selectTargetsReq, preferredIds)
    }

    private fun chooseTapCostTargets(msg: GREToClientMessage): List<Int>? {
        val req = msg.selectTargetsReq
        val group = req.targetsList.singleOrNull() ?: return null
        val source = cardForInstance(req.sourceId) ?: return null
        val abilities =
            getAllCastableAbilities(source, seatPlayer, checkTiming = false) +
                getNonManaActivatedAbilities(source, seatPlayer) +
                source.spellAbilities
        val legalIds = group.targetsList.map { it.targetInstanceId }.toSet()
        val min = group.minTargets.coerceAtLeast(0)
        val max = group.maxTargets.takeIf { it >= min } ?: return null
        return abilities
            .asSequence()
            .distinctBy { it.id }
            .flatMap { sa ->
                sa.activatingPlayer = seatPlayer
                sa.payCosts
                    ?.costParts
                    .orEmpty()
                    .filterIsInstance<CostTapType>()
                    .asSequence()
                    .map { sa to it }
            }.mapNotNull { (sa, cost) ->
                val decision = askAi("tapCostDecision") { cost.accept(AiCostDecision(seatPlayer, sa, false)) }
                decision?.cards?.map { instanceIdForCard(it) }
            }.firstOrNull { ids ->
                ids.isNotEmpty() && ids.distinct().size == ids.size && ids.size in min..max && ids.all { it in legalIds }
            }
    }

    /** Build a legal desired set independently for every target group. */
    private fun selectTargetPlan(
        req: SelectTargetsReq,
        preferredIds: List<Int>,
    ): TargetGroupSelections? {
        val committed = TargetSelectionDiff.committedTargets(req)
        val result = linkedMapOf<Int, List<Int>>()
        for (group in req.targetsList) {
            val min = group.minTargets.coerceAtLeast(0)
            val max = group.maxTargets.takeIf { it >= group.minTargets } ?: group.minTargets
            val legalIds = group.targetsList.map { it.targetInstanceId }.distinct()
            val desired =
                committed[group.targetIdx]
                    .orEmpty()
                    .filter { it in legalIds }
                    .distinct()
                    .take(max)
                    .toMutableList()
            preferredIds.filter { it in legalIds && it !in desired }.take(max - desired.size).forEach(desired::add)
            group.targetsList
                .filter { it.legalAction == SelectAction.Select_a1ad && it.targetInstanceId !in desired }
                .map { it.targetInstanceId }
                .distinct()
                .sortedByDescending(::isEnemyTarget)
                .take((min - desired.size).coerceAtLeast(0))
                .forEach(desired::add)
            if (desired.size !in min..max) return null
            result[group.targetIdx] = desired
        }
        return result.takeIf { TargetSelectionDiff.isValid(req, it) }
    }

    /**
     * Rebuild the targeting ability for [req]'s source card so target selection
     * can run without a prompt-bound ability. First castable ability that
     * targets wins — refining by abilityGrpId is a later slice for
     * multi-face/adventure cards. A modal spell targets with its chosen mode.
     */
    private fun rebuiltTargetingSa(req: SelectTargetsReq): SpellAbility? {
        val card = cardForInstance(req.sourceId) ?: return null
        // The spell is already being cast, possibly during another ability's resolution: skip timing.
        val castable = getAllCastableAbilities(card, seatPlayer, checkTiming = false)
        val sa =
            castable.firstOrNull { it.usesTargeting() }
                ?: castable.firstOrNull { it.api == ApiType.Charm }?.let { rebuiltTargetingMode(req, card, it) }
                ?: return null
        sa.activatingPlayer = seatPlayer
        return sa
    }

    /**
     * The targeting step of [root]'s chosen mode that asks for [req]'s targets. A request after a
     * single choice names the mode's own row, and its index counts the steps of that mode. After
     * several choices it names the modal ability's row and the index counts the steps of every chosen
     * mode, so the step is the first possible one that could target exactly what the request offers.
     */
    private fun rebuiltTargetingMode(
        req: SelectTargetsReq,
        card: Card,
        root: SpellAbility,
    ): SpellAbility? {
        val group = req.targetsList.firstOrNull { it.selectedTargets < it.minTargets } ?: req.targetsList.lastOrNull() ?: return null
        val modes = root.getAdditionalAbilityList("Choices").orEmpty()
        val modeGrpIds =
            bridge
                .cardGrpId(card)
                ?.let(bridge.cardRepository::lookupModalOptions)
                ?.childGrpIds
                ?.takeIf { it.size == modes.size }
                .orEmpty()
        val index = (group.targetIdx - 1).coerceAtLeast(0)
        val named = modeGrpIds.indexOf(group.targetingAbilityGrpId)
        if (named >= 0) return modeTargetingStep(card, root, named, index)

        val offered = group.targetsList.mapTo(mutableSetOf()) { it.targetInstanceId }
        var stepsBefore = 0
        for ((mode, ability) in modes.withIndex()) {
            val steps = targetingSteps(ability).size
            // Modes keep their printed order. Unless one can be chosen twice, the steps before this
            // one number at most those of the modes printed before it that could be chosen.
            val first = if (root.hasParam("CanRepeatModes")) 0 else (index - stepsBefore).coerceAtLeast(0)
            for (step in first..minOf(index, steps - 1)) {
                modeTargetingStep(card, root, mode, step)?.takeIf { candidateIds(it) == offered }?.let { return it }
            }
            if (couldBeChosen(root, ability)) stepsBefore += steps
        }
        return null
    }

    /**
     * Targeting step [step] of [root]'s mode [mode], chained under a copy of [root] as a chosen mode
     * is. Its earlier steps hold the targets Forge's AI picks for them, which a later one can depend on.
     */
    private fun modeTargetingStep(
        card: Card,
        root: SpellAbility,
        mode: Int,
        step: Int,
    ): SpellAbility? {
        val copy = root.copy(card, seatPlayer, false, true)
        val chosen = copy.getAdditionalAbilityList("Choices").orEmpty().getOrNull(mode) ?: return null
        CharmEffect.chainAbilities(copy, mutableListOf(chosen))
        val steps = targetingSteps(copy.subAbility).onEach { it.activatingPlayer = seatPlayer }
        val asked = steps.getOrNull(step) ?: return null
        for (earlier in steps.take(step)) {
            if (askAi("chooseTargetsFor") { aiController.chooseTargetsFor(earlier) } != true) return null
        }
        return asked
    }

    /**
     * Forge does not offer a mode that needs a target and has none. The rebuilt board cannot tell that
     * for a target on the stack, nor for one that may depend on X.
     */
    private fun couldBeChosen(
        root: SpellAbility,
        mode: SpellAbility,
    ): Boolean {
        if (!mode.usesTargeting() || paysX(root) || ZoneType.Stack in mode.targetRestrictions.zone) return true
        mode.activatingPlayer = seatPlayer
        return mode.minTargets == 0 || mode.targetRestrictions.hasCandidates(mode)
    }

    private fun targetingSteps(mode: SpellAbility?): List<SpellAbility> =
        generateSequence(mode) { it.subAbility }.filter { it.usesTargeting() }.toList()

    private fun candidateIds(ability: SpellAbility): Set<Int> =
        ability.targetRestrictions.getAllCandidates(ability).mapNotNullTo(mutableSetOf()) { targetInstanceId(it) }

    /**
     * True if [instanceId] is on the opponent's side (fallback-target preference).
     * Cards compare by controller. An id with no card mapping is a player target
     * — players use their seatId as targeting instanceId — so compare seats;
     * without this, player-target spells sorted both players equal and the
     * fallback aimed at whoever sorted first: ourselves.
     */
    private fun isEnemyTarget(instanceId: Int): Boolean {
        val card = cardForInstance(instanceId)
        if (card != null) return card.controller != seatPlayer
        return instanceId != seatId.value && bridge.seatIds.any { it.value == instanceId }
    }

    fun canChooseCastingTimeOptions(msg: GREToClientMessage): Boolean {
        if (!msg.hasCastingTimeOptionsReq()) return false
        val options = msg.castingTimeOptionsReq.castingTimeOptionReqList
        return isManaTypeCto(options) ||
            isSimpleModalCto(options) ||
            isSingleOptionalCostCto(options) ||
            isSingleChooseXCto(options)
    }

    internal fun chooseCastingTimeOptions(msg: GREToClientMessage): SimDecision? {
        if (!canChooseCastingTimeOptions(msg)) return null
        return chooseManaTypeCastingTimeOptions(msg)?.let { SimDecision.ManaTypeChoices(it) }
            ?: chooseModalCastingTimeOptions(msg)
            ?: chooseOptionalCastingTimeOptions(msg)
            ?: chooseXCastingTimeOptions(msg)
    }

    private fun chooseManaTypeCastingTimeOptions(msg: GREToClientMessage): List<Pair<Int, ManaColor>>? {
        val options = msg.castingTimeOptionsReq.castingTimeOptionReqList
        if (!isManaTypeCto(options)) return null
        return options.map { option ->
            val color = option.selectManaTypeReq.manaColorsList.firstOrNull { it != ManaColor.TwoGeneric } ?: ManaColor.TwoGeneric
            option.ctoId to color
        }
    }

    private fun chooseModalCastingTimeOptions(msg: GREToClientMessage): SimDecision.ModalChoice? {
        if (!isSimpleModalCto(msg.castingTimeOptionsReq.castingTimeOptionReqList)) return null
        val option =
            msg.castingTimeOptionsReq.castingTimeOptionReqList
                .single()
        val modal = option.modalReq
        val modalGrpIds = modal.modalOptionsList.map { it.grpId }
        val context = promptRuntimes.modalChoices.aiContext()
        val (sa, indices) =
            if (context != null) {
                context.sourceAbility to context.possibleFullIndices
            } else {
                rebuiltModalSpell(option.affectedId, modal.abilityGrpId, modalGrpIds) ?: return null
            }
        val possible =
            modalPossibleAbilities(
                sa,
                indices,
                modalGrpIds.size,
            ) ?: return null
        // Forge's fallback asks Charm AI, which reads the ability's Choices, not the callback list.
        if (context == null) sa.setAdditionalAbilityList("Choices", possible)
        modalChoiceGrpIds(sa.chosenList, possible, modalGrpIds)?.let {
            return SimDecision.ModalChoice(option.ctoId, it)
        }
        modalChoiceGrpIds(subAbilityChain(sa.subAbility), possible, modalGrpIds)?.let {
            return SimDecision.ModalChoice(option.ctoId, it)
        }
        val previousSub = sa.subAbility
        val previousChosen = sa.chosenList
        val chosen =
            try {
                sa.subAbility = null
                askAi("chooseModeForAbility") { aiController.chooseModeForAbility(sa, possible, 1, 1, false) }
            } finally {
                sa.subAbility = previousSub
                sa.chosenList = previousChosen
            } ?: return null
        return modalChoiceGrpIds(chosen, possible, modalGrpIds)?.let {
            SimDecision.ModalChoice(option.ctoId, it)
        }
    }

    /** Match the supplied modes to the source spell's printed choices on a disposable ability. */
    private fun rebuiltModalSpell(
        sourceId: Int,
        parentGrpId: Int,
        offeredGrpIds: List<Int>,
    ): Pair<SpellAbility, List<Int>>? {
        val card = cardForInstance(sourceId) ?: return null
        val modes = bridge.cardGrpId(card)?.let(bridge.cardRepository::lookupModalOptions) ?: return null
        if (parentGrpId != modes.parentGrpId) return null
        val indices = offeredGrpIds.map { modes.childGrpIds.indexOf(it).takeIf { index -> index >= 0 } ?: return null }
        if (indices.distinct().size != indices.size) return null
        val printed =
            card.spellAbilities.singleOrNull {
                it.isSpell &&
                    it.api == ApiType.Charm &&
                    it.getAdditionalAbilityList("Choices")?.size == modes.childGrpIds.size
            } ?: return null
        // A card still in its casting zone has not taken on its spell controller yet.
        val caster = if (card.isInZone(ZoneType.Stack)) card.controller else seatPlayer
        return printed.copy(card, caster, false, true) to indices
    }

    private fun chooseOptionalCastingTimeOptions(msg: GREToClientMessage): SimDecision.OptionalCost? {
        val options = msg.castingTimeOptionsReq.castingTimeOptionReqList
        if (!isSingleOptionalCostCto(options)) return null
        val costOption = options.first { !it.isRequired }
        val card = cardForInstance(costOption.affectedId) ?: return null
        val sa = getAllCastableAbilities(card, seatPlayer, checkTiming = false).firstOrNull() ?: return null
        sa.activatingPlayer = seatPlayer
        val optionalCosts = GameActionUtil.getOptionalCostValues(sa)
        if (optionalCosts.size != 1) return null
        val chosen = askAi("chooseOptionalCosts") { aiController.chooseOptionalCosts(sa, optionalCosts) } ?: return null
        return if (optionalCostChosen(chosen, optionalCosts.single())) {
            SimDecision.OptionalCost(costOption.ctoId, costOption.castingTimeOptionType)
        } else {
            SimDecision.OptionalCost.DECLINE
        }
    }

    private fun chooseXCastingTimeOptions(msg: GREToClientMessage): SimDecision.CastingTimeX? {
        val options = msg.castingTimeOptionsReq.castingTimeOptionReqList
        if (!isSingleChooseXCto(options)) return null
        val option = options.single()
        val card = cardForInstance(option.affectedId) ?: return null
        val sa = xAbility(card) ?: return null
        val req = option.numericInputReq
        val min = req.minValue.coerceAtLeast(0)
        val max = ComputerUtilCost.setMaxXValue(sa, seatPlayer, false).coerceAtMost(req.maxValue)
        if (max < min) return null
        val chosen = askAi("chooseCastingTimeX") { aiController.chooseNumber(sa, "Choose X", min, max) } ?: return null
        if (chosen !in min..max) return null
        return SimDecision.CastingTimeX(option.ctoId, chosen)
    }

    private fun optionalCostChosen(
        chosen: List<OptionalCostValue>,
        option: OptionalCostValue,
    ): Boolean = chosen.any { it.type == option.type && it.cost.toString() == option.cost.toString() }

    private fun isSimpleModalCto(options: List<wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionReq>): Boolean {
        if (options.size != 1) return false
        val option = options.single()
        if (option.castingTimeOptionType != CastingTimeOptionType.Modal_a7b4 || !option.hasModalReq()) return false
        val modal = option.modalReq
        return modal.minSel == 1 && modal.maxSel == 1 && modal.modalOptionsCount > 0
    }

    private fun isManaTypeCto(options: List<wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionReq>): Boolean =
        options.isNotEmpty() &&
            options.all {
                it.ctoId > 0 &&
                    it.isRequired &&
                    it.castingTimeOptionType == CastingTimeOptionType.ManaType &&
                    it.hasSelectManaTypeReq()
            }

    private fun isSingleOptionalCostCto(options: List<wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionReq>): Boolean {
        if (options.size != 2) return false
        val costOptions = options.filter { !it.isRequired }
        val doneOptions = options.filter { it.isRequired && it.castingTimeOptionType == CastingTimeOptionType.Done }
        if (costOptions.size != 1 || doneOptions.size != 1) return false
        val costOption = costOptions.single()
        return costOption.ctoId > 0 &&
            costOption.affectedId != 0 &&
            costOption.castingTimeOptionType == CastingTimeOptionType.Kicker
    }

    private fun modalChoiceGrpIds(
        chosen: List<AbilitySub>?,
        possible: List<AbilitySub>,
        modalGrpIds: List<Int>,
    ): List<Int>? {
        if (chosen?.size != 1) return null
        val selected = chosen.single()
        val index =
            possible.indexOf(selected).takeIf { it >= 0 }
                ?: selected.description?.let { description ->
                    possible.indexOfFirst { it.description == description }.takeIf { it >= 0 }
                }
                ?: return null
        return listOf(modalGrpIds.getOrNull(index) ?: return null)
    }

    private fun subAbilityChain(first: AbilitySub?): List<AbilitySub> {
        val result = mutableListOf<AbilitySub>()
        var current = first
        while (current != null) {
            result += current
            current = current.subAbility
        }
        return result
    }

    private fun modalPossibleAbilities(
        sa: SpellAbility,
        possibleFullIndices: List<Int>,
        modalOptionCount: Int,
    ): MutableList<AbilitySub>? {
        if (possibleFullIndices.size != modalOptionCount) return null
        val fullList = sa.getAdditionalAbilityList("Choices") ?: return null
        return possibleFullIndices.map { idx -> fullList.getOrNull(idx) ?: return null }.toMutableList()
    }

    private fun selectNCount(req: SelectNReq): Int {
        val min = req.minSel.coerceAtLeast(0)
        val max = if (req.maxSel > 0) req.maxSel else min
        return min.coerceAtMost(max)
    }

    private fun cardForInstance(instanceId: Int): Card? {
        if (instanceId == 0) return null
        val forgeId = bridge.getForgeCardId(InstanceId(instanceId)) ?: return null
        return bridge.findCard(forgeId)
    }

    private fun instanceIdForCard(card: Card): Int = bridge.instanceId(card)

    private fun targetInstanceId(target: GameObject): Int? =
        when (target) {
            is Card -> instanceIdForCard(target)
            is Player -> bridge.seatOf(target)?.value
            is SpellAbility -> target.takeIf { it.isSpell }?.hostCard?.let(::instanceIdForCard)
            else -> null
        }

    private fun ColorSet.toStaticColorIds(): List<Int> =
        buildList {
            if (hasWhite()) StaticChoiceIds.colorIdForMask(MagicColor.WHITE)?.let(::add)
            if (hasBlue()) StaticChoiceIds.colorIdForMask(MagicColor.BLUE)?.let(::add)
            if (hasBlack()) StaticChoiceIds.colorIdForMask(MagicColor.BLACK)?.let(::add)
            if (hasRed()) StaticChoiceIds.colorIdForMask(MagicColor.RED)?.let(::add)
            if (hasGreen()) StaticChoiceIds.colorIdForMask(MagicColor.GREEN)?.let(::add)
        }

    /** Whether Forge AI was asked anything since [clearAsked], also when it threw. */
    internal var asked = false
        private set

    internal fun clearAsked() {
        asked = false
    }

    private var askAiDepth = 0

    private fun <T> askAi(
        label: String,
        block: () -> T,
    ): T? {
        // Layer the AI controller above active player-control effects so
        // Forge-AI internals that cast player.getController() see PlayerControllerAi.
        // The fixed slot is shared, so nested consults only add/remove at depth 0.
        var result: T? = null
        var threw: Throwable? = null
        // Forge applies mana conversions to a payment only while no player is named as controlling the payer.
        if (askAiDepth == 0) seatPlayer.addController(Long.MAX_VALUE, null, aiController, false)
        asked = true
        askAiDepth += 1
        try {
            result = leyline.bridge.AutomaticPayer.keepingConversions(seatPlayer, block)
        } catch (t: Throwable) {
            threw = t
        } finally {
            askAiDepth -= 1
            if (askAiDepth == 0) seatPlayer.removeController(Long.MAX_VALUE, false)
        }
        val failure = threw
        if (failure != null) {
            log.warn(
                "Forge AI {} threw: {}: {} at {}",
                label,
                failure::class.simpleName,
                failure.message,
                failure.stackTrace.firstOrNull(),
            )
        }
        return result
    }

    companion object {
        private val log = LoggerFactory.getLogger(ForgeAiPolicy::class.java)

        /** How Forge marks a step it asks the player about before doing it. */
        private val OPTIONAL_STEP_PARAMS =
            listOf(
                "Optional",
                "OptionalDecider",
                "OptionalForEach",
                "RevealOptional",
                "RepeatOptional",
                "MayShuffle",
            )
    }
}

private fun snapshotCardAbilityTargets(game: Game): List<Pair<SpellAbility, TargetChoices>> =
    game.cardsInGame
        .flatMap { card ->
            card.allSpellAbilities.flatMap { root ->
                generateSequence(root) { it.subAbility }.filter { it.usesTargeting() }.toList()
            }
        }.map { ability -> ability to ability.targets.clone() }

private fun isSingleChooseXCto(options: List<wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionReq>): Boolean {
    if (options.size != 1) return false
    val option = options.single()
    return option.ctoId > 0 &&
        option.isRequired &&
        option.castingTimeOptionType == CastingTimeOptionType.ChooseX_a7b4 &&
        option.hasNumericInputReq()
}

/** What `PlayerControllerAi.chooseCardName` returns when it finds nothing to name. */
private const val FORGE_LAST_RESORT_NAME = "Morphling"

internal sealed interface ExpectedCastVariant {
    data object Base : ExpectedCastVariant

    data class Alternative(
        val alternativeGrpId: Int,
    ) : ExpectedCastVariant

    data object UnresolvedAlternative : ExpectedCastVariant
}

internal fun chooseCastActionByVariant(
    candidates: List<Action>,
    variant: ExpectedCastVariant,
): Action? =
    when (variant) {
        ExpectedCastVariant.Base -> candidates.firstOrNull { it.alternativeGrpId == 0 }
        is ExpectedCastVariant.Alternative -> candidates.firstOrNull { it.alternativeGrpId == variant.alternativeGrpId }
        ExpectedCastVariant.UnresolvedAlternative -> null
    }

/**
 * Validate AI-chosen sacrifice ids against the cost selection contract:
 * every id must be an offered candidate, chosen exactly once, and the count
 * or total power must satisfy the selection's min/max. Null means "no usable AI decision".
 */
internal fun effectCostSelectionIds(
    chosenIds: List<Int>,
    selection: SelectNReq,
    totalPower: Boolean = false,
): List<Int>? {
    if (chosenIds.isEmpty()) return null
    val allowed = selection.idsList.toSet()
    if (chosenIds.any { it == 0 || it !in allowed }) return null
    if (chosenIds.distinct().size != chosenIds.size) return null
    val min = selection.minSel.coerceAtLeast(0)
    val max = if (selection.maxSel > 0) selection.maxSel else min
    val amount =
        if (totalPower) {
            if (selection.weightsCount != selection.idsCount) return null
            val weights = selection.idsList.zip(selection.weightsList).toMap()
            chosenIds.sumOf { weights.getValue(it).toLong() }
        } else {
            chosenIds.size.toLong()
        }
    if (amount !in min.toLong()..max.toLong()) return null
    return chosenIds
}

internal fun sacrificeCostSelectionIds(
    chosenIds: List<Int>,
    selection: SelectNReq,
): List<Int>? = effectCostSelectionIds(chosenIds, selection)

/**
 * The [count] allowed colours most common among [player]'s own cards: the answer for a colour
 * choice no ability can be consulted about. Ties, and colours no card has, keep WUBRG order.
 */
internal fun prominentOwnColors(
    cardsInGame: Iterable<Card>,
    player: Player,
    allowed: ColorSet,
    count: Int,
): ColorSet? {
    val own = CardLists.filterControlledBy(cardsInGame, player)
    val names =
        ComputerUtilCard
            .getColorByProminence(own)
            .filter { allowed.hasAnyColor(MagicColor.fromName(it).toInt()) }
            .take(count)
    return names.takeIf { it.isNotEmpty() }?.let { ColorSet.fromNames(it) }
}

internal fun allowedStaticColorIds(
    req: SelectNReq,
    promptStaticOptionIds: List<Int>,
): List<Int> {
    val ids =
        req.idsList
            .ifEmpty { promptStaticOptionIds }
            .ifEmpty {
                listOfNotNull(
                    StaticChoiceIds.colorIdForMask(MagicColor.WHITE),
                    StaticChoiceIds.colorIdForMask(MagicColor.BLUE),
                    StaticChoiceIds.colorIdForMask(MagicColor.BLACK),
                    StaticChoiceIds.colorIdForMask(MagicColor.RED),
                    StaticChoiceIds.colorIdForMask(MagicColor.GREEN),
                )
            }
    return ids.distinct()
}

internal fun colorSetFromStaticIds(ids: List<Int>): ColorSet {
    val mask =
        ids.fold(0) { acc, id ->
            acc or
                when (id) {
                    StaticChoiceIds.colorIdForMask(MagicColor.WHITE) -> MagicColor.WHITE.toInt()
                    StaticChoiceIds.colorIdForMask(MagicColor.BLUE) -> MagicColor.BLUE.toInt()
                    StaticChoiceIds.colorIdForMask(MagicColor.BLACK) -> MagicColor.BLACK.toInt()
                    StaticChoiceIds.colorIdForMask(MagicColor.RED) -> MagicColor.RED.toInt()
                    StaticChoiceIds.colorIdForMask(MagicColor.GREEN) -> MagicColor.GREEN.toInt()
                    else -> 0
                }
        }
    return ColorSet.fromMask(mask)
}

/**
 * The ability a prompt belongs to when no prompt-bound ability exists. A hosted game's stack top is
 * the live entry, so it leads. A hydrated game's stack holds imported entries that may belong to
 * another source, so only the entry imported under the prompt's source counts there, before the
 * card rebuild.
 */
internal fun <T : Any> pendingAbility(
    hydrated: Boolean,
    imported: () -> T?,
    stackTop: () -> T?,
    rebuilt: () -> T?,
): T? = if (hydrated) imported() ?: rebuilt() else stackTop() ?: rebuilt()
