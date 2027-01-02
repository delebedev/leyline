package leyline.bridge.forge

import com.google.common.collect.ListMultimap
import forge.LobbyPlayer
import forge.ai.ComputerUtilAbility
import forge.ai.ComputerUtilMana
import forge.ai.ManaXQuote
import forge.card.ColorSet
import forge.card.ICardFace
import forge.card.MagicColor
import forge.card.mana.ManaCost
import forge.card.mana.ManaCostShard
import forge.game.Game
import forge.game.GameActionUtil
import forge.game.GameEntity
import forge.game.GameObject
import forge.game.GameStage
import forge.game.ability.AbilityKey
import forge.game.ability.AbilityUtils
import forge.game.ability.ApiType
import forge.game.card.Card
import forge.game.card.CardCollection
import forge.game.card.CardCollectionView
import forge.game.card.CardFactoryUtil
import forge.game.card.CardLists
import forge.game.card.CardView
import forge.game.combat.Combat
import forge.game.cost.Cost
import forge.game.cost.CostBlight
import forge.game.cost.CostDecisionMakerBase
import forge.game.cost.CostDiscard
import forge.game.cost.CostEnlist
import forge.game.cost.CostExile
import forge.game.cost.CostForage
import forge.game.cost.CostPart
import forge.game.cost.CostPartMana
import forge.game.cost.CostPartWithList
import forge.game.cost.CostPayLife
import forge.game.cost.CostPutCounter
import forge.game.cost.CostReturn
import forge.game.cost.CostSacrifice
import forge.game.cost.CostTapType
import forge.game.cost.CostUntapType
import forge.game.keyword.Keyword
import forge.game.keyword.KeywordInterface
import forge.game.mana.ManaConversionMatrix
import forge.game.mana.ManaCostBeingPaid
import forge.game.phase.PhaseType
import forge.game.player.DelayedReveal
import forge.game.player.PlaySpellAbility
import forge.game.player.Player
import forge.game.player.PlayerActionConfirmMode
import forge.game.player.PlayerController.AttackCostResult
import forge.game.player.PlayerView
import forge.game.replacement.ReplacementEffect
import forge.game.replacement.ReplacementType
import forge.game.spellability.AbilitySub
import forge.game.spellability.OptionalCostValue
import forge.game.spellability.SpellAbility
import forge.game.spellability.SpellAbilityView
import forge.game.spellability.StackItemView
import forge.game.spellability.TargetChoices
import forge.game.staticability.StaticAbility
import forge.game.staticability.StaticAbilityAssignCombatDamageAsUnblocked
import forge.game.trigger.WrappedAbility
import forge.game.zone.ZoneType
import forge.player.PlayerControllerHuman
import forge.player.TargetSelectionResult
import forge.util.Localizer
import forge.util.collect.FCollection
import forge.util.collect.FCollectionView
import leyline.bridge.ActionAvailability
import leyline.bridge.AffordabilityDiagnostics
import leyline.bridge.AttackManaTax
import leyline.bridge.AutomaticPayer
import leyline.bridge.CompanionAction
import leyline.bridge.NonInteractiveScope
import leyline.bridge.aiPaysUnlessCost
import leyline.bridge.bootstrap.designatedCompanion
import leyline.bridge.coord.CostPaymentCoordinator
import leyline.bridge.coord.LifeBidding
import leyline.bridge.coord.OpeningHandActionCoordinator
import leyline.bridge.coord.PriorityLoopCoordinator
import leyline.bridge.coord.PriorityPolicyRuntime
import leyline.bridge.coord.SpellExecutor
import leyline.bridge.coord.StaticChoiceCoordinator
import leyline.bridge.coord.TargetingCoordinator
import leyline.bridge.handoff.AutomaticAnswerRule
import leyline.bridge.handoff.BLOCKING_PROMPT_FALLBACK_TIMEOUT_MS
import leyline.bridge.handoff.BlockingInteraction
import leyline.bridge.handoff.BlockingInteractionRuntime
import leyline.bridge.handoff.CardNameInputGate
import leyline.bridge.handoff.CastChoices
import leyline.bridge.handoff.CommanderReturnPromptContext
import leyline.bridge.handoff.CommanderZone
import leyline.bridge.handoff.ForgeAmountQuestion
import leyline.bridge.handoff.ForgeQuestion
import leyline.bridge.handoff.GameActionBridge
import leyline.bridge.handoff.GraveyardExileFilter
import leyline.bridge.handoff.InteractivePromptBridge
import leyline.bridge.handoff.ModalCastCancelledException
import leyline.bridge.handoff.MulliganBridge
import leyline.bridge.handoff.NumericInputGate
import leyline.bridge.handoff.OptionalActionGate
import leyline.bridge.handoff.OptionalActionPrompt
import leyline.bridge.handoff.OwnerContext
import leyline.bridge.handoff.PromptRequest
import leyline.bridge.handoff.PromptRouteResolver
import leyline.bridge.handoff.PromptSemantic
import leyline.bridge.handoff.PromptSideEffect
import leyline.bridge.handoff.RuntimeHorizonMode
import leyline.bridge.handoff.TargetingCandidateValue
import leyline.bridge.handoff.askingAbility
import leyline.bridge.handoff.blockingPromptTimeout
import leyline.bridge.handoff.keepHandLookPrivate
import leyline.bridge.handoff.recordChosenPile
import leyline.bridge.interaction.ChooseSingleEntityPlanner
import leyline.bridge.interaction.ConfirmActionPlan
import leyline.bridge.interaction.ConfirmActionPlanner
import leyline.bridge.interaction.ForgeMessages
import leyline.bridge.interaction.OptionalActionPrompts
import leyline.bridge.interaction.OptionalPromptCatalog
import leyline.bridge.interaction.OptionalReplacementRun
import leyline.bridge.interaction.RevealKnowledge
import leyline.bridge.interaction.SearchZoneRun
import leyline.bridge.interaction.SpellAbilityShapes
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.SeatId
import leyline.bridge.types.Seating
import leyline.bridge.types.toCandidateRefs
import leyline.game.data.KeywordAbilityIds
import leyline.game.mapping.PromptIds
import org.apache.commons.lang3.tuple.ImmutablePair
import org.slf4j.LoggerFactory
import java.util.function.Predicate

/**
 * The single integration point between Forge's rules engine and our session layer.
 * Extends [PlayerControllerHuman] so all 157 interactive methods route through
 * [InteractivePromptBridge] via [ClientGuiGame]; the ~42 methods PCHuman implements
 * with desktop-only classes (InputConfirm, InputSelectCardsFromList, FModel,
 * GuiBase) are overridden here.
 *
 * ## Single-inheritance constraint
 *
 * Forge calls `controller.chooseSpellAbilityToPlay()`, `chooseSingleEntityForEffect(...)`,
 * etc. via a [forge.game.player.PlayerController] field on [Player].
 * That field holds a concrete subclass; virtual dispatch is the only mechanism.
 * There is no composition escape hatch, no delegation annotation reaching PCHuman's
 * protected state, no handler-map registration. **The class shape is non-negotiable**:
 * every override must stay on this class. The implementation behind each override
 * is not — and should not — live inside the class.
 *
 * Composition replacement is a non-goal. PCHuman does useful work for ~130 methods
 * we do not override; breaking the chain would require re-implementing all of them.
 *
 * ## Coordinators and helpers
 *
 * An override body longer than ~5 lines moves into a **coordinator** (slice of the
 * override surface — multiple related overrides grouped by our concern) or a
 * **helper** (single shared lifecycle or pure-function cluster). Both are plain
 * classes; the override becomes a thin delegation.
 *
 * Current coordinators:
 * - [PriorityLoopCoordinator] — `chooseSpellAbilityToPlay`, combat declarations,
 *   combat-damage assignment, decision logging. Uses [GameActionBridge].
 * - [TargetingCoordinator] — single-entity and multi-entity choice, targeting,
 *   reveals, discards, sacrifices, zone ordering. Writes bridge flag-contract fields.
 * - [CostPaymentCoordinator] — convoke/improvise, keyword-cost binary, optional
 *   costs, shock-land pay-life, AI mana payment.
 * - [StaticChoiceCoordinator] — static enum selections for color, subtype,
 *   parity-like binary choices, and parity-flavoured confirmations.
 *
 * Current helpers:
 * - [SpellExecutor] — the `executeCastSpell` / `executeActivateAbility` /
 *   `executeActivateMana` / `executePlayLand` cluster. Called only from
 *   `chooseSpellAbilityToPlay` inside [PriorityLoopCoordinator].
 * - [OptionalActionGate] — publishes typed optional interactions through the
 *   match coordinator for confirm callbacks and optional costs.
 *
 * ## State ownership
 *
 * Interaction windows and live response handles belong to the match coordinator.
 * Priority policy and settings state live in [PriorityPolicyRuntime]. This
 * controller only supplies Forge's callback surface and delegates decisions to
 * the runtime owner.
 *
 * Coordinators receive the callback surface through [OwnerContext]. The priority
 * coordinator receives [PriorityPolicyRuntime] explicitly because policy state is
 * not part of that handoff. Prompt side-effects (reveal lifecycle, legend-rule
 * victims, searched-to-hand cards, optional-cost stash) flow through the typed
 * [leyline.bridge.handoff.PromptJournal] on [InteractivePromptBridge]; the priority-loop "prompt just
 * resolved" flag lives on [leyline.bridge.types.PrioritySignal].
 *
 * ## Anti-patterns (enforced)
 *
 * - **No coordinator-to-coordinator calls.** Inter-coordinator communication goes
 *   through [OwnerContext] or Forge engine state.
 * - **No reflection or dispatch tables.** Route override → coordinator via direct
 *   Kotlin calls.
 * - **No `suspend` conversion.** Engine callbacks keep their synchronous Forge contract.
 * - **No per-mechanic split** (`MadnessOverrides`, `FlashbackOverrides` etc.) —
 *   fractures the surface along the wrong axis.
 * - **No generic `ChoiceHandler<T>` abstraction.** Forge's signatures diverge too
 *   much; coordinators should look like "a class full of related methods."
 * - **No mechanical method-count splitting.** A coordinator's one-sentence purpose
 *   test is the gate.
 * - **No over-extraction.** A 2-method coordinator with no shared helpers is
 *   ceremony, not structure — the confirmation cluster and mulligan overrides
 *   were deliberately left on this class for that reason.
 *
 * ## Adding a new override
 *
 * When Forge adds a callback, or when a mechanic forces us to override a PCHuman
 * method we previously inherited:
 *
 * 1. **Trivial body (≤ 5 lines, direct `bridge.requestChoice` or `super` call)?**
 *    Keep it here. Update [PlayerControllerStructureTest]'s expected override
 *    set in the same commit.
 * 2. **Fits an existing coordinator's concern?** Add a method there, delegate.
 * 3. **Shares a lifecycle pattern with other overrides** (e.g. a blocking interaction)?
 *    Route it through the match-scoped interaction runtime.
 * 4. **New concern that does not fit any existing coordinator?** Propose a new
 *    coordinator; justify it against the anti-patterns above.
 *
 * The structure test is the guardrail: it fails when the override surface differs
 * from the expected set, forcing this class and the test to stay in sync.
 *
 * ## Threading
 *
 * Every override runs on the Forge engine thread. Input callbacks publish a complete
 * committed interaction before blocking; the session thread submits immutable answers.
 * Match-cut preparation and publication run under the coordinator feed lock.
 * Consequences for every coordinator:
 *
 * - A missing or slow override blocks the entire game loop.
 * - Client-visible and state-only priority stops publish their coordinator-owned
 *   batch before the engine blocks; safe direct skips publish nothing.
 * - Engine callbacks must not hold Forge mutation locks while waiting for input.
 * - Session handlers may only drain committed batches and submit answers.
 *
 * See `docs/bridge-threading.md` for ownership, lock-order, and residual-path contracts.
 */
@Suppress("LargeClass", "LongParameterList") // Forge dispatches via single inheritance; bridge callbacks stay explicit.
class PlayerController(
    game: Game,
    player: Player,
    lobbyPlayer: LobbyPlayer,
    private val bridge: InteractivePromptBridge,
    private val seating: Seating,
    private val actionBridge: GameActionBridge? = null,
    private val mulliganBridge: MulliganBridge? = null,
    private val priorityPolicy: PriorityPolicyRuntime = PriorityPolicyRuntime(),
    private val runtimeHorizonMode: RuntimeHorizonMode = RuntimeHorizonMode.Direct,
    private val onStateChanged: (() -> Unit)? = null,
    private val onCompanionToHand: ((SpellAbility) -> Unit)? = null,
    val smartPhaseSkip: Boolean = true,
    private val interactionRuntime: BlockingInteractionRuntime,
    private val concedeLeavers: () -> Boolean,
    private val viewerSeatId: SeatId = seating.seatOf(player),
    private val affordabilityDiagnostics: AffordabilityDiagnostics? = null,
    private val onManaPaymentFailed: (() -> Unit)? = null,
    private val startingPlayer: (() -> Player)? = null,
) : PlayerControllerHuman(game, player, lobbyPlayer),
    OwnerContext {
    /** Optional, numeric and damage prompts have a deadline only when the seat has a prompt failsafe. */
    private val promptDeadlines = bridge.timeoutMs != null
    private val optionalActionGate = OptionalActionGate(actionBridge, interactionRuntime, promptDeadlines)

    /** What Forge asked behind the optional action or optional mana payment this player is answering now. */
    internal val openQuestion: ForgeQuestion? get() = optionalActionGate.openQuestion
    private val numericInputGate = NumericInputGate(actionBridge, interactionRuntime, promptDeadlines)

    /** What Forge asked behind the amount this player is choosing now, when a resolving effect asks for it. */
    internal val openAmountQuestion: ForgeAmountQuestion?
        get() = numericInputGate.openQuestion?.takeIf { game.stack.isResolving }
    private val cardNameInputGate = CardNameInputGate(interactionRuntime)
    private val spellExecutor = SpellExecutor(game, player, bridge)
    private val targetingCoordinator =
        TargetingCoordinator(
            bridge,
            seating,
            viewerSeatId = viewerSeatId,
            currentSourceEntityId = ::currentSourceEntityId,
            isCastingSpell = { activeSourceIsSpell },
            currentStackAbilityId = ::currentStackAbilityId,
        )
    private val costPaymentCoordinator = CostPaymentCoordinator(bridge, player, optionalActionGate)
    private val openingHandActions =
        OpeningHandActionCoordinator(interactionRuntime) {
            blockingPromptTimeout(promptDeadlines, actionBridge?.getTimeoutMs(), BLOCKING_PROMPT_FALLBACK_TIMEOUT_MS)
        }

    private fun currentStackAbilityId(callbackAbility: SpellAbility?): Int? =
        game.stack
            .firstOrNull()
            ?.takeIf { it.isAbility }
            ?.spellAbility
            ?.takeIf { stackAbility ->
                val effect = (stackAbility as? WrappedAbility)?.wrappedAbility ?: stackAbility
                callbackAbility == null || callbackAbility.rootAbility === effect || callbackAbility.rootAbility === stackAbility
            }?.id

    /**
     * The IDs a non-spell ability asking for a number may be projected under: its wrapper on the
     * stack, then the ID a trigger still being put on the stack is reserved under.
     */
    private fun numericSourceAbilityIds(sa: SpellAbility): List<Int> =
        if (sa.isSpell) {
            emptyList()
        } else {
            listOfNotNull(currentStackAbilityId(sa), sa.rootAbility.id).filter { it > 0 }.distinct()
        }

    fun forControlledPlayer(controlledPlayer: Player): PlayerController =
        PlayerController(
            game = game,
            player = controlledPlayer,
            lobbyPlayer = lobbyPlayer,
            bridge = bridge,
            seating = seating,
            actionBridge = actionBridge,
            mulliganBridge = mulliganBridge,
            priorityPolicy = priorityPolicy,
            runtimeHorizonMode = runtimeHorizonMode,
            onStateChanged = onStateChanged,
            onCompanionToHand = onCompanionToHand,
            smartPhaseSkip = smartPhaseSkip,
            interactionRuntime = interactionRuntime,
            concedeLeavers = concedeLeavers,
            viewerSeatId = viewerSeatId,
            affordabilityDiagnostics = affordabilityDiagnostics,
            onManaPaymentFailed = onManaPaymentFailed,
        )

    /**
     * Forge's GUI singleton does not identify the runtime decision owner.
     * Resolve the human interface from the retained viewer seat on the engine thread.
     */
    override fun isGuiPlayer(): Boolean = viewerSeatId == seating.humanSeat

    private val staticChoiceCoordinator = StaticChoiceCoordinator(bridge)
    private val lifeBidding = LifeBidding(staticChoiceCoordinator, numericInputGate)
    private val searchZoneRun = SearchZoneRun()
    private val optionalReplacements = OptionalReplacementRun()
    private var activeSpellSourceId: Int? = null
    private var activeSourceIsSpell: Boolean = false
    private var targeting: TargetingPass? = null
    private val priorityLoopCoordinator: PriorityLoopCoordinator? =
        actionBridge?.let { ab ->
            PriorityLoopCoordinator(
                owner = this,
                game = game,
                player = player,
                actionBridge = ab,
                priorityPolicy = priorityPolicy,
                runtimeHorizonMode = runtimeHorizonMode,
                smartPhaseSkip = smartPhaseSkip,
                spellExecutor = spellExecutor,
                concedeLeavers = concedeLeavers,
                interactionRuntime = interactionRuntime,
                promptDeadlines = promptDeadlines,
            )
        }

    init {
        setGui(
            ClientGuiGame(
                bridge,
                stackTargetingActive = { targeting?.stackAbility != null },
                currentStackTargetingAbility = { targeting?.stackAbility },
                changingTargets = { targeting?.changesTargets == true },
                currentStackTargetIndex = {
                    targeting?.stackAbility?.let(targetingCoordinator::targetGroupIndex) ?: 1
                },
                currentStackTargetPromptId = {
                    targeting?.stackAbility?.let(targetingCoordinator::effectiveTargetPromptId)
                },
                playerSeatOf = { target ->
                    seating.seatOf(target).value
                },
                playerViewSeatOf = { target ->
                    game.players
                        .firstOrNull { it.id == target.id }
                        ?.let {
                            seating.seatOf(it).value
                        }
                },
                stackTargetCandidate = ::listTargetCandidate,
                currentDividedAllocationAbility = { targeting?.ability },
                beforeDividedAllocation = { targetingCoordinator.recordCompletedTargetSpec(it, withDistributions = false) },
                // An effect (a prevention shield) is divided in the name of the card that created it.
                dividingCardId = { view ->
                    game.findByView(view)?.let { card -> if (card.isImmutable) card.effectSource?.id ?: 0 else card.id } ?: 0
                },
            ).apply {
                unanswered =
                    UnansweredInput(
                        waiting = { inputQueue.input },
                        ability = {
                            val paying =
                                game.costPaymentStack
                                    .peek()
                                    ?.payment
                                    ?.ability
                            paying ?: game.stack.firstOrNull()?.spellAbility
                        },
                    )
            },
        )
    }

    companion object {
        private val log = LoggerFactory.getLogger(PlayerController::class.java)

        /** Script text by which a replacement effect reads its own source card. */
        private val OWN_SOURCE_REFERENCES = listOf("Self", "CARDNAME", "Remembered", "Imprinted", "Chosen")
    }

    /** A mana ability the player activated from a published action, with its published color. */
    private class ManaActivation(
        val ability: SpellAbility,
        var selectedColor: Byte?,
    )

    private var manaActivation: ManaActivation? = null

    /** The manual activation in progress, available while Forge sends its synchronous events. */
    internal val activeManaAbility: SpellAbility? get() = manaActivation?.ability

    /**
     * Runs a player-initiated mana activation on the engine thread. [selectedColor] answers the
     * first color choice of [ability]'s own chain. Color choices of other mana abilities during
     * the activation, such as a mana trigger of an aura on the tapped land, ask the player.
     */
    fun <T> withManaActivation(
        ability: SpellAbility,
        selectedColor: Byte?,
        block: () -> T,
    ): T {
        val previous = manaActivation
        manaActivation = ManaActivation(ability, selectedColor)
        return try {
            block()
        } finally {
            manaActivation = previous
        }
    }

    override fun isAI(): Boolean = false

    // ═══════════════════════════════════════════════════════════════════
    // Overrides for PCHuman methods that use desktop-only classes.
    // Methods using only getGui() calls are inherited and work via ClientGuiGame.
    // ═══════════════════════════════════════════════════════════════════

    // -- Scry / Surveil ------------------------------------------------
    // PCHuman uses FModel.getPreferences + GuiBase + InputConfirm

    override fun arrangeForScry(topN: CardCollection): ImmutablePair<CardCollection, CardCollection> =
        targetingCoordinator.arrangeForScry(topN)

    override fun arrangeForSurveil(topN: CardCollection): ImmutablePair<CardCollection, CardCollection> =
        targetingCoordinator.arrangeForSurveil(topN)

    override fun reveal(
        cards: CardCollectionView,
        zone: ZoneType,
        owner: Player,
        messagePrefix: String?,
        addMsgSuffix: Boolean,
    ) {
        targetingCoordinator.captureReveal(cards, zone, owner, lookOnly = resolvingPrivateLook(), look = resolvingLook())
    }

    override fun reveal(
        cards: List<CardView>,
        zone: ZoneType,
        owner: PlayerView,
        messagePrefix: String?,
        addMsgSuffix: Boolean,
    ) {
        // Library cards in this form are always one player's look. A hand can be a public reveal.
        val lookOnly = zone == ZoneType.Library || resolvingPrivateLook()
        targetingCoordinator.captureReveal(cards, zone, owner, game.players, lookOnly = lookOnly, look = resolvingLook())
    }

    private fun resolvingLook(): Boolean = RevealKnowledge.isLook(game.stack.firstOrNull()?.spellAbility)

    private fun resolvingPrivateLook(): Boolean = SpellAbilityShapes.isPrivateLook(game.stack.firstOrNull()?.spellAbility, player)

    // -- Sacrifice / Destroy ----------------------------------------------
    // PCHuman uses InputSelectCardsFromList

    override fun choosePermanentsToSacrifice(
        sa: SpellAbility?,
        min: Int,
        max: Int,
        validTargets: CardCollectionView,
        message: String?,
    ): CardCollectionView {
        // Optional sacrifice reductions answer from the active policy.
        // Mandatory sacrifices fall through so the refusal surfaces at the bridge.
        if (min == 0) {
            NonInteractiveScope.active?.let { policy ->
                return NonInteractiveAnswers.permanentsToSacrifice(policy, sa, validTargets)
            }
        }
        return targetingCoordinator.choosePermanentsToSacrifice(sa, min, max, validTargets, message)
    }

    override fun choosePermanentsToDestroy(
        sa: SpellAbility?,
        min: Int,
        max: Int,
        validTargets: CardCollectionView,
        message: String?,
    ): CardCollectionView = targetingCoordinator.choosePermanentsToDestroy(min, max, validTargets, message)

    // -- Discard -----------------------------------------------------------
    // PCHuman uses InputSelectCardsFromList

    override fun chooseCardsToDiscardFrom(
        p: Player,
        sa: SpellAbility?,
        validCards: CardCollection,
        min: Int,
        max: Int,
    ): CardCollection = targetingCoordinator.chooseCardsToDiscardFrom(sa, validCards, min, max)

    override fun chooseCardsToDiscardFrom(
        p: Player,
        sa: SpellAbility?,
        validCards: CardCollection,
        min: Int,
        max: Int,
        delayedReveal: DelayedReveal?,
    ): CardCollection = targetingCoordinator.chooseCardsToDiscardFrom(p, sa, validCards, min, max, delayedReveal?.cards)

    override fun chooseCardsToDiscardToMaximumHandSize(nDiscard: Int): CardCollection =
        targetingCoordinator.chooseCardsToDiscardToMaximumHandSize(nDiscard, player.getZone(ZoneType.Hand).cards)

    override fun chooseCardsToRevealFromHand(
        min: Int,
        max: Int,
        valid: CardCollectionView,
    ): CardCollectionView = targetingCoordinator.chooseCardsToRevealFromHand(min, max, valid)

    // -- Generic choose cards for effect -----------------------------------
    // PCHuman uses useSelectCardsInput → InputSelectCardsFromList

    override fun chooseCardsForEffect(
        sourceList: CardCollectionView,
        sa: SpellAbility?,
        title: String?,
        min: Int,
        max: Int,
        isOptional: Boolean,
        params: MutableMap<String, Any>?,
    ): CardCollectionView = targetingCoordinator.chooseCardsForEffect(sourceList, sa, title, min, max, isOptional)

    override fun chooseCardsForEffectMultiple(
        validMap: Map<String, CardCollection>,
        sa: SpellAbility?,
        title: String?,
        isOptional: Boolean,
    ): CardCollection = targetingCoordinator.chooseCardsForEffectMultiple(validMap, sa, title, isOptional)

    // -- Choose single entity ----------------------------------------------
    // PCHuman uses useSelectCardsInput → InputSelectEntitiesFromList

    override fun <T : GameEntity> chooseSingleEntityForEffect(
        optionList: FCollectionView<T>,
        delayedReveal: DelayedReveal?,
        sa: SpellAbility?,
        title: String?,
        isOptional: Boolean,
        targetedPlayer: Player?,
        params: MutableMap<String, Any>?,
    ): T? =
        withChoiceOffer(optionList, delayedReveal, sa) {
            chooseSingleOfferedEntity(optionList, delayedReveal, sa, title, isOptional)
        }

    private fun <T : GameEntity> chooseSingleOfferedEntity(
        optionList: FCollectionView<T>,
        delayedReveal: DelayedReveal?,
        sa: SpellAbility?,
        title: String?,
        isOptional: Boolean,
    ): T? {
        if (sa?.api == ApiType.CompanionChoose) return chooseDesignatedCompanion(optionList, player)
        if (delayedReveal != null &&
            !(
                delayedReveal.zone == setOf(ZoneType.Library) &&
                    ChooseSingleEntityPlanner.isLibrarySearchAbility(sa)
            )
        ) {
            reveal(delayedReveal)
        }
        optionallyPickedToPlay = null
        val chosen =
            targetingCoordinator.chooseSingleEntity(
                optionList,
                sa,
                title,
                isOptional,
                hasDelayedReveal = delayedReveal != null,
                searchedSeatId =
                    delayedReveal
                        ?.takeIf { it.zone == setOf(ZoneType.Library) }
                        ?.owner
                        ?.let { view -> game.players.firstOrNull { it.id == view.id } }
                        ?.let { owner -> seating.seatOf(owner) },
            )
        optionallyPickedToPlay = (chosen as? Card)?.takeIf { isOptional && sa?.api == ApiType.Play }
        return chosen
    }

    /**
     * The card the player picked in a play effect's optional card choice, where choosing
     * nothing declined the cast; [playSaFromPlayEffect] casts it without asking again.
     */
    private var optionallyPickedToPlay: Card? = null

    // chooseSingleCardForZoneChange — inherited from PCHuman, which delegates
    // to our overridden chooseSingleEntityForEffect. No override needed.

    // -- Choose multiple entities ------------------------------------------
    // PCHuman uses useSelectCardsInput → InputSelectEntitiesFromList

    override fun <T : GameEntity> chooseEntitiesForEffect(
        optionList: FCollectionView<T>,
        min: Int,
        max: Int,
        delayedReveal: DelayedReveal?,
        sa: SpellAbility?,
        title: String?,
        targetedPlayer: Player?,
        params: MutableMap<String, Any>?,
    ): List<T> =
        withChoiceOffer(optionList, delayedReveal, sa) {
            if (delayedReveal != null &&
                !(
                    delayedReveal.zone == setOf(ZoneType.Library) &&
                        ChooseSingleEntityPlanner.isLibrarySearchAbility(sa)
                )
            ) {
                reveal(delayedReveal)
            }
            targetingCoordinator.chooseEntities(optionList, min, max, title, sa)
        }

    /** Tells a test observer what Forge lets this seat see for one choice: the options and the delayed reveal. */
    private inline fun <R> withChoiceOffer(
        optionList: FCollectionView<out GameEntity>,
        delayedReveal: DelayedReveal?,
        sa: SpellAbility?,
        choose: () -> R,
    ): R {
        val observer = bridge.choiceOfferObserver ?: return choose()
        observer(
            InteractivePromptBridge.ChoiceOffer(
                sa?.id,
                optionList.filterIsInstance<Card>().mapTo(mutableSetOf()) { ForgeCardId(it.id) },
                delayedReveal?.cards.orEmpty().mapTo(mutableSetOf()) { ForgeCardId(it.id) },
            ),
        )
        try {
            return choose()
        } finally {
            observer(null)
        }
    }

    // -- Targeting ---------------------------------------------------------
    // Seam 2: chooseTargetsFor is inherited from PCHuman, which uses
    // TargetSelection → selectTargetsInteractively() (overridden below
    // in the ADR-010 Seam overrides section). This gives us MustTarget
    // filtering, divided-as-you-choose, multi-part targeting recursion,
    // random targets, and auto-target for single-candidate triggers.

    // -- Confirm -----------------------------------------------------------
    // PCHuman uses desktop InputConfirm; the engine thread executes the callback-local
    // plan through the existing optional gate or static-choice bridge.

    override fun confirmAction(
        sa: SpellAbility?,
        mode: PlayerActionConfirmMode?,
        message: String?,
        options: MutableList<String>?,
        cardToShow: Card?,
        params: MutableMap<String, Any>?,
    ): Boolean {
        searchZoneRun.answer(sa, mode, message)?.let { answer ->
            bridge.recordAutomaticAnswer(
                PromptRequest(
                    promptType = "confirm",
                    message = message ?: "Confirm action?",
                    options = listOf("Yes", "No"),
                    route = PromptRouteResolver.resolve(PromptSemantic.Generic),
                    sourceEntityId = sa?.hostCard?.id?.takeIf { it > 0 },
                ),
                AutomaticAnswerRule.SearchZonesChosen,
                listOf(if (answer) 0 else 1),
            )
            return answer
        }
        return when (val plan = ConfirmActionPlanner.plan(sa, mode, message, options, cardToShow)) {
            is ConfirmActionPlan.Automatic -> {
                bridge.recordAutomaticAnswer(
                    plan.rule,
                    message ?: "Confirm action?",
                    options?.takeIf { it.isNotEmpty() } ?: listOf("Yes", "No"),
                    (cardToShow ?: sa?.hostCard)?.id?.takeIf { it > 0 },
                )
                true
            }
            is ConfirmActionPlan.CommanderReturn -> awaitCommanderReturn(plan.hostCard, sa, "confirmAction:Commander")
            is ConfirmActionPlan.OptionalAction ->
                optionalActionGate.await(
                    hostCard = plan.hostCard,
                    forceSnapshotBeforePrompt = plan.forceSnapshotBeforePrompt,
                    defaultOnTimeout = plan.defaultOnTimeout,
                    logContext = plan.logContext,
                    prompt = plan.prompt,
                    sourceAbilityForgeId =
                        plan.prompt
                            ?.effectSource
                            ?.takeUnless { it.isReplacementAbility }
                            ?.let(::currentStackAbilityId),
                    question = { it.confirmAction(sa, mode, message, options, cardToShow, params) },
                )
            is ConfirmActionPlan.SearchZones ->
                searchZoneRun.start(
                    checkNotNull(sa) { "A zone search confirmation has an ability" },
                    plan,
                    staticChoiceCoordinator.chooseSearchZones(plan, playerSeat()),
                )
            is ConfirmActionPlan.Choice -> staticChoiceCoordinator.confirmAction(plan, message ?: "Confirm action?")
        }
    }

    /**
     * Asks the player to order their own simultaneous triggered abilities (CR 603.3b). Forge
     * asks only when the abilities differ or a trigger orders duplicates; other simultaneous
     * entries, such as copies, keep Forge's own handling.
     */
    override fun orderSimultaneousSa(activePlayerSAs: List<SpellAbility>): List<SpellAbility> {
        val asks =
            activePlayerSAs.size > 1 &&
                activePlayerSAs.all { it.isTrigger } &&
                (
                    activePlayerSAs.any { it.trigger.hasParam("OrderDuplicates") } ||
                        activePlayerSAs.map { it.toString() }.distinct().size > 1
                )
        return if (asks) staticChoiceCoordinator.orderTriggers(activePlayerSAs) else super.orderSimultaneousSa(activePlayerSAs)
    }

    /** Ordered triggers leave Pending one by one as Forge places them; any it could not place leave at the end. */
    override fun orderAndPlaySimultaneousSa(activePlayerSAs: List<SpellAbility>) {
        try {
            super.orderAndPlaySimultaneousSa(activePlayerSAs)
        } finally {
            staticChoiceCoordinator.triggersPlaced()
        }
    }

    private fun playerSeat(): SeatId = seating.seatOf(player)

    /** Replaces PCHuman's desktop InputConfirm for each life-bidding round. */
    override fun confirmBidAction(
        sa: SpellAbility,
        bidlife: PlayerActionConfirmMode,
        string: String,
        bid: Int,
        winner: Player,
    ): Boolean = lifeBidding.confirm(sa, string, bid, holdsBid = winner == player)

    override fun confirmTrigger(wrapper: WrappedAbility): Boolean {
        if (wrapper.isMandatory) return true
        if (isParadigmDelayedTrigger(wrapper)) return true
        if (asksByItsOwnCost(wrapper.wrappedAbility)) return true
        if (asksByItsOwnManaPayment(wrapper)) return true
        val prompt = OptionalActionPrompts.forTrigger(wrapper.wrappedAbility, player)
        return optionalActionGate.await(
            hostCard = wrapper.hostCard,
            defaultOnTimeout = true,
            logContext = "confirmTrigger",
            prompt = prompt,
            question = { it.confirmTrigger(copyToWeigh(wrapper)) },
        )
    }

    /** A copy to weigh: Forge's AI chooses targets while it decides, and the trigger keeps the player's own. */
    private fun copyToWeigh(wrapper: WrappedAbility): WrappedAbility {
        val effect = wrapper.wrappedAbility
        return WrappedAbility(wrapper.trigger, effect.copy(effect.hostCard, effect.activatingPlayer, false, true), wrapper.decider)
    }

    /**
     * "Do you want to cast this spell that was given to you?" — fires from
     * Forge's PlayEffect for Madness, Discover, Cascade-into-cast, and similar
     * optional-cast paths. The default inherited behavior (PlayerControllerHuman)
     * routes through PlaySpellAbility which bypasses the client entirely;
     * we need to surface the choice through the client on the game thread. A cast
     * without paying its mana cost (cascade, discover and other play effects) is
     * offered as a cast and a pass only if no restriction forbids it. A cast that
     * costs mana, such as Madness, keeps the optional action UI.
     * On Accept, delegate to
     * `super.playSaFromPlayEffect(tgtSA)` which drives the real cast flow via
     * PlaySpellAbility (targeting, mana payment, stack placement — our alt-cost
     * rail emits CastingTimeOption + UAT alternativeGrpId along the way). On
     * Decline, return false so Forge's PlayEffect owns its fallback destination.
     *
     */
    override fun playSaFromPlayEffect(tgtSA: SpellAbility): Boolean {
        val picked = optionallyPickedToPlay
        optionallyPickedToPlay = null
        if (SpellAbilityShapes.isParadigmCopyCast(tgtSA)) {
            // protocol: Paradigm.copy-created
            tgtSA.hostCard?.let(interactionRuntime::publishCardCopyCreated)
            return playWithItsOwnChoices(tgtSA)
        }

        val hostCard = tgtSA.hostCard
        val castingPermission = castingPermission(tgtSA)
        // Check the prospective stack face and origin with Forge. Unlike a
        // priority cast, the spell's removed mana cost cannot supply a positive X.
        if (castingPermission != null && !ComputerUtilAbility.checkRestrictions(tgtSA, player)) return false
        castingPermission?.let(bridge.journal::record)
        val freeCast =
            castingPermission?.let {
                BlockingInteraction.FreeCast(
                    cardGrpId = hostCard?.let(bridge::resolveCardGrpId) ?: 0,
                    abilityGrpId = it.castAbilityGrpId,
                    sourceAbilityForgeId = it.sourceAbilityForgeId.takeUnless { game.stack.resolvingAbility?.isSpell == true },
                    alternativeSourceForgeCardId = it.sourceForgeCardId,
                )
            }
        log.info(
            "playSaFromPlayEffect: prompting for optional cast of {} (alt-cost={})",
            hostCard?.name,
            tgtSA.getAlternativeCost(),
        )
        // Decline on timeout — safer than surprise-casting. On accept, super drives
        // the real cast flow (targeting, mana payment, stack placement).
        val accepted =
            if (hostCard != null && picked === hostCard) {
                bridge.recordAutomaticAnswer(
                    AutomaticAnswerRule.OptionalPlayPicked,
                    "Cast ${hostCard.name}?",
                    listOf("Yes", "No"),
                    hostCard.id.takeIf { it > 0 },
                )
                true
            } else {
                optionalActionGate.await(
                    hostCard = hostCard,
                    forceSnapshotBeforePrompt = true,
                    defaultOnTimeout = false,
                    logContext = "playSaFromPlayEffect",
                    freeCast = freeCast,
                )
            }
        if (!accepted) {
            castingPermission?.let(bridge.journal::clearCastingPermission)
            return false
        }
        return try {
            playWithItsOwnChoices(tgtSA).also { played ->
                if (!played) castingPermission?.let(bridge.journal::clearCastingPermission)
            }
        } catch (error: Throwable) {
            castingPermission?.let(bridge.journal::clearCastingPermission)
            throw error
        }
    }

    private fun playWithItsOwnChoices(tgtSA: SpellAbility): Boolean =
        withModalCastCancellation(tgtSA) {
            bridge.journal.activeCast.during(CastChoices()) { super.playSaFromPlayEffect(tgtSA) }
        }

    private fun castingPermission(tgtSA: SpellAbility): PromptSideEffect.CastingPermission? {
        val card = tgtSA.hostCard
        // A spell cast earlier in the same resolution sits above the resolving
        // ability, so the stack top can be an unrelated spell.
        val stackAbility = game.stack.resolvingAbility ?: return null
        val rootAbility = (stackAbility as? WrappedAbility)?.wrappedAbility ?: stackAbility
        val discoverAbility = generateSequence(rootAbility) { it.subAbility }.firstOrNull { it.api == ApiType.Discover }
        val freeCastEffect = abilityTree(rootAbility).firstOrNull(SpellAbilityShapes::grantsFreeCast)
        val castAbilityGrpId =
            when {
                rootAbility.hostCard?.hasKeyword("Cascade") == true -> KeywordAbilityIds.CASCADE
                discoverAbility != null -> bridge.resolveAbilityIdentity(discoverAbility)?.abilityGrpId ?: 0
                // The resolving play effect grants the cast without paying its mana cost. Read the granting
                // effect, not the cast spell: Invoke Calamity's own spell carries WithoutManaCost too.
                // The granting ability is named when it has an identity; a resolving spell's may have none.
                // A copy made to be cast (Isochron Scepter) is not yet an object the player can be offered.
                // A spell with several rows names the row of its granting effect, not the one its root targets under.
                freeCastEffect != null && card?.copiedPermanent == null ->
                    bridge.resolveAbilityIdentity(if (rootAbility.isSpell) freeCastEffect else rootAbility)?.abilityGrpId ?: 0
                else -> return null
            }
        return card
            ?.let {
                PromptSideEffect.CastingPermission(
                    ForgeCardId(it.id),
                    castAbilityGrpId,
                    stackAbility.id,
                    ForgeCardId(stackAbility.hostCard.id),
                )
            }
    }

    /** The ability and every ability it can resolve: sub-abilities, choices and repeated abilities. */
    private fun abilityTree(root: SpellAbility): Sequence<SpellAbility> {
        val seen = mutableSetOf<SpellAbility>()

        fun walk(sa: SpellAbility): Sequence<SpellAbility> =
            sequence {
                if (!seen.add(sa)) return@sequence
                yield(sa)
                sa.subAbility?.let { yieldAll(walk(it)) }
                sa.additionalAbilities.values.forEach { yieldAll(walk(it)) }
                sa.additionalAbilityLists.values
                    .flatten()
                    .forEach { yieldAll(walk(it)) }
            }
        return walk(root)
    }

    private fun isParadigmDelayedTrigger(wrapper: WrappedAbility): Boolean =
        wrapper.trigger?.getParam("Execute") == "ParadigmCopy" &&
            wrapper.hostCard?.effectSource?.hasKeyword("Paradigm") == true

    /**
     * "You may pay X. If you do, Y": an optional trigger whose effect happens only if its decider pays
     * the effect's switched unless cost. Forge asks that payment at resolution, and declining it leaves
     * the effect undone, so the payment is the trigger's one question and the confirm is not asked.
     */
    private fun asksByItsOwnCost(sa: SpellAbility): Boolean {
        if (!sa.hasParam("UnlessCost") || !sa.hasParam("UnlessSwitched")) return false
        val payers = AbilityUtils.getDefinedPlayers(sa.hostCard, sa.getParamOrDefault("UnlessPayer", "TargetedController"), sa)
        return payers.singleOrNull() == player
    }

    /**
     * "You may pay {N}. If you do, Y" with the mana as the trigger's own cost: Forge pays it next, and
     * [applyManaToCost] asks for that payment, so it is the one question. A cost whose amount the player
     * announces ({X}, "up to three times") is agreed to first, as the amount is asked before the payment.
     * An {X} the card computes is asked by the payment, unless it leaves nothing to pay.
     */
    private fun asksByItsOwnManaPayment(wrapper: WrappedAbility): Boolean {
        val effect = wrapper.wrappedAbility
        return wrapper.decider == player &&
            effect.activatingPlayer == player &&
            !effect.hasParam("Announce") &&
            optionalManaCostTrigger(effect) != null &&
            (!effect.payCosts.hasXInAnyCostPart() || asksForComputedX(effect))
    }

    /** Whether [effect]'s {X} is computed by its card, as Forge decides when it pays, and leaves mana to pay. */
    private fun asksForComputedX(effect: SpellAbility): Boolean {
        val x = effect.getParamOrDefault("XAlternative", effect.getSVar("X"))
        if (x.isEmpty() || x == "Count\$xPaid") return false
        return !effect.payCosts.costMana.mana.isZero || AbilityUtils.calculateAmount(effect.hostCard, x, effect) > 0
    }

    /** The resolving trigger of [sa] when its own cost is mana alone and its player may decline it. */
    private fun optionalManaCostTrigger(sa: SpellAbility): WrappedAbility? {
        val cost = sa.payCosts?.takeUnless { it.isMandatory } ?: return null
        val mana = cost.costParts.singleOrNull() as? CostPartMana ?: return null
        // Forge calls {X} zero.
        val free = mana.mana.isZero && mana.amountOfX == 0
        if (!sa.isTrigger || free || !game.stack.isResolving) return null
        return (game.stack.firstOrNull()?.spellAbility as? WrappedAbility)?.takeIf { it.wrappedAbility === sa.rootAbility }
    }

    /**
     * Replaces PCHuman's desktop-only InputConfirm on the engine thread.
     * Costs of the cast or activation being paid are accepted under
     * [AutomaticAnswerRule.CommittedCastCost]. Every other payment asks through the
     * optional-action gate; decline or timeout leaves it unpaid.
     */
    override fun confirmPayment(
        costPart: CostPart?,
        question: String,
        sa: SpellAbility,
    ): Boolean {
        val activeCost =
            sa.hostCard
                ?.game
                ?.costPaymentStack
                ?.peek()
        if (
            costPart is CostSacrifice &&
            costPart.payCostFromSource() &&
            activeCost?.cost === costPart &&
            activeCost.payment.ability === sa
        ) {
            return acceptCommittedCost(question, sa)
        }

        if (costPart is CostPutCounter && costPart.payCostFromSource() && sa.hasParam("UnlessCost")) {
            return optionalActionGate.await(
                hostCard = sa.hostCard,
                forceSnapshotBeforePrompt = true,
                defaultOnTimeout = false,
                logContext = "confirmPayment:source-counter",
                sourceAbilityForgeId = currentStackAbilityId(sa),
            )
        }

        // A part of the cast or activation's own cost was committed with that action. The
        // part may be an adjusted copy, so the payment of the ability's own cost also counts.
        if (costPart != null && (AutomaticPayer.ownCostPayment(sa) != null || sa.payCosts?.costParts?.any { it === costPart } == true)) {
            return acceptCommittedCost(question, sa)
        }

        // Any other payment, such as a cost an effect offers, is the player's choice.
        val prompt = costPart?.let { OptionalActionPrompts.forCost(it, sa, player) }
        return optionalActionGate.await(
            hostCard = sa.hostCard,
            forceSnapshotBeforePrompt = true,
            defaultOnTimeout = false,
            logContext = "confirmPayment",
            prompt = prompt,
        )
    }

    private fun acceptCommittedCost(
        question: String,
        sa: SpellAbility,
    ): Boolean {
        bridge.recordAutomaticAnswer(
            AutomaticAnswerRule.CommittedCastCost,
            question,
            listOf("Yes", "No"),
            sa.hostCard?.id?.takeIf { it > 0 },
        )
        return true
    }

    override fun confirmReplacementEffect(
        replacementEffect: ReplacementEffect,
        sa: SpellAbility?,
        affected: GameEntity?,
        prompt: String?,
    ): Boolean {
        if (replacementEffect.hasParam("CommanderMoveReplacement")) {
            val hostCard = (affected as? Card) ?: replacementEffect.hostCard
            return awaitCommanderReturn(hostCard, sa, "confirmReplacementEffect:Commander")
        }

        optionalReplacements.confirm(replacementEffect)?.let { apply ->
            bridge.recordAutomaticAnswer(
                PromptRequest(
                    promptType = "confirm",
                    message = prompt ?: replacementEffect.toString(),
                    options = listOf("Yes", "No"),
                    route = PromptRouteResolver.resolve(PromptSemantic.Generic),
                    sourceEntityId = replacementEffect.hostCard?.id?.takeIf { it > 0 },
                ),
                AutomaticAnswerRule.OptionalReplacementChosen,
                listOf(if (apply) 0 else 1),
            )
            return apply
        }

        if (isOptionalEtbCopyReplacement(replacementEffect, sa)) {
            return optionalActionGate.await(
                hostCard = (affected as? Card) ?: replacementEffect.hostCard,
                forceSnapshotBeforePrompt = true,
                defaultOnTimeout = false,
                logContext = "confirmReplacementEffect:EtbCopy",
                question = { it.confirmReplacementEffect(replacementEffect, sa, affected, prompt) },
            )
        }

        return optionalActionGate.await(
            hostCard = checkNotNull(replacementEffect.hostCard),
            forceSnapshotBeforePrompt = true,
            defaultOnTimeout = false,
            logContext = "confirmReplacementEffect",
            prompt = OptionalActionPrompts.forReplacement(replacementEffect),
            question = { it.confirmReplacementEffect(replacementEffect, sa, affected, prompt) },
        )
    }

    override fun chooseSingleReplacementEffect(possibleReplacers: List<ReplacementEffect>): ReplacementEffect {
        val first = possibleReplacers.first()
        optionalReplacements.resume(possibleReplacers)?.let { return it }
        if (possibleReplacers.size == 1) return first
        val request =
            PromptRequest(
                promptType = "select_replacement",
                message = "Choose which replacement effect applies first",
                options = possibleReplacers.map(ReplacementEffect::toString),
                min = 1,
                max = 1,
                defaultIndex = 0,
                route = PromptRouteResolver.resolve(PromptSemantic.SelectReplacement),
            )
        if (possibleReplacers.all { it.isOwnEntryReplacementOf(first.hostCard) }) {
            bridge.recordAutomaticAnswer(request, AutomaticAnswerRule.OwnEntryReplacementOrder, listOf(0))
            return first
        }
        if (possibleReplacers.areInterchangeable()) {
            bridge.recordAutomaticAnswer(request, AutomaticAnswerRule.InterchangeableReplacementOrder, listOf(0))
            return first
        }
        return bridge.requestReplacement(request, possibleReplacers)?.handle
            ?: chooseOptionalReplacement(request, possibleReplacers)
            ?: chooseReplacementToApplyNext(request, possibleReplacers)
    }

    /**
     * Asks which effect applies next, and only that (CR 616.1): Forge asks again while more than
     * one still applies. The desktop fallback would instead ask to order every candidate and then
     * use only the first. Damage redirections that would do the same thing are offered once, named
     * by where the damage goes.
     */
    private fun chooseReplacementToApplyNext(
        request: PromptRequest,
        possibleReplacers: List<ReplacementEffect>,
    ): ReplacementEffect {
        val distinct = possibleReplacers.distinctBy { it.redirectionKey() ?: it.toString() }
        if (distinct.size == 1) {
            bridge.recordAutomaticAnswer(request, AutomaticAnswerRule.InterchangeableReplacementOrder, listOf(0))
            return distinct.first()
        }
        return getGui().one(request.message, distinct) { it.choiceLabel() }
    }

    /**
     * What a one-off damage redirection does: its script and the objects it refers to. Two effects
     * with equal keys leave the same game behind whichever applies. Null for any other effect.
     */
    private fun ReplacementEffect.redirectionKey(): List<Any?>? {
        val host = hostCard?.takeIf { it.isImmutable } ?: return null
        val apply = ensureAbility()?.takeIf { it.api == ApiType.ReplaceSplitDamage } ?: return null
        return listOf(
            host.name,
            host.controller,
            mapParams,
            apply.mapParams,
            host.sVars,
            host.effectSource.takeIf { readsEffectSource(apply) },
            host.remembered.toList(),
            host.imprintedCards.toList(),
            host.chosenCards.toList(),
        )
    }

    private fun ReplacementEffect.readsEffectSource(apply: SpellAbility): Boolean =
        (mapParams - "Description").values.plus(apply.mapParams.values).any { "EffectSource" in it }

    /**
     * Names where a redirection sends damage, and what it protects when that is the effect's own
     * source (Forge's description otherwise). Forge's text alone for any other effect.
     */
    private fun ReplacementEffect.choiceLabel(): String {
        val apply = ensureAbility()?.takeIf { it.api == ApiType.ReplaceSplitDamage } ?: return toString()
        val host = hostCard ?: return toString()
        val recipient =
            AbilityUtils.getDefinedObjects(host, apply.getParam("DamageTarget"), apply).firstOrNull()
                ?: return toString()
        val protected =
            host.effectSource?.takeIf { "EffectSource" in getParamOrDefault("ValidTarget", "") }
                ?: return "$this - damage goes to $recipient"
        return "${host.name}: damage to $protected goes to $recipient"
    }

    /**
     * Asks once which of several optional replacements, each from its own card, applies, with
     * declining them all as an answer. [optionalReplacements] handles the follow-up callbacks.
     * Null when the candidates do not fit this shape.
     */
    private fun chooseOptionalReplacement(
        request: PromptRequest,
        possibleReplacers: List<ReplacementEffect>,
    ): ReplacementEffect? {
        val hosts = possibleReplacers.map { it.hostCard ?: return null }
        val fits =
            possibleReplacers.all { it.hasParam("Optional") && !it.hasParam("OptionalDecider") } &&
                hosts.distinct().size == hosts.size
        if (!fits) return null
        val chosen =
            targetingCoordinator.chooseSingleEntity(
                FCollection(hosts),
                sa = null,
                title = request.message,
                isOptional = true,
                hasDelayedReveal = false,
            )
        val effect = chosen?.let { possibleReplacers[hosts.indexOf(it)] }
        return optionalReplacements.start(possibleReplacers, effect)
    }

    /**
     * Copies of one replacement effect: the same script on same-named sources in one zone under
     * one controller, none of which refers to its own source. Applying them in any order gives
     * the same result, so their order is not a choice.
     */
    private fun List<ReplacementEffect>.areInterchangeable(): Boolean {
        val first = first()
        val host = first.hostCard ?: return false
        return all { effect ->
            val other = effect.hostCard ?: return false
            other.name == host.name &&
                other.zone?.zoneType == host.zone?.zoneType &&
                other.controller == host.controller &&
                effect.mode == first.mode &&
                effect.layer == first.layer &&
                effect.mapParams == first.mapParams &&
                (other === host || (other.sVars == host.sVars && !effect.refersToOwnSource()))
        }
    }

    /**
     * True when the effect or its replacement ability reads its own source: names it ("Self",
     * "CARDNAME") or what it remembers, imprints or chose.
     */
    private fun ReplacementEffect.refersToOwnSource(): Boolean {
        val params = mapParams.filterKeys { it != "Description" }.values.toMutableList()
        var ability: SpellAbility? = ensureAbility()
        while (ability != null) {
            params += ability.mapParams.values
            ability = ability.subAbility
        }
        return params.any { param -> OWN_SOURCE_REFERENCES.any { it in param } }
    }

    /** A replacement of [host]'s own move to the battlefield, such as "enters tapped" or "enters with counters". */
    private fun ReplacementEffect.isOwnEntryReplacementOf(host: Card?): Boolean =
        host != null &&
            hostCard === host &&
            mode == ReplacementType.Moved &&
            getParam("ValidCard") == "Card.Self" &&
            getParam("Destination")?.split(',')?.contains("Battlefield") == true

    private fun awaitCommanderReturn(
        hostCard: Card?,
        sa: SpellAbility?,
        logContext: String,
    ): Boolean =
        optionalActionGate.await(
            hostCard = hostCard,
            forceSnapshotBeforePrompt = true,
            defaultOnTimeout = true,
            logContext = logContext,
            prompt = OptionalActionPrompt(PromptIds.COMMANDER_RETURN_TO_COMMAND),
            commanderReturn = hostCard?.let { commanderReturnContext(it, sa) },
        )

    private fun isOptionalEtbCopyReplacement(
        replacementEffect: ReplacementEffect,
        sa: SpellAbility?,
    ): Boolean =
        sa?.api == ApiType.Clone &&
            replacementEffect.getParam("Event") == "Moved" &&
            replacementEffect.getParam("Destination") == "Battlefield"

    @Suppress("UNCHECKED_CAST")
    private fun commanderReturnContext(
        card: Card,
        sa: SpellAbility?,
    ): CommanderReturnPromptContext? {
        val originalParams = sa?.getReplacingObject(AbilityKey.OriginalParams) as? Map<AbilityKey, Any?>
        val cardId = ForgeCardId(card.id)
        val oldInstanceId = bridge.forgeIidResolver?.invoke(cardId)?.value ?: return null
        val destination = originalParams?.get(AbilityKey.Destination) as? ZoneType ?: card.zone?.zoneType ?: ZoneType.Graveyard
        val origin =
            originalParams?.get(AbilityKey.Origin) as? ZoneType
                ?: bridge.trackedZoneResolver?.invoke(cardId)
                ?: destination
        val promptInstanceId = bridge.instanceIdReservoir?.invoke()?.value ?: return null
        return CommanderReturnPromptContext(
            oldInstanceId = oldInstanceId,
            promptInstanceId = promptInstanceId,
            originZone = origin.commanderZone(),
            destinationZone = destination.commanderZone(),
            ownerSeatId = seating.seatOf(card.owner).value,
            transferCategory = commanderTransferCategory(origin, destination),
        )
    }

    @Suppress("ElseCaseInsteadOfExhaustiveWhen")
    private fun ZoneType.commanderZone(): CommanderZone =
        when (this) {
            ZoneType.Battlefield -> CommanderZone.Battlefield
            ZoneType.Graveyard -> CommanderZone.Graveyard
            ZoneType.Exile -> CommanderZone.Exile
            ZoneType.Hand -> CommanderZone.Hand
            ZoneType.Library -> CommanderZone.Library
            ZoneType.Command -> CommanderZone.Command
            else -> CommanderZone.Limbo
        }

    @Suppress("ElseCaseInsteadOfExhaustiveWhen")
    private fun commanderTransferCategory(
        origin: ZoneType,
        destination: ZoneType,
    ): String =
        when (destination) {
            ZoneType.Graveyard -> if (origin == ZoneType.Battlefield) "Destroy" else "Put"
            ZoneType.Exile -> "Exile"
            ZoneType.Hand -> "Bounce"
            ZoneType.Library -> "Put"
            else -> "ZoneTransfer"
        }

    override fun chooseBinary(
        sa: SpellAbility?,
        question: String?,
        kindOfChoice: BinaryChoiceType?,
        defaultVal: Boolean?,
    ): Boolean {
        if (kindOfChoice == BinaryChoiceType.UntapOrLeaveTapped) {
            return optionalActionGate.await(
                checkNotNull(sa?.hostCard) { "The untap choice requires a permanent" },
                forceSnapshotBeforePrompt = true,
                defaultOnTimeout = defaultVal != false,
                logContext = "untapForTurn",
                prompt = OptionalPromptCatalog.untapForTurn(),
                question = { it.chooseBinary(sa, question, kindOfChoice, defaultVal) },
            )
        }
        return staticChoiceCoordinator.chooseBinary(sa, question, kindOfChoice, defaultVal)
    }

    override fun chooseColor(
        message: String,
        sa: SpellAbility?,
        colors: ColorSet,
    ): Byte {
        val cntColors = colors.countColors()
        if (cntColors == 0) return 0
        if (cntColors == 1) return colors.color
        // No prompt can reach the client before the opening hand. Forge asks here for a
        // commander's wild-card color, so take the deck's most prominent offered color.
        if (game.age == GameStage.BeforeMulligan) return pregameColor(colors)
        manaActivation?.let { activation ->
            if (sa?.rootAbility !== activation.ability) {
                return staticChoiceCoordinator.chooseColor(message, sa, colors, askForManaAbility = true)
            }
            activation.takeColor(colors.orderedColors.map { it.colorMask })?.let { return it }
        }
        return staticChoiceCoordinator.chooseColor(message, sa, colors)
    }

    /** The published color, on the first color choice only, and only when [offered] holds it. */
    private fun ManaActivation.takeColor(offered: List<Byte>): Byte? {
        val color = selectedColor
        selectedColor = null
        return color?.takeIf { it in offered }
    }

    private fun pregameColor(colors: ColorSet): Byte {
        val prominent = CardFactoryUtil.getMostProminentColors(player.getCardsIn(ZoneType.Library)).toInt()
        val offered = colors.orderedColors.map { it.colorMask }
        return offered.firstOrNull { it.toInt() and prominent != 0 } ?: offered.first()
    }

    /**
     * PCHuman routes this callback through desktop input. A published mana activation answers
     * for its own source; otherwise the engine thread blocks on the match static-choice runtime
     * and receives the selected Forge mana mask.
     */
    override fun chooseColorAllowColorless(
        message: String,
        card: Card,
        colors: ColorSet,
    ): Byte {
        // Forge takes this path when the source can also make colorless, as reflected mana can.
        // Asking while a payment activates the source would never reach the client.
        manaActivation
            ?.takeIf { it.ability.hostCard == card }
            ?.takeColor(colors.orderedColors.map { it.colorMask } + MagicColor.COLORLESS)
            ?.let { return it }
        return staticChoiceCoordinator.chooseColorAllowColorless(message, card, colors)
    }

    /**
     * Inherited protection choices silently default through GUI input. The engine thread
     * awaits the complete offered domain, using named choices for mixed qualities.
     */
    override fun chooseProtectionType(
        sa: SpellAbility,
        choices: List<String>,
    ): String? = staticChoiceCoordinator.chooseProtectionType(sa, choices) ?: super.chooseProtectionType(sa, choices)

    override fun chooseColors(
        message: String,
        sa: SpellAbility?,
        min: Int,
        max: Int,
        options: ColorSet,
    ): ColorSet = staticChoiceCoordinator.chooseColors(message, sa, min, max, options)

    /**
     * Inherited combo allocation uses GUI amount assignment, which defaults without input.
     * The engine thread awaits one existing static-color window per mana unit instead.
     * A single-unit callback retains the color already selected in the published action.
     */
    override fun specifyManaCombo(
        sa: SpellAbility,
        colorSet: ColorSet,
        manaAmount: Int,
        different: Boolean,
    ): Map<Byte, Int> =
        if (manaAmount == 1) {
            mapOf(chooseColor("Choose mana", sa, colorSet) to 1)
        } else {
            staticChoiceCoordinator.specifyManaCombo(sa, colorSet, manaAmount, different)
        }

    override fun chooseCardsPile(
        sa: SpellAbility,
        pile1: CardCollectionView,
        pile2: CardCollectionView,
        faceUp: String,
    ): Boolean =
        staticChoiceCoordinator.chooseCardsPile(sa, pile1, pile2, faceUp).also {
            bridge.recordChosenPile(sa, pile1, pile2, it, playerSeat())
        }

    override fun notifyOfValue(
        saSource: SpellAbility?,
        realtedTarget: GameObject?,
        value: String?,
    ) {
        super.notifyOfValue(saSource, realtedTarget, value)
        bridge.recordAnnouncedChoice(player, saSource, realtedTarget, value, seating)
    }

    override fun chooseSomeType(
        kindOfType: String,
        sa: SpellAbility?,
        validTypes: Collection<String>,
        isOptional: Boolean,
    ): String? = staticChoiceCoordinator.chooseSomeType(kindOfType, sa, validTypes, isOptional)

    override fun willPutCardOnTop(c: Card): Boolean {
        // PCHuman uses InputConfirm
        val request =
            PromptRequest(
                promptType = "confirm",
                message = "Put ${c.name} on top or bottom of library?",
                options = listOf("Top", "Bottom"),
                min = 1,
                max = 1,
                defaultIndex = 0,
            )
        val result = bridge.requestChoice(request)
        return result.firstOrNull() == 0
    }

    // -- Zone ordering ----------------------------------------------------
    // PCHuman uses FModel.getPreferences + ForgeConstants

    override fun orderMoveToZoneList(
        cards: CardCollectionView,
        zone: ZoneType,
        sa: SpellAbility?,
    ): CardCollectionView = targetingCoordinator.orderMoveToZoneList(cards, zone, sa)

    // -- Mana payment ------------------------------------------------------
    // Upstream now routes cost payment through PlayerController.payManaCost /
    // applyManaToCost. We override those newer entry points below and keep one
    // auto-pay path instead of carrying older HumanPlay-era seams.

    // -- Convoke / Improvise -----------------------------------------------
    // PCHuman uses InputSelectCardsForConvokeOrImprovise (desktop-only, hangs).
    // Delegate to AI tap-selection for now.  Refs meeting 2026-02-08 Tier 1.

    override fun chooseCardsForConvokeOrImprovise(
        sa: SpellAbility,
        manaCost: ManaCost,
        untappedCards: CardCollectionView,
        artifacts: Boolean,
        creatures: Boolean,
        maxReduction: Int?,
    ): Map<Card, ManaCostShard> {
        NonInteractiveScope.active?.let { policy ->
            return NonInteractiveAnswers.cardsForConvokeOrImprovise(policy, sa, player, manaCost, untappedCards, artifacts, maxReduction)
        }
        return costPaymentCoordinator.chooseCardsForConvokeOrImprovise(sa, manaCost, untappedCards, artifacts, creatures, maxReduction)
    }

    override fun chooseCardsToDelve(
        genericAmount: Int,
        grave: CardCollection,
    ): CardCollectionView {
        NonInteractiveScope.active?.let { policy ->
            return NonInteractiveAnswers.cardsToDelve(policy, genericAmount, grave)
        }
        val sa =
            checkNotNull(
                game.costPaymentStack
                    .peek()
                    ?.payment
                    ?.ability,
            ) { "Delve requires an active mana payment" }
        return costPaymentCoordinator.chooseCardsToDelve(sa, genericAmount, grave)
    }

    override fun chooseNumberForCostReduction(
        sa: SpellAbility,
        min: Int,
        max: Int,
    ): Int {
        NonInteractiveScope.active?.let { policy ->
            return NonInteractiveAnswers.numberForCostReduction(policy, min, max)
        }
        return super.chooseNumberForCostReduction(sa, min, max)
    }

    override fun chooseSingleStaticAbility(possibleStatics: List<StaticAbility>): StaticAbility {
        // Reduce/set statics all apply; only the application order is chosen.
        // Non-interactive contexts take them in list order.
        if (NonInteractiveScope.active != null) return possibleStatics.first()
        return super.chooseSingleStaticAbility(possibleStatics)
    }

    override fun choosePlayerToAssistPayment(
        optionList: FCollectionView<Player>,
        sa: SpellAbility,
        title: String?,
        max: Int,
    ): Player? {
        // Assist commits another player's mana; no non-interactive context may
        // assume it.
        if (NonInteractiveScope.active != null) return null
        return super.choosePlayerToAssistPayment(optionList, sa, title, max)
    }

    /**
     * Asks how much of the generic cost to pay, up to what this player can pay now, and pays it at once.
     * PCHuman takes the payment itself through a desktop input. Helping with nothing keeps the spell going.
     */
    override fun helpPayForAssistSpell(
        cost: ManaCostBeingPaid,
        sa: SpellAbility,
        max: Int,
        requested: Int,
    ): Boolean {
        if (NonInteractiveScope.active != null) return false
        val payable = costPaymentCoordinator.payableGenericMana(sa, max)
        if (payable == 0) return true
        val amount =
            numericInputGate.await(
                sourceCard = sa.hostCard,
                min = 0,
                max = payable,
                defaultOnTimeout = 0,
                logContext = "helpPayForAssistSpell",
                instruction = "Assist: choose how much mana to pay for ${sa.hostCard?.name}",
                sourceAbilityIds = numericSourceAbilityIds(sa),
            )
        if (amount > 0 && costPaymentCoordinator.payGenericMana(sa, amount)) cost.decreaseGenericMana(amount)
        return true
    }

    // -- Pay cost to prevent effect ----------------------------------------

    /**
     * Inherited single-mana payment auto-pays without consent. The engine thread
     * awaits the optional decision before Forge calculates and pays ordinary costs.
     */
    override fun payCostToPreventEffect(
        cost: Cost,
        sa: SpellAbility,
        alreadyPaid: Boolean,
        allPayers: FCollectionView<Player>,
    ): Boolean {
        val willPay: ForgeQuestion = { aiPaysUnlessCost(player, sa, cost, alreadyPaid, allPayers) }
        // Specialized costs retain their payment routes; ordinary mana costs
        // retain Forge calculation and payment after consent.
        cost.costParts.singleOrNull().let { single ->
            if (single is CostPayLife) {
                val isEtbLandReplacement =
                    sa.api == ApiType.Tap &&
                        sa.hasParam("ETB") &&
                        sa.getParam("Defined") == "Self" &&
                        sa.hostCard?.isLand == true
                return costPaymentCoordinator.payOptionalLife(single, sa, isEtbLandReplacement)
            }
            if (single is CostPartMana && sa.isKeyword(Keyword.WARD)) {
                return optionalActionGate.asking(willPay) { costPaymentCoordinator.payOptionalManaCost(cost, sa, "ward") }
            }
            if (single is CostPartMana && sa.isKeyword(Keyword.CUMULATIVE_UPKEEP)) {
                return optionalActionGate.asking(willPay) { costPaymentCoordinator.payOptionalManaCost(cost, sa, "cumulative-upkeep") }
            }
            if (single is CostPartMana && !single.mana.isZero) {
                val accepted = optionalActionGate.asking(willPay) { costPaymentCoordinator.requestOptionalManaPayment(single, sa) }
                if (!accepted) return false
            }
        }
        return super.payCostToPreventEffect(cost, sa, alreadyPaid, allPayers)
    }

    // -- Discard unless type -----------------------------------------------
    // PCHuman uses InputSelectEntitiesFromList (desktop-only, hangs).
    // Bridge as a card selection prompt.  Refs meeting 2026-02-08 Tier 1.

    override fun chooseCardsToDiscardUnlessType(
        min: Int,
        hand: CardCollectionView,
        param: Array<String>,
        sa: SpellAbility,
    ): CardCollectionView = targetingCoordinator.chooseCardsToDiscardUnlessType(min, hand, param, sa)

    // -- Simultaneous triggered abilities ----------------------------------

    override fun playTrigger(
        host: Card,
        wrapperAbility: WrappedAbility,
        isMandatory: Boolean,
    ): Boolean {
        if (!wrapperAbility.usesTargeting()) return super.playTrigger(host, wrapperAbility, isMandatory)
        wrapperAbility.activatingPlayer = player
        if (!wrapperAbility.setupTargets()) return false
        return PlaySpellAbility.playSpellAbilityNoStack(this, player, wrapperAbility, true)
    }

    // ═══════════════════════════════════════════════════════════════════
    // Active controller overrides on the current upstream surface.
    // ═══════════════════════════════════════════════════════════════════

    // -- Cost Decision -----------------------------------------------------
    // CostDecision routes interactive cost choices through the bridge.
    override fun getCostDecisionMaker(
        player: Player,
        ability: SpellAbility,
        effect: Boolean,
        orString: String?,
    ): CostDecisionMakerBase =
        CostDecision(
            this,
            player,
            ability,
            effect,
            bridge,
            orString,
            currentStackAbilityId(ability) ?: ability.id,
        )

    // -- Target Selection --------------------------------------------------
    // Bridge-based interactive target selection.
    // TargetSelection validates candidates and zones; this method handles
    // the user interaction portion.

    /** Forge can nest a targeting pass inside a retarget. Only the latter replaces the carried division. */
    private class TargetingPass(
        val ability: SpellAbility,
        val previousTargets: TargetChoices?,
    ) {
        val stackAbility = ability.takeIf { it.getTargetRestrictions()?.getZone()?.contains(ZoneType.Stack) == true }
        val changesTargets = previousTargets != null
    }

    private fun <T> withTargeting(
        ability: SpellAbility,
        previousTargets: TargetChoices? = targeting?.previousTargets,
        choose: () -> T,
    ): T {
        val outer = targeting
        targeting = TargetingPass(ability, previousTargets)
        return try {
            choose()
        } finally {
            targeting = outer
        }
    }

    private fun finishTargeting(
        ability: SpellAbility,
        chosen: Boolean,
    ) {
        if (chosen) {
            targetingCoordinator.recordCompletedTargetSpec(ability)
        } else {
            targetingCoordinator.discardCompletedTargetSpec(ability)
        }
    }

    override fun chooseTargetsFor(currentAbility: SpellAbility): Boolean {
        val chosen =
            withTargeting(currentAbility) {
                // Forge can auto-pick a lone player. Publish that choice only when it is
                // the sole legal target overall; Forge's count includes stack entries.
                val restrictions = currentAbility.targetRestrictions
                val solePlayerTarget =
                    currentAbility.targets.isEmpty() &&
                        restrictions?.getAllCandidates(currentAbility, true)?.singleOrNull() is Player &&
                        currentAbility.minTargets == 1 &&
                        currentAbility.maxTargets == 1 &&
                        restrictions.getNumCandidates(currentAbility) == 1
                if (solePlayerTarget && !targetingCoordinator.selectTargets(emptyList(), currentAbility, true, null).isChosen) {
                    false
                } else {
                    super.chooseTargetsFor(currentAbility) && (gui as? ClientGuiGame)?.askDeterminedDivision(currentAbility) != false
                }
            }
        finishTargeting(currentAbility, chosen)
        return chosen
    }

    /** Forge list targeting mixes card views from several zones with stack entries. */
    internal fun listTargetCandidate(
        optionIndex: Int,
        option: Any?,
    ): TargetingCandidateValue? {
        if (option !is CardView || option.zone == ZoneType.Stack) return stackTargetCandidate(optionIndex, option)
        val card = getCard(option) ?: return null
        return targetingCoordinator.cardTargetCandidate(optionIndex, card)
    }

    internal fun stackTargetCandidate(
        optionIndex: Int,
        option: Any?,
    ): TargetingCandidateValue.StackObject? {
        val stackEntry =
            when (option) {
                is StackItemView -> game.stack.firstOrNull { it.id == option.id }
                is CardView -> {
                    val matches = game.stack.filter { it.sourceCard.id == option.id && it.isSpell }
                    require(matches.size <= 1) {
                        "Ambiguous stack spell for card option ${option.id}: ${matches.map { it.id }}"
                    }
                    matches.singleOrNull()
                }
                is SpellAbilityView -> {
                    val matches = game.stack.filter { it.spellAbility.id == option.id }
                    require(matches.size <= 1) {
                        "Ambiguous stack ability for option ${option.id}: ${matches.map { it.id }}"
                    }
                    matches.singleOrNull()
                }
                else -> null
            } ?: return null
        val ability = stackEntry.spellAbility
        return TargetingCandidateValue.StackObject(
            optionIndex = optionIndex,
            stackInstanceId = stackEntry.id,
            sourceForgeCardId = ForgeCardId(stackEntry.sourceCard.id),
            forgeAbilityId = ability.id,
            isSpell = stackEntry.isSpell,
            isAbility = stackEntry.isAbility,
            isTrigger = stackEntry.isTrigger,
            abilityIdentity = bridge.resolveAbilityIdentity(ability),
        )
    }

    override fun chooseNewTargetsFor(
        ability: SpellAbility,
        filter: Predicate<GameObject>?,
        optional: Boolean,
    ): TargetChoices? {
        val targetAbility = if (ability is WrappedAbility) ability.wrappedAbility else ability
        val selected =
            withTargeting(ability, targetAbility.targets) {
                super.chooseNewTargetsFor(ability, filter, optional)
            }
        finishTargeting(targetAbility, selected != null)
        return selected
    }

    override fun selectTargetsInteractively(
        validTargets: List<Card>,
        sa: SpellAbility,
        mandatory: Boolean,
        numTargets: Int?,
        divisionValues: Collection<Int>?,
        filter: Predicate<GameObject>?,
        mustTargetFiltered: Boolean,
    ): TargetSelectionResult {
        val result = targetingCoordinator.selectTargets(validTargets, sa, mandatory, numTargets, filter, targeting?.changesTargets == true)
        if (divisionValues != null) allocateCarriedDivision(sa, divisionValues)
        return result
    }

    /**
     * Applies the division carried by an ability whose targets are being
     * changed, such as a copy whose controller chooses new targets. The
     * division cannot change (CR 115.7f): a kept target keeps its own amount,
     * and the player chooses which remaining amount each new target takes, as
     * Forge's desktop picker asks. The last new target, or new targets left with
     * equal amounts, take what remains in selection order. Forge passes
     * the carried amounts as a mutable list shared across its targeting passes,
     * so allocated amounts are removed from it.
     */
    private fun allocateCarriedDivision(
        sa: SpellAbility,
        divisionValues: Collection<Int>,
    ) {
        val remaining = divisionValues as MutableCollection<Int>
        val previousTargetChoices = targeting?.previousTargets
        val (kept, moved) =
            sa.targets.targetEntities
                .filter { sa.getDividedValue(it) == null }
                .partition { previousTargetChoices?.getDividedValue(it) != null }
        kept.forEach { target ->
            val amount = checkNotNull(previousTargetChoices?.getDividedValue(target))
            sa.addDividedAllocation(target, amount)
            remaining.remove(amount)
        }
        moved.forEachIndexed { index, target ->
            val offered = remaining.distinct()
            val amount =
                when {
                    offered.isEmpty() -> return
                    // Offered in carried order, so an automated answer keeps the selection-order outcome.
                    index < moved.lastIndex && offered.size > 1 ->
                        staticChoiceCoordinator.chooseNumber(sa, "Choose the amount ${target.name} takes", offered)
                    else -> offered.first()
                }
            sa.addDividedAllocation(target, amount)
            remaining.remove(amount)
        }
    }

    /**
     * Forge's inherited combat payment can attempt autopayment and activate a mana source before
     * discovering that the cost cannot be paid. On the engine thread, keep the inherited payment
     * flow and let [CostPaymentCoordinator] check the adjusted mana cost before that attempt.
     */
    override fun payCombatCost(
        c: Card,
        cost: Cost,
        sa: SpellAbility,
        prompt: String,
    ): Boolean {
        // Specialized mana parts can act before applyManaToCost (for example, Waterbend taps permanents).
        if (cost.costParts.singleOrNull()?.javaClass != CostPartMana::class.java) {
            return super.payCombatCost(c, cost, sa, prompt)
        }
        return costPaymentCoordinator.withCombatManaPayment(sa) {
            super.payCombatCost(c, cost, sa, prompt)
        }
    }

    /** Route a plain mana declaration through Forge's normal, refundable mana payment. */
    override fun payAttackCosts(
        attacker: Player,
        costs: Map<Card, Cost>,
    ): AttackCostResult {
        val loop = priorityLoopCoordinator ?: return AttackCostResult.NOT_HANDLED
        if (attacker != player || game.phaseHandler.activePlayers.size != 1 || !bridge.publishesPrompts()) {
            return AttackCostResult.NOT_HANDLED
        }
        val total = AttackManaTax.total(costs.values) ?: return AttackCostResult.NOT_HANDLED
        val combat = game.phaseHandler.combat
        val declaration = combat.attackers.associateWith { combat.getDefenderByAttacker(it) }
        val source = AttackManaTax.quote(attacker, declaration, emptyList()).keys.singleOrNull()
        val card = costs.keys.first()
        val ability =
            SpellAbility.EmptySa(card, attacker).apply {
                setCardState(card.currentState)
                payCosts = total
                setSVar("X", "0")
            }
        if (costPaymentCoordinator.withAttackManaPayment(ability, source) {
                payCombatCost(card, total, ability, "Pay attack cost")
            }
        ) {
            return AttackCostResult.PAID
        }
        loop.retryAttackDeclaration()
        return AttackCostResult.DECLINED
    }

    // -- Mana Payment ------------------------------------------------------
    override fun orderCosts(costs: List<CostPart>): List<CostPart> = costPaymentCoordinator.orderCosts(costs)

    override fun payManaCost(
        toPay: ManaCost,
        costPartMana: CostPartMana,
        sa: SpellAbility,
        prompt: String?,
        matrix: ManaConversionMatrix?,
        effect: Boolean,
    ): Boolean {
        fun pay(mana: ManaCost): Boolean = PlaySpellAbility.payManaCost(this, mana, costPartMana, sa, player, prompt, matrix, effect)
        if (costPaymentCoordinator.isAttackManaPayment(sa)) return pay(toPay)
        return costPaymentCoordinator.withManaPayment(toPay, costPartMana, sa, ::pay)
    }

    override fun applyManaToCost(
        toPay: ManaCostBeingPaid,
        ability: SpellAbility,
        prompt: String?,
        matrix: ManaConversionMatrix?,
        effect: Boolean,
    ): Boolean {
        val trigger = AutomaticPayer.ownCostPayment(ability)?.let { optionalManaCostTrigger(ability) }
        if (trigger != null) {
            val pays =
                optionalActionGate.asking({ it.confirmTrigger(copyToWeigh(trigger)) }) {
                    costPaymentCoordinator.requestOwnManaCost(toPay, ability, trigger.id)
                }
            if (!pays) return false
        }
        return costPaymentCoordinator.applyManaToCost(toPay, ability, matrix, effect)
    }

    override fun chooseCardsForCost(
        optionList: CardCollectionView,
        sa: SpellAbility,
        cpl: CostPart,
        amount: Int,
        isOptional: Boolean,
        prompt: String,
    ): CardCollectionView? {
        val tapPayment = TapPaymentPolicy.exact(cpl, amount, sa, bridge::resolveAbilityIdentity, currentStackAbilityId(sa) ?: sa.id)
        val semantic =
            when (cpl) {
                is CostDiscard -> PromptSemantic.SelectNDiscard
                is CostReturn -> cpl.returnSemantic()
                is CostSacrifice -> PromptSemantic.SelectNCostSacrifice
                is CostEnlist -> PromptSemantic.EnlistCost
                // Fixed-count Station taps (tapXType<1/...>) pay through the
                // exact-count seam, not chooseCardsForTapCost.
                is CostTapType ->
                    when {
                        sa.isKeyword(Keyword.STATION) -> PromptSemantic.StationTapCost
                        tapPayment != null -> PromptSemantic.TapPaymentCost
                        else -> PromptSemantic.Generic
                    }
                is CostUntapType -> if (tapPayment != null) PromptSemantic.TapPaymentCost else PromptSemantic.Generic
                is CostForage ->
                    if (optionList.all { it.isInPlay }) {
                        PromptSemantic.SelectNCostSacrifice
                    } else {
                        PromptSemantic.Generic
                    }
                else -> PromptSemantic.Generic
            }
        val selected =
            targetingCoordinator.chooseCardsViaBridge(
                cards = optionList,
                min = if (isOptional && cpl is CostDiscard) 0 else amount,
                max = amount,
                message = prompt,
                sa = sa,
                semantic = semantic,
                isCostSelection = true,
                candidateRefs = optionList.toCandidateRefs(),
                sourceEntityId = sa.hostCard.id.takeIf { it > 0 },
                tapPayment = tapPayment?.descriptor,
                payCostsPromptSource = tapPayment?.promptSource,
                // Grounded tap rows and the beam me up return retain their PayCosts
                // envelope even when Forge offers exactly one eligible permanent: the
                // player may still decline the cost and cancel the cast.
                forcePrompt =
                    isOptional ||
                        tapPayment != null ||
                        cpl is CostBlight ||
                        semantic == PromptSemantic.ReturnCreatureCost,
            )
        if (cpl is CostEnlist && selected.isNotEmpty()) {
            bridge.journal.record(
                PromptSideEffect.EnlistTapAffector(
                    tappedForgeCardId = ForgeCardId(selected.first().id),
                    attackerForgeCardId = ForgeCardId(sa.hostCard.id),
                ),
            )
        }
        // Forge reads null as a declined cost and any other answer as the cards that pay it.
        return selected.takeIf { it.size >= amount }
    }

    @Suppress("LongParameterList") // mirrors the Forge hook's flat contract
    override fun chooseCardsForZoneChange(
        destination: ZoneType,
        origin: List<ZoneType>,
        sa: SpellAbility,
        fetchList: CardCollection,
        min: Int,
        max: Int,
        delayedReveal: DelayedReveal?,
        selectPrompt: String?,
        decider: Player?,
    ): List<Card> {
        val active =
            sa.hostCard.game.costPaymentStack
                .peek()
        val cost = active?.cost as? CostExile
        if (destination == ZoneType.Exile && origin.singleOrNull() == ZoneType.Graveyard && cost != null && active.payment.ability === sa) {
            return chooseExactGraveyardExileCost(fetchList, sa, max, selectPrompt.orEmpty(), cost)
        }
        return super.chooseCardsForZoneChange(destination, origin, sa, fetchList, min, max, delayedReveal, selectPrompt, decider)
    }

    private fun chooseExactGraveyardExileCost(
        optionList: CardCollectionView,
        sa: SpellAbility,
        amount: Int,
        prompt: String,
        cost: CostExile,
    ): List<Card> =
        targetingCoordinator
            .chooseCardsViaBridge(
                cards = optionList,
                min = amount,
                max = amount,
                message = prompt,
                sa = sa,
                semantic = PromptSemantic.SelectNCostExileFromGrave,
                graveyardExileFilter = cost.graveyardExileFilter(),
                isCostSelection = true,
                candidateRefs = optionList.toCandidateRefs(),
                sourceEntityId = sa.hostCard.id.takeIf { it > 0 },
                forcePrompt = true,
            ).toList()

    override fun chooseCardsForCollectEvidence(
        optionList: CardCollectionView,
        sa: SpellAbility,
        total: Int,
        prompt: String,
    ): CardCollectionView {
        val request =
            PromptRequest(
                promptType = "choose_cards",
                message = prompt,
                options = optionList.map { it.name },
                min = 0,
                max = optionList.size,
                defaultIndex = 0,
                candidateRefs = optionList.toCandidateRefs(),
                route = PromptRouteResolver.resolve(PromptSemantic.SelectNCostCollectEvidence),
                costSelectionWeights = optionList.map { it.getCMC().coerceAtLeast(0) },
                minSelectionWeight = total,
                sourceEntityId = sa.hostCard.id.takeIf { it > 0 },
            )
        val selected = CardCollection(bridge.requestOneShotPayCosts(request, optionList.toList()).handles)
        if (CardLists.getTotalCMC(selected) < total) {
            bridge.journal.clearCollectEvidenceCost()
        }
        return selected
    }

    override fun chooseCardsForRevealCost(
        optionList: CardCollectionView,
        sa: SpellAbility,
        cost: CostPartWithList,
        amount: Int,
        optional: Boolean,
        sameColor: Boolean,
        prompt: String,
    ): CardCollectionView? = chooseCardsForCost(optionList, sa, cost, amount, optional, prompt)

    override fun chooseCardsForTapCost(
        optionList: CardCollectionView,
        sa: SpellAbility,
        cost: CostTapType,
        min: Int,
        max: Int,
        totalPowerNeeded: Int?,
        prompt: String,
    ): CardCollectionView {
        val tapPayment =
            totalPowerNeeded?.let {
                TapPaymentPolicy.totalPower(
                    it,
                    sa,
                    bridge::resolveAbilityIdentity,
                    currentStackAbilityId(sa) ?: sa.id,
                )
            }
        val semantic =
            when {
                sa.isKeyword(Keyword.STATION) -> PromptSemantic.StationTapCost
                tapPayment != null -> PromptSemantic.TapPaymentCost
                else -> PromptSemantic.Generic
            }
        return targetingCoordinator.chooseCardsViaBridge(
            cards = optionList,
            min = maxOf(min, 1),
            max = max,
            message = prompt,
            sa = sa,
            semantic = semantic,
            isCostSelection = true,
            candidateRefs = optionList.toCandidateRefs(),
            sourceEntityId = sa.hostCard.id.takeIf { it > 0 },
            tapPayment = tapPayment?.descriptor,
            payCostsPromptSource = tapPayment?.promptSource,
            // Grounded total-power rows keep the one-shot PayCosts envelope,
            // while unsupported rows retain Forge's forced-list shortcut.
            forcePrompt = tapPayment != null,
            costSelectionWeights =
                if (tapPayment != null) TapPaymentPolicy.totalPowerWeights(optionList, sa) else emptyList(),
            minSelectionWeight = tapPayment?.descriptor?.required,
        )
    }

    // Aggregate exile prompts project plain min/max Generic selections;
    // no weight/threshold envelope is defined for these costs yet.
    @Suppress("LongParameterList") // mirrors the Forge hook's flat contract
    override fun chooseCardsForExileCost(
        optionList: CardCollectionView,
        sa: SpellAbility,
        cost: CostExile,
        min: Int,
        max: Int,
        aggregateHint: String?,
        aggregateGoal: Int?,
        sharedCardType: Boolean,
        cancelAllowed: Boolean,
        prompt: String,
    ): CardCollectionView =
        targetingCoordinator.chooseCardsViaBridge(
            cards = optionList,
            min = min,
            max = max,
            message = prompt,
            sa = sa,
            semantic = PromptSemantic.Generic,
            isCostSelection = cancelAllowed,
            candidateRefs = optionList.toCandidateRefs(),
            sourceEntityId = sa.hostCard.id.takeIf { it > 0 },
            forcePrompt = cancelAllowed,
        )

    // -- Seam 5: chooseNumberForKeywordCost ----------------------------------
    // Binary costs retain deferred casting choices. Repeatable costs use the
    // numeric gate and Forge's affordability checks for the complete cast cost.

    override fun chooseNumberForKeywordCost(
        sa: SpellAbility,
        cost: Cost,
        keyword: KeywordInterface,
        prompt: String,
        max: Int,
    ): Int =
        when {
            max <= 0 -> 0
            max == 1 -> costPaymentCoordinator.chooseKeywordCostBinary(prompt, keyword.keyword?.toString())
            sa.hasOptionalKeywordAmount(keyword) -> sa.getOptionalKeywordAmount(keyword).coerceIn(0, max)
            else -> {
                val payableMax = costPaymentCoordinator.repeatableKeywordMaximum(sa, cost, max)
                if (payableMax == 0) {
                    0
                } else {
                    numericInputGate.await(
                        sourceCard = sa.hostCard,
                        min = 0,
                        max = payableMax,
                        defaultOnTimeout = 0,
                        logContext = "chooseNumberForKeywordCost",
                        instruction = prompt,
                        sourceAbilityIds = numericSourceAbilityIds(sa),
                    )
                }
            }
        }

    override fun chooseOptionalCosts(
        chosenSa: SpellAbility,
        optionalCosts: MutableList<OptionalCostValue>,
    ): MutableList<OptionalCostValue> = costPaymentCoordinator.chooseOptionalCosts(chosenSa, optionalCosts)

    // -- Seam 6: chooseNumber (NumericInputReq) ------------------------------
    // PCHuman routes all three overloads through Swing-backed `getGui()` calls
    // (`ClientGuiGame.getInteger` / `.one`), which silently auto-respond in
    // headless mode and don't emit a wire prompt. Ranges use the numeric-input
    // gate; finite lists retain their exact domain through named choices.

    override fun chooseNumber(
        sa: SpellAbility,
        title: String,
        min: Int,
        max: Int,
    ): Int = chooseNumericInput(sa, min, max, numberInstruction(sa, title)) { it.chooseNumber(sa, title, min, max) }

    /** Forge's question as a sentence. A script's `ListTitle` is only a noun phrase ("amount of life to pay"). */
    private fun numberInstruction(
        sa: SpellAbility,
        title: String,
    ): String =
        if (title.firstOrNull()?.isLowerCase() == true) {
            Localizer.getInstance().getMessage("lblChooseAnnounceForCard", title, sa.hostCard.translatedName)
        } else {
            title
        }

    private fun chooseNumericInput(
        sa: SpellAbility,
        min: Int,
        max: Int,
        instruction: String?,
        genericXReduction: Int? = null,
        confirmSingleValue: Boolean = false,
        question: ForgeAmountQuestion,
    ): Int =
        when {
            // Keep Forge's automatic answer unless a newly bounded activation still needs confirmation.
            min > max || (min == max && !confirmSingleValue) -> min
            sa.api == ApiType.BidLife -> lifeBidding.chooseNumber(sa, min, max)
            else ->
                numericInputGate.await(
                    sourceCard = sa.hostCard,
                    min = min,
                    max = max,
                    defaultOnTimeout = min,
                    logContext = "chooseNumber",
                    instruction = instruction,
                    sourceAbilityIds = numericSourceAbilityIds(sa),
                    genericXReduction = genericXReduction,
                    question = question,
                )
        }.also { bridge.recordChosenNumber(player, sa, it, seating) }

    /**
     * Params overload: the request itself ignores `params`; only an automated
     * answer reads them, because Forge's AI weighs whose counters or vote it is.
     * If Forge ever passes a flag that should change the request, thread it through
     * `NumericInputGate` via a new optional field rather than silently
     * dropping.
     */
    override fun chooseNumber(
        sa: SpellAbility,
        string: String,
        min: Int,
        max: Int,
        params: MutableMap<String, Any>?,
    ): Int {
        if (min >= max) return min
        return numericInputGate.await(
            sourceCard = sa.hostCard,
            min = min,
            max = max,
            defaultOnTimeout = min,
            logContext = "chooseNumber(params)",
            instruction = numberInstruction(sa, string),
            sourceAbilityIds = numericSourceAbilityIds(sa),
            question = { it.chooseNumber(sa, string, min, max, params) },
        )
    }

    /** Engine-thread replacement for PCHuman's GUI list chooser; preserves sparse offered values. */
    override fun chooseNumber(
        sa: SpellAbility,
        title: String,
        values: MutableList<Int>,
        relatedPlayer: Player?,
    ): Int = staticChoiceCoordinator.chooseNumber(sa, title, values).also { bridge.recordChosenNumber(player, sa, it, seating) }

    /**
     * Forge's `PCHuman.announceRequirements` only routes through `chooseNumber` when
     * the cost is mandatory; the optional-X branch goes straight to
     * `getGui().getInteger`, which the headless `ClientGuiGame` shim resolves to a
     * silent `0` (the choose_one path never lands a `NumericInputReq` on the wire).
     *
     * Override redirects both branches through the numeric gate so it fires
     * for "you may pay {X}" triggers (e.g. Wildborn Preserver's ImmediateTrigger).
     */
    override fun announceRequirements(
        ability: SpellAbility,
        min: Int,
        max: Int,
        announce: String,
    ): Int? {
        val cost: Cost? = ability.payCosts
        var effectiveMax = max
        val hasManaX = announce == "X" && cost != null && ability.costHasManaX()
        val activationX = hasManaX && ability.isActivatedAbility && !ability.isPwAbility
        val manaX =
            when {
                hasManaX && ability.isSpell -> ManaXQuote.forCast(ability, player)
                activationX -> ManaXQuote.forActivation(ability, player)
                else -> null
            }
        val activationMax = manaX?.maximum()?.takeIf { activationX }
        var confirmSingleValue = false

        if ("X" == announce && cost != null) {
            val costX = cost.getMaxForNonManaX(ability, player, false)
            val flag = forge.game.player.PlayerController.FullControlFlag.AllowPaymentStartWithMissingResources
            if (costX != null && !player.controller.isFullControl(flag)) {
                effectiveMax = minOf(effectiveMax, costX)
            }
            confirmSingleValue = activationMax != null && min < effectiveMax
            if (activationMax != null && activationMax < min && effectiveMax >= min) {
                costPaymentCoordinator.recordManaPaymentFailure()
            }
            // Preserve the cast path's explicit X choice even when only the minimum is payable.
            val manaMax = activationMax ?: manaX?.maximum()?.takeIf { it > min }
            manaMax?.let { effectiveMax = minOf(effectiveMax, it) }
        }

        if (min > effectiveMax) return null

        return chooseNumericInput(
            ability,
            min,
            effectiveMax,
            announceInstruction(ability, announce),
            manaX?.genericReduction(),
            confirmSingleValue = confirmSingleValue,
        ) {
            if (announce == "NumTimes") {
                timesPayable(ability, effectiveMax)
            } else {
                it.announceRequirements(ability, min, effectiveMax, announce)
            }
        }
    }

    /** Forge's AI pays a repeated cost as often as it can, and settles the count while paying instead of announcing it. */
    private fun timesPayable(
        ability: SpellAbility,
        max: Int,
    ): Int {
        val once = ability.payCosts.totalMana
        var total = ManaCost.ZERO
        return (1..max)
            .takeWhile {
                total = ManaCost.combine(total, once)
                ComputerUtilMana.canPayManaCost(ManaCostBeingPaid(total), ability, player, true)
            }.size
    }

    /** What an announced number is for, in Forge's words; null for the card's X and for a variable without a title. */
    private fun announceInstruction(
        ability: SpellAbility,
        announce: String,
    ): String? =
        when {
            announce == "X" -> null
            // ChooseNumberEffect passes its question where a cost passes the name of its variable.
            ability.api == ApiType.ChooseNumber -> numberInstruction(ability, announce)
            announce == "NumTimes" ->
                Localizer.getInstance().getMessage(
                    "lblHowManyTimesToPay",
                    ability.payCosts.totalMana,
                    ability.hostCard.translatedName,
                )
            else -> ability.getParam("AnnounceTitle")?.let { numberInstruction(ability, it) }
        }

    // -- Play spell --------------------------------------------------------
    // PCHuman uses HumanPlay + HumanPlaySpellAbility (desktop Input classes)

    override fun playChosenSpellAbility(chosenSa: SpellAbility): Boolean {
        val choices = priorityLoopCoordinator?.takeCastChoices(chosenSa) ?: CastChoices()
        return bridge.journal.activeCast.during(choices) { playSubmittedAbility(chosenSa) }
    }

    private fun playSubmittedAbility(chosenSa: SpellAbility): Boolean {
        // Use the upstream PlaySpellAbility path so cost decisions, optional
        // costs, rollback, splice, and mana conversion all stay centralized.
        //
        // Targets may be pre-set on the outer SA when the client's Cast
        // PerformAction carries target ids — SpellExecutor.applyTargets()
        // populates them before this seam runs. When targets are NOT pre-set
        // we pass mayChooseTargets=true so the engine invokes setupTargets(),
        // which walks the SA chain (including post-makeChoices wrapper subs)
        // and routes per-link targeting through selectTargetsInteractively() →
        // InteractivePromptBridge → SelectTargetsReq/Resp.
        chosenSa.setActivatingPlayer(player)

        if (chosenSa.isLandAbility) {
            val success = chosenSa.canPlay()
            if (success) chosenSa.resolve()
            priorityLoopCoordinator?.actionCompleted(success)
            return success
        }

        // Apply optional costs (kicker, buyback, etc.) BEFORE playAbility.
        // Can't delegate to PlaySpellAbility.chooseOptionalAdditionalCosts() because
        // it calls getAbilityToPlay() which blocks on InteractivePromptBridge — deadlock
        // since the engine thread is already in this call.
        // Instead, read the stashed decision from TargetingHandler (set after client
        // responded to CastingTimeOptionsReq). No recorded choice declines optional costs.
        var sa = chosenSa
        val optionalCosts =
            GameActionUtil
                .getOptionalCostValues(sa)
                .filterNot { sa.isOptionalCostPaid(it.type) }
                .toMutableList()
        if (optionalCosts.isNotEmpty()) {
            val chosen = chooseOptionalCosts(sa, optionalCosts)
            sa = GameActionUtil.addOptionalCosts(sa, chosen)
        } else {
            // Keyword-only rows carry their answers on the cast and leave an empty optional-cost index list.
            CostPaymentCoordinator.consumeStashFor(bridge)
        }

        sa.hostCard?.setSplitStateToPlayAbility(sa)

        // Wrapper APIs (Charm, Effect, Repeat, …) often have a non-targeting
        // outer SA whose chosen sub-SAs target. Forge's setupTargets() walks
        // the chain post-makeChoices and only invokes chooseTargetsFor on
        // links where usesTargeting() is true, so passing mayChooseTargets=true
        // is a no-op for genuinely non-targeting chains. The only thing the
        // gate must protect is a pre-set outer-target supplied via the Cast
        // PerformAction — sa.targets.isEmpty() handles that.
        val needsTargeting = sa.targets.isEmpty()
        costPaymentCoordinator.consumeManaPaymentFailure()
        return withActiveSpellSource(sa) {
            val req = PlaySpellAbility(this, sa)
            withModalCastCancellation(sa) { req.playAbility(needsTargeting, false, false) }
        }.also { success ->
            try {
                if (success && CompanionAction.matches(chosenSa)) onCompanionToHand?.invoke(chosenSa)
                if (costPaymentCoordinator.consumeManaPaymentFailure() && !success) {
                    recordPaymentFailure(chosenSa)
                    onManaPaymentFailed?.invoke()
                }
            } finally {
                priorityLoopCoordinator?.actionCompleted(success)
            }
        }
    }

    /** Forge has rolled the action back; re-probe the restored board for the verdict that offered it. */
    private fun recordPaymentFailure(sa: SpellAbility) {
        val diagnostics = affordabilityDiagnostics ?: return
        diagnostics.recordPaymentFailed(sa, ActionAvailability.affordability(sa, player))
    }

    private fun withModalCastCancellation(
        sa: SpellAbility,
        cast: () -> Boolean,
    ): Boolean =
        try {
            cast()
        } catch (_: ModalCastCancelledException) {
            // Cancellation precedes stack placement and cost payment. Forge retains
            // the visibility cache when an enclosing ability is still paying costs.
            player.game.clearTopLibsCast(sa)
            false
        }

    private fun <T> withActiveSpellSource(
        sa: SpellAbility,
        block: () -> T,
    ): T {
        val previous = activeSpellSourceId
        val previousIsSpell = activeSourceIsSpell
        activeSpellSourceId = sa.hostCard?.id ?: previous
        activeSourceIsSpell = sa.isSpell
        return try {
            block()
        } finally {
            activeSpellSourceId = previous
            activeSourceIsSpell = previousIsSpell
        }
    }

    private fun currentSourceEntityId(): Int? =
        activeSpellSourceId
            ?: game
                .stack
                .firstOrNull()
                ?.sourceCard
                ?.id

    override fun chooseSaToActivateFromOpeningHand(usableFromOpeningHand: List<SpellAbility>): List<SpellAbility> =
        openingHandActions.choose(usableFromOpeningHand)

    /**
     * Inherited named votes use generic GUI choices that default without publishing options.
     * The modal bridge retains exact vote handles and blocks the engine thread for a response.
     */
    override fun vote(
        sa: SpellAbility,
        prompt: String,
        options: List<Any>,
        votes: ListMultimap<Any, Player>,
        forPlayer: Player,
        optional: Boolean,
    ): Any? {
        if (!sa.hasParam("Choices")) return super.vote(sa, prompt, options, votes, forPlayer, optional)
        if (options.isEmpty()) return null
        val choices = options.map { it as AbilitySub }
        val request =
            PromptRequest(
                promptType = "choose_one",
                message = prompt,
                options = choices.map { it.description ?: it.toString() },
                min = if (optional) 0 else 1,
                max = 1,
                route = PromptRouteResolver.resolve(PromptSemantic.VoteChoice),
                sourceEntityId = sa.hostCard.id,
            )
        return bridge.requestModalChoice(request, choices, sa.hostCard, sa).firstOrNull()
    }

    /**
     * Inherited effect choices discard ability context through GUI views and silently default.
     * Reuse the exact-handle modal bridge while the engine thread waits for the selected effects.
     */
    override fun chooseSpellAbilitiesForEffect(
        spells: MutableList<SpellAbility>,
        sa: SpellAbility,
        title: String,
        num: Int,
        params: MutableMap<String, Any>?,
    ): List<SpellAbility> = chooseModeForAbility(sa, spells.map { it as AbilitySub }.toMutableList(), num, num, false)

    /** Forge's validity loop, run by the gate so it re-asks with feedback and reads `StaticData`. */
    override fun chooseCardName(
        sa: SpellAbility,
        cpp: Predicate<ICardFace>,
        valid: String,
        message: String,
    ): String = namingBesideRevealedHand(sa) { cardNameInputGate.chooseValidName(sa, cpp, valid, message, player) }

    /**
     * Inherited unrestricted input materializes the catalog and defaults through the GUI.
     * The engine thread awaits one name and lazily validates its exact face instead.
     */
    override fun chooseSingleCardFace(
        sa: SpellAbility,
        message: String,
        cpp: Predicate<ICardFace>,
        name: String,
    ): ICardFace = namingBesideRevealedHand(sa) { cardNameInputGate.await(sa, message, cpp) }

    /** The hand this effect showed stays in view while [ask] waits, and no later choice shows it again. */
    private fun <T> namingBesideRevealedHand(
        sa: SpellAbility,
        ask: () -> T,
    ): T {
        if (SpellAbilityShapes.followsPrivateHandLook(sa)) bridge.keepHandLookPrivate()
        return try {
            ask()
        } finally {
            bridge.journal.activeRevealEntry()?.let(bridge.journal::clearActiveReveal)
        }
    }

    /**
     * Inherited card-face choices default through the GUI; the engine thread awaits an exact dungeon ID.
     * Null when no face is left (Garth One-Eye after all six names): Forge then names nothing.
     */
    override fun chooseSingleCardFace(
        sa: SpellAbility,
        faces: List<ICardFace>,
        message: String,
    ): ICardFace? =
        if (sa.api == ApiType.Venture) staticChoiceCoordinator.chooseDungeon(faces, sa) else super.chooseSingleCardFace(sa, faces, message)

    /** Inherited single-effect choices default through the GUI; room handles return from the value-choice runtime. */
    override fun chooseSingleSpellForEffect(
        spells: List<SpellAbility>,
        sa: SpellAbility,
        title: String,
        params: MutableMap<String, Any>?,
    ): SpellAbility =
        if (sa.api ==
            ApiType.Venture
        ) {
            staticChoiceCoordinator.chooseRoom(spells, sa)
        } else {
            super.chooseSingleSpellForEffect(spells, sa, title, params)
        }

    override fun chooseModeForAbility(
        sa: SpellAbility,
        possible: MutableList<AbilitySub>,
        min: Int,
        num: Int,
        allowRepeat: Boolean,
    ): List<AbilitySub> {
        if (possible.isEmpty()) return emptyList()

        val fullList = sa.getAdditionalAbilityList("Choices")
        if (!allowRepeat && min == num && num == possible.size && (fullList == null || fullList.size == possible.size)) {
            return possible
        }

        val labels = possible.map { it.description ?: it.toString() }

        val request =
            PromptRequest(
                promptType = if (num == 1) "choose_one" else "choose_cards",
                message = "Choose mode for ${sa.hostCard.translatedName}",
                options = labels,
                min = min,
                max = num,
                allowRepeat = allowRepeat,
                defaultIndex = 0,
                route = PromptRouteResolver.resolve(PromptSemantic.ModalChoice),
                sourceEntityId = sa.hostCard.id,
                isTriggeredAbility = sa.isTrigger,
                // A resolving trigger asks through its effect or a sub-ability; the prompt names its stack object.
                forgeAbilityId = if (sa.isTrigger) currentStackAbilityId(sa) ?: sa.id else 0,
                askingAbility = bridge.askingAbility(sa),
            )
        return bridge.requestModalChoice(request, possible, sa.hostCard, sa)
    }

    // -- Mulligan / starting player ----------------------------------------
    // The engine's MulliganService calls these on the game thread.
    // When a MulliganBridge is wired, they block until the client
    // submits a decision. Without a bridge (tests, AI), they auto-decide.

    override fun mulliganKeepHand(
        mulliganingPlayer: Player,
        cardsToReturn: Int,
    ): Boolean {
        val mb =
            mulliganBridge ?: run {
                log.debug("mulliganKeepHand: no bridge, auto-keep")
                return true
            }
        return mb.awaitKeepDecision(player.id, cardsToReturn)
    }

    override fun tuckCardsViaMulligan(
        hand: CardCollectionView,
        cardsToReturn: Int,
    ): CardCollectionView {
        if (cardsToReturn <= 0) return CardCollection()
        val mb =
            mulliganBridge ?: run {
                log.debug("tuckCardsViaMulligan: no bridge, auto-tuck {}", cardsToReturn)
                val toReturn = CardCollection()
                for (i in 0 until cardsToReturn.coerceAtMost(hand.size)) {
                    toReturn.add(hand[i])
                }
                return toReturn
            }
        val cards = mb.awaitTuckDecision(player.id, cardsToReturn, hand)
        return CardCollection(cards)
    }

    override fun chooseStartingPlayer(isFirstGame: Boolean): Player {
        // Forge calls this during startup, before it draws opening hands.
        return startingPlayer?.invoke() ?: player
    }

    // ═══════════════════════════════════════════════════════════════════
    // Game-loop overrides — delegate to PriorityLoopCoordinator when the
    // action bridge is present. Fall through to PCHuman's default otherwise
    // (tests that construct GameBridge without a session layer).
    // ═══════════════════════════════════════════════════════════════════

    override fun chooseSpellAbilityToPlay(): List<SpellAbility>? {
        val coord = priorityLoopCoordinator ?: return super.chooseSpellAbilityToPlay()
        return coord.chooseSpellAbility()
    }

    /**
     * PCHuman edits the attack already in [combat] through its GUI. Forge calls this
     * again after rejecting a declaration, with the rejected attackers still
     * registered. A bridge declaration names the complete attack, so the attacking
     * player's previous attackers are removed before awaiting it on the engine thread.
     */
    override fun declareAttackers(
        attacker: Player,
        combat: Combat,
    ) {
        val coord = priorityLoopCoordinator ?: return super.declareAttackers(attacker, combat)
        combat.attackers.filter { it.controller == attacker }.forEach(combat::removeFromCombat)
        coord.declareAttackers(attacker, combat)
    }

    /**
     * PCHuman opens a GUI ordering choice. On the engine thread, use the Exert
     * alternative already committed by the attack declaration instead.
     */
    override fun exertAttackers(attackers: MutableList<Card>): MutableList<Card> {
        val coord = priorityLoopCoordinator ?: return super.exertAttackers(attackers)
        return CardCollection(coord.exertAttackers(attackers))
    }

    override fun enlistAttackers(attackers: MutableList<Card>): MutableList<Card> {
        val coord = priorityLoopCoordinator ?: return super.enlistAttackers(attackers)
        val selected = coord.enlistAttackers(attackers)
        return CardCollection(selected)
    }

    override fun declareBlockers(
        defender: Player,
        combat: Combat,
    ) {
        val coord = priorityLoopCoordinator ?: return super.declareBlockers(defender, combat)
        coord.declareBlockers(defender, combat)
    }

    // ═══════════════════════════════════════════════════════════════════
    // Static application confirmations
    // ═══════════════════════════════════════════════════════════════════

    /**
     * Optional statics (`Optional$ True` surveil counts, mana-type conversion) arrive with no
     * mode and ask the player through the optional-action gate; PCHuman's desktop InputConfirm
     * has no headless route. Declining, also on timeout, leaves the static unapplied.
     * Payability probes ask about mana conversion too; they answer from the active policy.
     *
     * A blocked attacker that may assign its combat damage as though it weren't blocked asks
     * with its damage request, before Forge asks for the division, also when its blockers have
     * all left combat: all of the damage to the defender it attacks is yes, a division among its
     * blockers is no and answers the division Forge asks next. Automated answers, probes and
     * timeouts decline.
     *
     * Dividing combat damage as the player chooses (Butcher Orgg) and an unblocked attacker assigning
     * it to a creature (Cunning Giant) ask through the optional-action gate. After yes, Forge asks for
     * the division (a damage request with a slot for the defending player and no lethal order; see
     * [dividingAsChosen]) or for the creature. A divide question after the as-though-unblocked request
     * declines: that request already carried the division.
     */
    override fun confirmStaticApplication(
        hostCard: Card,
        mode: PlayerActionConfirmMode?,
        message: String?,
        logic: String?,
    ): Boolean {
        if (mode == PlayerActionConfirmMode.AlternativeDamageAssignment) {
            val combat = hostCard.game.combat
            val blockers = combat?.getBlockers(hostCard).orEmpty()
            val coord = priorityLoopCoordinator
            val divides = ForgeMessages.isDivideAsChosen(message, hostCard)
            val asks =
                when {
                    NonInteractiveScope.active != null || coord == null -> false
                    ForgeMessages.isAssignAsUnblocked(message) -> true
                    divides ->
                        combat?.isBlocked(hostCard) != true ||
                            !StaticAbilityAssignCombatDamageAsUnblocked.assignCombatDamageAsUnblocked(hostCard)
                    else -> ForgeMessages.isAssignToCreature(message, hostCard)
                }
            // Each divide question replaces any earlier answer for the card.
            if (divides) dividingAsChosen -= hostCard.id
            if (!asks || coord == null) {
                log.info("confirmStaticApplication: declining AlternativeDamageAssignment for {}", hostCard.name)
                return false
            }
            if (!ForgeMessages.isAssignAsUnblocked(message)) {
                val yes = optionalActionGate.await(hostCard = hostCard, defaultOnTimeout = false, logContext = "confirmStaticApplication")
                if (yes && divides) dividingAsChosen[hostCard.id] = damageStep(hostCard)
                return yes
            }
            val ordered = CardCollection(blockers)
            val damage = hostCard.netCombatDamage
            val defender = combat?.getDefenderByAttacker(hostCard)
            return coord.promptToIgnoreBlockers(hostCard, ordered, damage, defender) {
                super.assignCombatDamage(hostCard, ordered, null, damage, defender, false)
            }
        }
        NonInteractiveScope.active?.let { policy -> return policy == NonInteractiveScope.Policy.BEST_EFFORT }
        return optionalActionGate.await(
            hostCard = hostCard,
            defaultOnTimeout = false,
            logContext = "confirmStaticApplication",
        )
    }

    // ═══════════════════════════════════════════════════════════════════
    // Combat damage assignment
    // ═══════════════════════════════════════════════════════════════════

    /**
     * Cards whose player chose to divide their combat damage as they choose, with the damage step of that
     * answer; Forge asks for that division next. When the card's damage joins a band, the attacking player
     * assigns it instead, so an answer counts only in its own step.
     */
    private val dividingAsChosen = mutableMapOf<Int, Pair<Int, PhaseType?>>()

    private fun damageStep(card: Card) = card.game.phaseHandler.let { it.turn to it.phase }

    /** Whether [card]'s next damage request in this step is the division its player chose. */
    private fun isDividingAsChosen(card: Card) = dividingAsChosen[card.id] == damageStep(card)

    override fun assignCombatDamage(
        attacker: Card,
        blockers: CardCollectionView,
        remaining: CardCollectionView?,
        damageDealt: Int,
        defender: GameEntity?,
        overrideOrder: Boolean,
    ): MutableMap<Card?, Int>? {
        val dividesAsChosen = isDividingAsChosen(attacker)
        dividingAsChosen -= attacker.id
        // No damage to divide (a 0-power creature blocking several attackers): nothing to ask.
        if (damageDealt <= 0) return mutableMapOf()
        // Single blocker, no trample → auto-assign, no UI needed.
        val needsManualAssign =
            dividesAsChosen ||
                blockers.size > 1 ||
                (attacker.hasKeyword(Keyword.TRAMPLE) && defender != null)
        val fallback: () -> MutableMap<Card?, Int>? = {
            super.assignCombatDamage(attacker, blockers, remaining, damageDealt, defender, overrideOrder)
        }
        val coord = priorityLoopCoordinator
        // An earlier answer (another attacker's, or declining to assign as though unblocked) already divided it.
        if (!dividesAsChosen) coord?.takeCachedCombatDamage(attacker, blockers)?.let { return it }
        if (!needsManualAssign) return fallback()
        if (!dividesAsChosen) forcedSingleBlockerDivision(attacker, blockers, damageDealt)?.let { return it }
        if (coord == null) return fallback()
        val division = coord.promptForCombatDamage(attacker, blockers, damageDealt, defender, dividesAsChosen, fallback)
        // Forge's blocker loop cannot take a player entry of zero; it assigns nothing anyway.
        if (dividesAsChosen && division?.get(null) == 0) division.remove(null)
        return division
    }

    /**
     * A lone blocker whose lethal damage absorbs all of the attacker's damage leaves one legal division
     * (CR 510.1c): everything to that blocker. Not a choice, so no prompt.
     */
    private fun forcedSingleBlockerDivision(
        attacker: Card,
        blockers: CardCollectionView,
        damageDealt: Int,
    ): MutableMap<Card?, Int>? {
        val blocker = blockers.singleOrNull() ?: return null
        val lethal = blocker.getExcessDamageValue(attacker.hasKeyword(Keyword.DEATHTOUCH))
        return if (damageDealt <= lethal) mutableMapOf(blocker to damageDealt) else null
    }

    override fun notifyStateChanged() {
        if (onStateChanged != null) {
            try {
                onStateChanged.invoke()
            } catch (ex: Exception) {
                log.debug("State notification failed: ${ex.message}")
            }
        }
    }
}

/** Compound selectors need their own wording. Never widen one to its first alternative. */
private fun CostExile.graveyardExileFilter(): GraveyardExileFilter? =
    when (type) {
        "Card" -> GraveyardExileFilter.Card
        "Card.Other" -> GraveyardExileFilter.OtherCard
        "Creature" -> GraveyardExileFilter.Creature
        "Creature.Other" -> GraveyardExileFilter.OtherCreature
        else -> null
    }

/**
 * Prompt semantic for a return cost: ninjutsu's and sneak's unblocked attacker, or beam me up's own
 * creature-you-control return, which Forge marks with the `canBeBeamedUp` property. Any other return,
 * including an additional cost on a beam me up spell, stays generic.
 */
private fun CostReturn.returnSemantic(): PromptSemantic =
    when {
        type.contains("attacking+unblocked") || descriptiveType.contains("unblocked attacker", ignoreCase = true) ->
            PromptSemantic.ReturnUnblockedAttackerCost
        type.contains("canBeBeamedUp") -> PromptSemantic.ReturnCreatureCost
        else -> PromptSemantic.Generic
    }

/**
 * Forge's companion choice for [player], the same on every seat: the companion its deck
 * designates (none when that card is not eligible), or the first eligible one when it designates none.
 */
internal fun <T : GameEntity> chooseDesignatedCompanion(
    options: FCollectionView<T>,
    player: Player,
): T? {
    val named = player.registeredPlayer.deck.designatedCompanion ?: return options.firstOrNull()
    return options.firstOrNull { (it as? Card)?.paperCard?.name == named }
}
