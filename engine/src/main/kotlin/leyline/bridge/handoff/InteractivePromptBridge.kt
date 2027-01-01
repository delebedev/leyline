package leyline.bridge.handoff

import forge.game.Game
import forge.game.GameEntity
import forge.game.card.Card
import forge.game.player.Player
import forge.game.replacement.ReplacementEffect
import forge.game.spellability.AbilitySub
import forge.game.spellability.SpellAbility
import forge.game.zone.ZoneType
import leyline.DevCheck
import leyline.bridge.NonInteractiveScope
import leyline.bridge.types.AskingAbility
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.InstanceId
import leyline.bridge.types.PrioritySignal
import leyline.bridge.types.PromptCandidateRefDto
import leyline.bridge.types.ResolvedAbilityIdentity
import leyline.bridge.types.RevealZone
import leyline.bridge.types.SeatId
import leyline.bridge.types.StackTargetAffectee
import org.slf4j.LoggerFactory
import wotc.mtgo.gre.external.messaging.Messages.StaticList
import java.util.concurrent.ConcurrentLinkedQueue

internal class StrictPromptRefusalException(
    message: String,
) : IllegalStateException(message)

internal fun refuseStrictPrompt(message: String): Nothing = throw StrictPromptRefusalException(message)

/**
 * Thread-safe bridge between the blocking engine thread and async Netty handlers.
 *
 * When the engine needs interactive input, the bridge dispatches to the
 * match-scoped runtime that owns that wire family. Untyped choices resolve
 * synchronously; client-visible windows never share a generic pending slot.
 */
class InteractivePromptBridge(
    timeoutMs: Long? = DEFAULT_TIMEOUT_MS,
    private val prioritySignal: PrioritySignal? = null,
    private val strict: Boolean = DevCheck.strict,
    private val departure: SeatDeparture = SeatDeparture(),
) {
    private val configuredTimeoutMs = timeoutMs

    /** Null waits without a deadline; zero asks nothing and takes the default, as for a player who left the game. */
    val timeoutMs: Long? get() = if (departure.left) 0L else configuredTimeoutMs

    /**
     * Forge-id → leyline iid lookup. Set by [leyline.game.state.GameBridge]
     * after construction (the bridge is created before its owning GameBridge
     * is fully initialised, so a setter is the lowest-coupling way to wire
     * this). Used for record-time iid resolution of pending TargetSpec
     * entries — see [PendingTarget.affectorInstanceIdAtRecord].
     */
    @Volatile
    var forgeIidResolver: ((ForgeCardId) -> InstanceId)? = null

    /** Last zone recorded by diff tracking, used as prompt transfer context. */
    @Volatile
    var trackedZoneResolver: ((ForgeCardId) -> ZoneType?)? = null

    @Volatile
    var instanceIdReservoir: (() -> InstanceId)? = null

    /** This seat's simultaneous triggered abilities while it orders them, shown in the Pending zone. */
    @Volatile var orderingTriggers: List<SpellAbility> = emptyList()

    @Volatile
    var abilityIdentityResolver: ((SpellAbility) -> ResolvedAbilityIdentity?)? = null

    @Volatile
    var cardGrpIdResolver: ((Card) -> Int)? = null

    @Volatile
    var cardNameGrpIdResolver: ((String) -> Int?)? = null

    @Volatile
    var triggerStackAbilityInstanceIdResolver: ((Int) -> Int?)? = null

    /**
     * Test observer: as this seat's entity choice starts, the id of the ability it serves, the cards
     * Forge offers and the cards its delayed reveal shows; null as the choice ends. Null in a real match.
     */
    @Volatile
    internal var choiceOfferObserver: ((ChoiceOffer?) -> Unit)? = null

    /** What Forge lets the seat see for one entity choice of the ability [abilityId]. */
    data class ChoiceOffer(
        val abilityId: Int?,
        val options: Set<ForgeCardId>,
        val revealed: Set<ForgeCardId>,
    )

    /** Match-scoped prompt owners. One immutable value is installed and cleared at the match boundary. */
    @Volatile
    internal var runtimeBindings: PromptRuntimeBindings = PromptRuntimeBindings()

    private val modalChoiceAdapter =
        ModalChoicePromptAdapter(
            timeout = { this.timeoutMs },
            strict = strict,
            isGameLoopThread = ::isGameLoopThread,
            runtime = { runtimeBindings.modalChoice },
            prioritySignal = prioritySignal,
            record = ::record,
            labelRuntime = { runtimeBindings.staticChoice },
        )

    /** The optional costs of a spell cast while another spell or ability resolves. */
    internal val resolutionCastCosts = ResolutionCastCostPromptAdapter(this, { this.timeoutMs }, prioritySignal, ::record)

    /**
     * Typed per-seat journal of prompt side-effects. Coordinators record
     * [PromptSideEffect] entries on the engine thread; shell-owned consumers
     * materialize and acknowledge them around GSM assembly.
     */
    val journal: PromptJournal = PromptJournal()

    // --- Pending TargetSpec data (recorded after chooseTargetsFor completes) ---

    /**
     * Pending target group: spell/ability source, ordered affectees, and 1-based group index.
     * [isStackAbility] flips the affector iid from the spell card's iid to the synthesised
     * stack-resident-ability iid via [leyline.game.mapping.FrameIdResolver.stackAbilityIid].
     *
     * [abilityIdentity] fixes the definition and client row while the callback
     * still owns the exact Forge ability. [forgeAbilityId] identifies the
     * targeting callback or, for an ability targeting a stack object, its
     * stack entry. Before admission it identifies the root used to match
     * `SpellCast.rootAbilityForgeId`.
     *
     * [affectorInstanceIdAtRecord] is the spell/ability iid as it stood at
     * record time (after the target group is finalized while the spell is on
     * the stack). Multi-target spells (e.g. Bite Down) emit one TargetSpec per
     * group across multiple GSM drains; the spell's live iid changes when it
     * resolves Stack→Graveyard, so re-deriving the affector iid at emission
     * time would split the per-group TargetSpecs across two iids. Freezing
     * the iid here keeps every group of the same cast pointing at the same
     * stack-resident affector.
     */
    data class PendingTarget(
        val spellForgeCardId: Int,
        val spellName: String,
        val index: Int,
        val affectorInstanceIdAtRecord: Int,
        val affectees: List<StackTargetAffectee>,
        val isStackAbility: Boolean = false,
        val promptId: Int? = null,
        val abilityIdentity: ResolvedAbilityIdentity? = null,
        /** Forge runtime ID used to resolve the owner of this group. */
        val forgeAbilityId: Int = 0,
    )

    data class PendingTargetEntry(
        val version: Long,
        val spec: PendingTarget,
    )

    private val pendingTargetSpecs = PendingTargetStore()

    fun addPendingTargetSpec(spec: PendingTarget) {
        pendingTargetSpecs.add(spec)
    }

    fun removePendingTargetSpecs(predicate: (PendingTarget) -> Boolean) {
        pendingTargetSpecs.removeIf(predicate)
    }

    fun snapshotPendingTargetSpecs(): List<PendingTarget> = pendingTargetSpecs.specs()

    fun snapshotPendingTargetSpecEntries(): List<PendingTargetEntry> = pendingTargetSpecs.entries()

    fun consumePendingTargetSpecs(specs: List<PendingTarget>) = pendingTargetSpecs.consume(specs)

    fun consumePendingTargetSpecEntries(entries: List<PendingTargetEntry>) = pendingTargetSpecs.consumeEntries(entries)

    companion object {
        const val DEFAULT_TIMEOUT_MS = 30_000L
        private const val HISTORY_CAP = 100
        private val log = LoggerFactory.getLogger(InteractivePromptBridge::class.java)
    }

    // ── Call history ────────────────────────────────────────────────────────
    // Records every requestChoice invocation with its outcome. The engine
    // calls controller overrides that silently block on this bridge; without
    // a trace it's impossible to tell WHAT prompted and WHETHER it timed out.
    // Tests inspect `history` to diagnose unexpected blocking calls.

    internal val promptHistory = PromptHistory(HISTORY_CAP)

    /** Immutable snapshot of recent prompt calls (oldest first, capped at [HISTORY_CAP]). */
    val history: List<PromptRecord> get() = promptHistory.snapshot

    val droppedHistoryCount: Int get() = promptHistory.dropped

    /** Policy defaults kept apart from [history] so routine prompts cannot evict them. */
    val defaultHistory: List<PromptRecord> get() = promptHistory.defaults

    /** Policy defaults evicted from [defaultHistory] by its cap. */
    val droppedDefaultCount: Int get() = promptHistory.droppedDefaults

    /** Record an answer a coordinator chose without publishing [request]. */
    fun recordPolicyDefault(
        request: PromptRequest,
        indices: List<Int>,
    ) = record(request, PromptCallStatus.DEFAULTED_POLICY, indices)

    /** Record [indices] chosen for [request] under [rule] without publishing it. */
    fun recordAutomaticAnswer(
        request: PromptRequest,
        rule: AutomaticAnswerRule,
        indices: List<Int>,
    ) = recordPolicyDefault(request.copy(route = ResolvedPromptRoute.AutoResolve(request.route.semantic, rule)), indices)

    /** Record a confirmation answered Yes under [rule] without publishing it. */
    fun recordAutomaticAnswer(
        rule: AutomaticAnswerRule,
        message: String,
        options: List<String>,
        sourceEntityId: Int?,
    ) = recordPolicyDefault(
        PromptRequest(
            promptType = "confirm",
            message = message,
            options = options,
            min = 1,
            max = 1,
            defaultIndex = 0,
            route = ResolvedPromptRoute.AutoResolve(PromptSemantic.Generic, rule),
            sourceEntityId = sourceEntityId,
        ),
        listOf(0),
    )

    private fun record(
        request: PromptRequest,
        outcome: PromptCallStatus,
        result: List<Int>,
    ) = promptHistory.record(request, outcome, result)

    /**
     * Ends [engineThread] at its next prompt call or recorded answer on this bridge.
     * Called when its game loop shuts down: an engine thread busy inside Forge
     * does not see an interrupt, and an effect Forge re-asks forever would
     * otherwise keep it running. Other threads are unaffected.
     */
    fun stop(engineThread: Thread?) = promptHistory.stop(engineThread)
    // ────────────────────────────────────────────────────────────────────────

    // -- Diagnostic context (set by GameLoopController after thread launch) --

    @Volatile private var diagnosticGame: Game? = null

    @Volatile private var diagnosticThread: Thread? = null

    /** Set diagnostic context for timeout messages. Called by [leyline.bridge.coord.GameLoopController]. */
    fun setDiagnosticContext(
        game: Game,
        engineThread: Thread,
    ) {
        diagnosticGame = game
        diagnosticThread = engineThread
    }

    // ── Reveal tracking ─────────────────────────────────────────────────────
    // Engine fires reveal(); the leyline.bridge.forge.PlayerController override
    // pushes forge card IDs here. Leyline drains at diff-build time to produce
    // RevealedCardCreated annotations and populate Revealed zones.

    /**
     * Record of revealed cards: list of forge card IDs + the seatId of the player
     * who revealed them.
     */
    data class RevealRecord(
        val forgeCardIds: List<ForgeCardId>,
        val ownerSeatId: SeatId,
        val viewerSeatId: SeatId,
        val sourceZone: RevealZone? = null,
        val sourceCardId: ForgeCardId? = null,
        val lookOnly: Boolean = false,
    )

    private val revealQueue = ConcurrentLinkedQueue<RevealRecord>()

    /** Push a batch of revealed card IDs (called from engine thread via the PlayerController.reveal override). */
    fun recordReveal(
        forgeCardIds: List<ForgeCardId>,
        ownerSeatId: SeatId,
        viewerSeatId: SeatId,
        sourceZone: RevealZone? = null,
        sourceCardId: ForgeCardId? = null,
        lookOnly: Boolean = false,
    ) {
        if (forgeCardIds.isEmpty()) return
        revealQueue.add(RevealRecord(forgeCardIds, ownerSeatId, viewerSeatId, sourceZone, sourceCardId, lookOnly))
        log.debug("Reveal recorded: {} cards for seat {}", forgeCardIds.size, ownerSeatId)
    }

    /** Clear all accumulated state for puzzle hot-swap. */
    fun resetForPuzzle() {
        promptHistory.clear()
        revealQueue.clear()
        pendingTargetSpecs.clear()
        journal.resetForPuzzle()
    }

    /** Drain all pending reveal records (called from annotation-build thread). */
    fun drainReveals(): List<RevealRecord> {
        val result = mutableListOf<RevealRecord>()
        while (true) {
            val record = revealQueue.poll() ?: break
            result.add(record)
        }
        return result
    }

    /**
     * Called from the engine thread. Interactive routes block until a client
     * response or timeout; [ResolvedPromptRoute.AutoResolve] returns its
     * configured default synchronously without publishing pending state.
     *
     * @param request describes the prompt to show the client
     * @return list of selected indices into [request.options]
     */
    fun requestChoice(
        request: PromptRequest,
        targetingSa: SpellAbility? = null,
    ): List<Int> {
        promptHistory.checkNotStopped()
        askAsLabelChoice(request)?.let { return it }
        resolvePromptPolicyDefault(request) { indices ->
            record(request, PromptCallStatus.DEFAULTED_POLICY, indices)
            prioritySignal?.markPromptResolved()
        }?.let { return it }
        // A callback reached outside a real prompt window must refuse, not
        // guess: each fallback below manufactures an answer indistinguishable
        // from a real choice. Strict mode surfaces the bug on the first
        // occurrence; production degrades loudly.
        val scope = NonInteractiveScope.active
        if (scope != null) {
            if (strict) {
                refuseStrictPrompt(
                    "[strict] Prompt [${request.promptType}] \"${request.message}\" requested inside non-interactive scope $scope",
                )
            }
            val fallback = listOf(request.defaultIndex)
            record(request, PromptCallStatus.NON_INTERACTIVE_SCOPE, fallback)
            return fallback
        }

        if (!isGameLoopThread()) {
            if (strict) {
                val thread = Thread.currentThread().name
                refuseStrictPrompt(
                    "[strict] Prompt [${request.promptType}] \"${request.message}\" requested from non-game thread $thread",
                )
            }
            val fallback = listOf(request.defaultIndex)
            record(request, PromptCallStatus.NON_GAME_THREAD, fallback)
            return fallback
        }

        val configuredTimeoutMs = timeoutMs
        if (configuredTimeoutMs == 0L) {
            return listOf(request.defaultIndex).also { record(request, PromptCallStatus.DEFAULTED_POLICY, it) }
        }

        requestMigratedChoice(request, targetingSa, configuredTimeoutMs)?.let { return it }
        if (strict) refuseStrictPrompt("No coordinator-owned runtime for ${request.route}")
        val fallback = listOf(request.defaultIndex)
        record(request, PromptCallStatus.DEFAULTED_POLICY, fallback)
        return fallback
    }

    /** Asks an unnamed generic request through [UnnamedLabelChoice] inside an interactive window. */
    private fun askAsLabelChoice(request: PromptRequest): List<Int>? {
        if (!publishesPrompts()) return null
        return when (val plan = UnnamedLabelChoice.plan(request) ?: return null) {
            is UnnamedLabelChoice.Plan.Automatic ->
                plan.indices.also {
                    recordAutomaticAnswer(request, plan.rule, it)
                    prioritySignal?.markPromptResolved()
                }
            is UnnamedLabelChoice.Plan.Ask -> requestStaticChoice(plan.request).mapNotNull(plan.shown::getOrNull)
        }
    }

    /** Route one Forge modal choice through the match-scoped runtime. */
    fun requestModalChoice(
        request: PromptRequest,
        possible: List<AbilitySub>,
        sourceCard: Card,
        sourceAbility: SpellAbility,
    ): List<AbilitySub> = modalChoiceAdapter.request(request, possible, sourceCard, sourceAbility)

    /** Route one iterative mana-source payment with its exact Forge option handles. */
    fun requestManaSourcePayment(
        request: PromptRequest,
        candidateHandles: List<Card>,
        payingAbility: SpellAbility? = null,
        payer: Player? = payingAbility?.activatingPlayer,
    ): ManaSourcePaymentResult {
        val route = request.route as? ResolvedPromptRoute.PayCosts
        val runtime = runtimeBindings.manaSourcePayment
        if (route?.descriptor?.manaSourcePayment == null || runtime == null || !publishesPrompts()) {
            val chosen = requestChoice(request)
            // An optional payment's request offers paying first.
            val declined = route?.descriptor?.manaSourcePayment == ManaSourcePaymentKind.OptionalPayment && chosen.firstOrNull() != 0
            return ManaSourcePaymentResult(chosen, emptyList(), declined)
        }

        return try {
            val result = runtime.awaitPayment(request, candidateHandles, timeoutMs, payingAbility, payer)
            record(request, PromptCallStatus.RESPONDED, result.optionIndices)
            prioritySignal?.markPromptResolved()
            result
        } catch (ex: ManaSourcePaymentTimeoutException) {
            // Forge pays the rest after the payments already made, as when the player is done.
            val fallback = ex.paid
            record(request, PromptCallStatus.TIMEOUT, fallback.optionIndices)
            prioritySignal?.signal()
            fallback
        } catch (ex: Exception) {
            record(request, PromptCallStatus.ERROR, emptyList())
            throw ex
        }
    }

    /** Route one non-iterative PayCosts request with its exact Forge option handles. */
    fun requestOneShotPayCosts(
        request: PromptRequest,
        candidateHandles: List<Card>,
    ): OneShotPayCostsResult {
        val route = request.route as? ResolvedPromptRoute.PayCosts
        val runtime = runtimeBindings.oneShotPayCosts
        if (route?.descriptor?.manaSourcePayment != null || runtime == null) {
            val fallback = listOf(request.defaultIndex)
            record(request, PromptCallStatus.DEFAULTED_POLICY, fallback)
            return fallbackOneShot(fallback, candidateHandles)
        }
        if (!publishesPrompts()) {
            val fallback = listOf(request.defaultIndex)
            record(request, unpublishedStatus(timeoutMs), fallback)
            return fallbackOneShot(fallback, candidateHandles)
        }

        return try {
            val result = runtime.awaitPayment(request, candidateHandles, timeoutMs)
            record(request, PromptCallStatus.RESPONDED, result.optionIndices)
            prioritySignal?.markPromptResolved()
            result
        } catch (_: OneShotPayCostsTimeoutException) {
            val fallback = fallbackOneShot(listOf(request.defaultIndex), candidateHandles)
            record(request, PromptCallStatus.TIMEOUT, fallback.optionIndices)
            prioritySignal?.signal()
            fallback
        } catch (ex: Exception) {
            record(request, PromptCallStatus.ERROR, emptyList())
            throw ex
        }
    }

    /** Route the grounded GatherCounters payment through its match-scoped window and exact handles. */
    fun requestGatherCounters(
        window: GatherCountersWindowInput,
        candidateHandles: List<Card>,
    ): GatherCountersResult {
        val runtime = runtimeBindings.oneShotPayCosts
        if (runtime == null || !publishesPrompts()) {
            return window.recordedFallback(candidateHandles, unpublishedStatus(timeoutMs, noRuntime = runtime == null), ::record)
        }
        val result = runtime.awaitGatherCounters(window, candidateHandles, timeoutMs)
        if (result.timedOut) prioritySignal?.signal() else prioritySignal?.markPromptResolved()
        return result
    }

    /** Route one ordered-card request with its exact Forge option handles. */
    fun requestOrder(
        request: PromptRequest,
        candidateHandles: List<Card>,
        move: OrderMoveIntent? = null,
    ): OrderInteractionResult {
        check(request.route is ResolvedPromptRoute.Order) { "Order route required" }
        if (!publishesPrompts()) {
            return fallbackOrder(requestChoice(request), candidateHandles)
        }
        val runtime = checkNotNull(runtimeBindings.order) { "Order runtime is not registered" }
        return try {
            val result = runtime.awaitOrder(request, candidateHandles, move, timeoutMs)
            record(request, PromptCallStatus.RESPONDED, result.optionIndices)
            prioritySignal?.markPromptResolved()
            result
        } catch (_: OrderInteractionTimeoutException) {
            val fallback = fallbackOrder(listOf(request.defaultIndex), candidateHandles)
            record(request, PromptCallStatus.TIMEOUT, fallback.optionIndices)
            prioritySignal?.signal()
            fallback
        } catch (ex: Exception) {
            record(request, PromptCallStatus.ERROR, emptyList())
            throw ex
        }
    }

    /** Route a fixed-total divided allocation across the exact selected entities. */
    fun requestDistribution(
        request: PromptRequest,
        window: DistributionWindowValue,
    ): DistributionInteractionResult {
        check(request.route is ResolvedPromptRoute.Distribution) { "Distribution route required" }
        if (!publishesPrompts()) {
            val fallback = window.fallback()
            record(request, PromptCallStatus.DEFAULTED_POLICY, fallback.amounts.values.toList())
            return fallback
        }
        val runtime = checkNotNull(runtimeBindings.distribution) { "Distribution runtime is not registered" }
        return try {
            val result = runtime.awaitDistribution(window, timeoutMs)
            record(
                request,
                if (result.timedOut) PromptCallStatus.TIMEOUT else PromptCallStatus.RESPONDED,
                result.amounts.values.toList(),
            )
            if (result.timedOut) prioritySignal?.signal() else prioritySignal?.markPromptResolved()
            result
        } catch (ex: Exception) {
            record(request, PromptCallStatus.ERROR, emptyList())
            throw ex
        }
    }

    /** Route one Scry or Surveil grouping request with its exact Forge card handles. */
    fun requestGrouping(
        request: PromptRequest,
        candidateHandles: List<Card>,
    ): GroupingInteractionResult {
        check(request.route is ResolvedPromptRoute.Grouping) { "Grouping route required" }
        if (!publishesPrompts()) {
            return fallbackGrouping(request, requestChoice(request), candidateHandles)
        }
        val runtime = checkNotNull(runtimeBindings.grouping) { "Grouping runtime is not registered" }
        return try {
            val result = runtime.awaitGrouping(request, candidateHandles, timeoutMs)
            val selected =
                if (candidateHandles.size == 1 && request.options.size == 2) {
                    listOf(if (result.awayHandles.isEmpty()) 0 else 1)
                } else {
                    result.awayHandles.map(candidateHandles::indexOf)
                }
            record(
                request,
                if (result.timedOut) PromptCallStatus.TIMEOUT else PromptCallStatus.RESPONDED,
                selected,
            )
            if (result.timedOut) prioritySignal?.signal() else prioritySignal?.markPromptResolved()
            result
        } catch (ex: Exception) {
            record(request, PromptCallStatus.ERROR, emptyList())
            throw ex
        }
    }

    fun finalizeGroupingArrangement(
        result: GroupingInteractionResult,
        finalTopHandles: List<Card>,
        awayHandles: List<Card>,
    ) {
        if (result.interactionId.isEmpty()) return
        checkNotNull(result.finalizer) { "Grouping result has no exact finalization owner" }
            .finalizeArrangement(result, finalTopHandles, awayHandles)
    }

    /** Route one card-backed SelectN request with its exact Forge option handles. */

    /** True when a prompt requested now reaches a player; otherwise it is answered by its fallback. */
    fun publishesPrompts(): Boolean = NonInteractiveScope.active == null && isGameLoopThread() && timeoutMs != 0L

    fun requestCardSelect(
        request: PromptRequest,
        candidateHandles: List<Card>,
    ): CardSelectInteractionResult {
        check(request.route is ResolvedPromptRoute.CardSelect) { "CardSelect route required" }
        if (!publishesPrompts()) {
            return fallbackCardSelect(request, candidateHandles).also { record(request, unpublishedStatus(timeoutMs), it.optionIndices) }
        }
        val runtime = checkNotNull(runtimeBindings.cardSelect) { "CardSelect runtime is not registered" }
        return try {
            val result = runtime.awaitSelection(request, candidateHandles, timeoutMs)
            record(request, PromptCallStatus.RESPONDED, result.optionIndices)
            prioritySignal?.markPromptResolved()
            result
        } catch (_: CardSelectInteractionTimeoutException) {
            val fallback = fallbackCardSelect(request, candidateHandles)
            record(request, PromptCallStatus.TIMEOUT, fallback.optionIndices)
            prioritySignal?.signal()
            fallback
        } catch (ex: Exception) {
            record(request, PromptCallStatus.ERROR, emptyList())
            throw ex
        }
    }

    /** Route one entity choice of [ability] through the SelectTargets compatibility runtime. */
    fun requestCompatibilityCostSelection(
        request: PromptRequest,
        candidateHandles: List<GameEntity>,
        ability: SpellAbility?,
    ): CompatibilityCostSelectionResult {
        check(request.route is ResolvedPromptRoute.CompatibilityCostSelection) {
            "CompatibilityCostSelection route required"
        }
        val runtime = runtimeBindings.compatibilityCostSelection
        val fallback = listOf(request.defaultIndex).filter { request.min > 0 && it in candidateHandles.indices }
        if (runtime == null || !publishesPrompts()) {
            record(request, unpublishedStatus(timeoutMs, noRuntime = runtime == null), fallback)
            return CompatibilityCostSelectionResult(fallback, fallback.map(candidateHandles::get))
        }
        return try {
            val result = runtime.awaitSelection(request, candidateHandles, ability, timeoutMs)
            record(request, PromptCallStatus.RESPONDED, result.optionIndices)
            prioritySignal?.markPromptResolved()
            result.copy(handles = result.optionIndices.mapNotNull(candidateHandles::getOrNull))
        } catch (_: TargetingInteractionTimeoutException) {
            record(request, PromptCallStatus.TIMEOUT, fallback)
            prioritySignal?.signal()
            CompatibilityCostSelectionResult(
                optionIndices = fallback,
                handles = fallback.map(candidateHandles::get),
                timedOut = true,
            )
        } catch (ex: Exception) {
            record(request, PromptCallStatus.ERROR, emptyList())
            throw ex
        }
    }

    /** The static-choice runtime when a request from this thread would publish a window. */
    internal fun publishingStaticChoiceRuntime(): StaticChoiceInteractionRuntime? =
        runtimeBindings.staticChoice.takeIf { publishesPrompts() }

    /** Route one static enum SelectN request through its frozen protocol values. */
    fun requestStaticChoice(request: PromptRequest): List<Int> {
        val route = request.route
        check(route is ResolvedPromptRoute.StaticChoice) { "StaticChoice route required" }
        if (!publishesPrompts()) {
            return requestChoice(request)
        }
        val runtime = checkNotNull(runtimeBindings.staticChoice) { "StaticChoice runtime is not registered" }
        return try {
            val result = runtime.awaitSelection(request, timeoutMs)
            record(request, PromptCallStatus.RESPONDED, result)
            prioritySignal?.markPromptResolved()
            result
        } catch (_: StaticChoiceInteractionTimeoutException) {
            val fallback = route.descriptor.kind.timeoutAnswer(request)
            record(request, PromptCallStatus.TIMEOUT, fallback)
            prioritySignal?.signal()
            fallback
        } catch (ex: Exception) {
            record(request, PromptCallStatus.ERROR, emptyList())
            throw ex
        }
    }

    /** Route one reveal-backed SelectN request through its exact journal entry and card handles. */
    fun requestRevealChoice(
        request: PromptRequest,
        candidateHandles: List<Card>,
        revealEntry: PromptJournal.RevealEntry,
        recordExiledUnderSource: Boolean,
    ): RevealChoiceInteractionResult {
        check(request.route is ResolvedPromptRoute.RevealChoice) { "RevealChoice route required" }
        if (!publishesPrompts()) {
            val indices =
                try {
                    requestChoice(request)
                } catch (ex: Exception) {
                    journal.clearActiveReveal(revealEntry)
                    throw ex
                }
            return fallbackRevealChoice(
                indices,
                request,
                candidateHandles,
                revealEntry,
                recordExiledUnderSource,
                journal,
            )
        }
        val runtime = checkNotNull(runtimeBindings.revealChoice) { "RevealChoice runtime is not registered" }
        return try {
            val result = runtime.awaitSelection(request, candidateHandles, revealEntry, recordExiledUnderSource, timeoutMs)
            record(
                request,
                if (result.timedOut) PromptCallStatus.TIMEOUT else PromptCallStatus.RESPONDED,
                result.optionIndices,
            )
            if (result.timedOut) prioritySignal?.signal() else prioritySignal?.markPromptResolved()
            result
        } catch (ex: Exception) {
            record(request, PromptCallStatus.ERROR, emptyList())
            throw ex
        }
    }

    /** Replace provisional payment facts with the exact map returned to Forge. */
    fun recordFinalManaSourcePayment(value: FinalManaSourcePaymentValue) {
        runtimeBindings.manaSourcePayment?.recordFinalPayment(value)
    }

    private fun requestTargetingChoice(
        request: PromptRequest,
        targetingSa: SpellAbility?,
        runtime: TargetingInteractionRuntime,
        configuredTimeoutMs: Long?,
    ): List<Int> =
        try {
            val result =
                runtime.awaitTargeting(
                    request,
                    targetingSa,
                    targetingSa?.let(::resolveAbilityIdentity),
                    configuredTimeoutMs,
                )
            record(request, PromptCallStatus.RESPONDED, result)
            prioritySignal?.markPromptResolved()
            result
        } catch (_: TargetingInteractionTimeoutException) {
            val fallback = listOf(request.defaultIndex)
            record(request, PromptCallStatus.TIMEOUT, fallback)
            prioritySignal?.signal()
            fallback
        } catch (ex: Exception) {
            record(request, PromptCallStatus.ERROR, emptyList())
            throw ex
        }

    private fun requestSearchChoice(
        request: PromptRequest,
        runtime: SearchInteractionRuntime,
        configuredTimeoutMs: Long?,
    ): List<Int> =
        try {
            val result = runtime.awaitSearch(request, configuredTimeoutMs)
            record(request, PromptCallStatus.RESPONDED, result)
            prioritySignal?.markPromptResolved()
            result
        } catch (_: SearchInteractionTimeoutException) {
            val fallback = listOf(request.defaultIndex)
            record(request, PromptCallStatus.TIMEOUT, fallback)
            prioritySignal?.signal()
            fallback
        } catch (ex: Exception) {
            record(request, PromptCallStatus.ERROR, emptyList())
            throw ex
        }

    /** Route one competing replacement choice with its exact Forge handles. */
    fun requestReplacement(
        request: PromptRequest,
        possibleReplacers: List<ReplacementEffect>,
    ): ReplacementInteractionResult? {
        check(request.route is ResolvedPromptRoute.SelectReplacement) { "SelectReplacement route required" }
        if (!publishesPrompts()) return null
        val runtime = checkNotNull(runtimeBindings.replacement) { "Replacement runtime is not registered" }
        return try {
            // Null means no typed replacement window exists; the caller asks generically.
            val result = runtime.awaitReplacement(request, possibleReplacers, timeoutMs)
            if (result == null) {
                null
            } else {
                record(
                    request,
                    if (result.timedOut) PromptCallStatus.TIMEOUT else PromptCallStatus.RESPONDED,
                    listOf(result.optionIndex),
                )
                if (result.timedOut) prioritySignal?.signal() else prioritySignal?.markPromptResolved()
                result
            }
        } catch (ex: Exception) {
            record(request, PromptCallStatus.ERROR, emptyList())
            throw ex
        }
    }

    private fun requestMigratedChoice(
        request: PromptRequest,
        targetingSa: SpellAbility?,
        configuredTimeoutMs: Long?,
    ): List<Int>? {
        if (request.route is ResolvedPromptRoute.Targeting) {
            return runtimeBindings.targeting?.let { requestTargetingChoice(request, targetingSa, it, configuredTimeoutMs) }
        }
        if (request.route is ResolvedPromptRoute.Search) {
            return runtimeBindings.search?.let { requestSearchChoice(request, it, configuredTimeoutMs) }
        }
        if (request.route is ResolvedPromptRoute.ModalChoice) {
            error("ModalChoice requests must use requestModalChoice with exact Forge handles")
        }
        return null
    }

    private fun isGameLoopThread(): Boolean = diagnosticThread.let { it == null || it == Thread.currentThread() }

    fun resolveAbilityIdentity(ability: SpellAbility): ResolvedAbilityIdentity? = abilityIdentityResolver?.invoke(ability)

    fun resolveCardGrpId(card: Card): Int = cardGrpIdResolver?.invoke(card) ?: 0

    fun resolveCardNameGrpId(name: String): Int? = checkNotNull(cardNameGrpIdResolver) { "Catalog name resolver unavailable" }.invoke(name)

    fun resolveTriggerStackAbilityInstanceId(abilityId: Int): Int? = triggerStackAbilityInstanceIdResolver?.invoke(abilityId)
}

/** What asks when [sa] asks a question now, with the catalog rows of a trigger still being put on the stack. */
fun InteractivePromptBridge.askingAbility(sa: SpellAbility?): AskingAbility =
    sa?.let { AskingAbility.of(it, { trigger -> resolveAbilityIdentity(trigger)?.abilityGrpId ?: 0 }, ::resolveCardGrpId) }
        ?: AskingAbility.NoAbility

/**
 * The answer to an unanswered static choice: an optional zone search ("you may search")
 * declines, a trigger order is left to the game, and any other choice takes its default.
 */
private fun StaticChoiceKind.timeoutAnswer(request: PromptRequest): List<Int> =
    if (this == StaticChoiceKind.TriggerOrder || (this == StaticChoiceKind.Zone && request.min == 0)) {
        emptyList()
    } else {
        listOf(request.defaultIndex)
    }

/**
 * Describes an interactive prompt the engine needs answered.
 */
enum class PromptSemantic {
    Generic,

    /** Target selection performed by Forge's targeting coordinator. */
    TargetSelection,
    GroupingSurveil,
    GroupingScry,

    /** Separate cards into two piles for a two-pile effect. */
    GroupingPiles,
    ModalChoice,

    /** Named vote options presented through the modal compatibility envelope. */
    VoteChoice,
    SelectNLegendRule,
    SelectNDiscard,
    SelectNDiscardCleanup,
    Search,
    GroupedSearch,

    /** Choose which of several competing self-replacement effects applies first. */
    SelectReplacement,

    /** Order cards going to the bottom of a library. */
    OrderForBottom,

    /** Order cards going to the top of a library. */
    OrderForTop,

    /** Allocate a fixed damage total across already-selected targets. */
    DividedAllocationDamage,

    /** Allocate a fixed counter total across already-selected targets. */
    DividedAllocationCounters,

    /** Divide a prevention amount among targets or among the recipients of simultaneous damage (CR 615.7). */
    DividedAllocationPrevention,

    /** "Choose from revealed hand" — Duress, Revealing Eye, Thoughtseize, etc. */
    RevealChoose,

    /**
     * Resolution-time choice. Dig-shaped all-Card Library candidates and
     * complete chooser-visible Card candidates bind CardSelect; other entity
     * domains remain residual.
     */
    SelectNResolution,

    /** Counter-bearing permanents and players chosen during proliferate. */
    Proliferate,

    /** Manifest Dread's mandatory top-two resolution choice. */
    ManifestDread,

    /** Triggered resolution choice that suspects one of the triggering cards. */
    SuspectChoice,

    /**
     * Brainstorm-style resolution pick: choose hand cards to put into the
     * library, followed by an `OrderReq` for top-library ordering.
     */
    SelectNLibraryPutback,

    /**
     * Sacrifice selection during effect resolution (edict-style prompts).
     * Routes to a regular `SelectNReq`, not the cost-payment envelope.
     */
    SelectNSacrificeEffect,

    /**
     * "Sacrifice N permanents" as a cost-payment selection. Routes to
     * `PayCostsReq` (NonManaPayment / Payment context); resolution sacrifice
     * effects should use [SelectNSacrificeEffect] instead.
     */
    SelectNCostSacrifice,

    /** A fixed payment of graveyard cards. */
    SelectNCostExileFromGrave,

    /** Optional graveyard cards paying generic mana during a spell cast. */
    DelveCost,

    /**
     * Collect Evidence additional cost: choose any number of graveyard cards
     * whose total mana value meets the threshold. Routes to a weighted
     * `PayCostsReq` rather than the fixed-count Escape envelope.
     */
    SelectNCostCollectEvidence,

    /** Enlist's optional attack cost: a PayCostsReq, not target selection. */
    EnlistCost,

    /** Grounded total-power and exact-count tap or untap payments. */
    TapPaymentCost,

    /**
     * Station's tap-a-creature activation cost. Routes to the Station-specific
     * `PayCostsReq` promptId while keeping the normal non-mana payment envelope.
     */
    StationTapCost,

    /** Ninjutsu's "return an unblocked attacker" activation cost. */
    ReturnUnblockedAttackerCost,

    /** Beam me up's "return a creature you control" cast cost. */
    ReturnCreatureCost,

    /** Convoke's tap-creature cost payment. */
    ConvokeCost,

    /** Improvise's tap-artifact cost payment. */
    ImproviseCost,

    /** Waterbend's tap artifact/creature cost payment. */
    WaterbendCost,

    /** A mana payment the player may decline while a spell or ability resolves. */
    OptionalManaPayment,
    AttackManaPayment,

    /** Mutate's resolution-time choice for which component is on top. */
    MutateTopBottom,

    /** Learn's exact Lesson/discard card picker. */
    LearnLesson,

    /** Exact named options represented by prompt-parameter indices. */
    NamedChoice,

    /** Static enum choice over a color domain. */
    StaticColorChoice,

    /** Static enum choice: choose a subtype via `StaticList_SubTypes`. */
    StaticSubtypeChoice,

    /** Static enum choice over an explicit card-type subset. */
    StaticCardTypeChoice,

    /** Static enum choice: choose odd or even via `StaticList_Parities`. */
    StaticParityChoice,

    /** Which of the searcher's zones a "search your library and/or graveyard" effect searches. */
    SearchZoneChoice,

    /** Which of the player's simultaneous triggered abilities goes onto the stack next. */
    TriggerOrderChoice,

    DungeonChoice,
    DungeonRoomChoice,

    /** A card chosen from cards outside the game, such as a spellbook draft, by card definition. */
    OutsideGameCardChoice,
}

/**
 * Engine-thread request for one blocking Forge choice.
 *
 * This is the handoff shape between Forge controller/gui overrides and the
 * typed prompt runtime. It is not the client protocol prompt. Producers fill
 * in the source choice shape, option labels, selection cardinality, semantic
 * route, and optional entity metadata while the engine is blocked in a typed
 * bridge request. The owning runtime materializes the appropriate GRE request
 * (`SelectNReq`, `SelectTargetsReq`, `PayCostsReq`, etc.) and maps a correlated
 * client response back to [options].
 */
data class PromptRequest(
    /** Coarse source shape from the Forge API override; diagnostic only. */
    val promptType: String,
    /** Source/debug text from Forge. MTGA UI text is selected by outbound GRE Prompt.promptId + parameters. */
    val message: String,
    val options: List<String>,
    val min: Int = 1,
    val max: Int = 1,
    val allowRepeat: Boolean = false,
    val defaultIndex: Int = 0,
    val candidateRefs: List<PromptCandidateRefDto> = emptyList(),
    /** Exact card and stack identities provided by Forge's list-target callback. */
    val targetingCandidates: List<TargetingCandidateValue> = emptyList(),
    /** Original callback option index for Forge's optional finish-targeting sentinel. */
    val targetingFinishOptionIndex: Int? = null,
    /** Sole route authority; data-class copies used for re-prompts retain this value. */
    val route: ResolvedPromptRoute = PromptRouteResolver.resolve(PromptSemantic.Generic, candidateRefs.isNotEmpty()),
    /** Per-candidate selection weights for weighted cost-payment prompts. */
    val costSelectionWeights: List<Int> = emptyList(),
    /** Minimum total selected weight for weighted cost-payment prompts. */
    val minSelectionWeight: Int? = null,
    /** Exact stack object used by a grounded tap-payment prompt's CardId parameter. */
    val payCostsPromptSource: PayCostsPromptSourceInput? = null,
    val graveyardExileFilter: GraveyardExileFilter? = null,
    /** The cards answer a cost, so a short answer declines it. */
    val isCostSelection: Boolean = false,
    /** Forge ID of the stack ability an optional mana payment pays for; null names the source card. */
    val manaPaymentStackAbilityId: Int? = null,
    /** Definition of the taxing static ability when an attack has a single source. */
    val attackTaxAbilityDefinitionId: Int? = null,
    /** Source card entity ID for targeting prompts (spell or ability source). */
    val sourceEntityId: Int? = null,
    /** One-based target-group index within the spell or ability. */
    val targetIndex: Int = 1,
    /** Target-group prompt localization id, shared with TargetSpec. */
    val targetPromptId: Int? = null,
    /** An effect changes the target of a spell or ability on the stack, and Forge requires the new one. */
    val mandatoryTargets: Boolean = false,
    /** Source card name when the live Forge id no longer resolves to card data. */
    val sourceCardName: String? = null,
    /** True when modal originates from a triggered ability (ETB), not spell-time. */
    val isTriggeredAbility: Boolean = false,
    /**
     * Forge `SpellAbility.id` for modal and catalog ability prompts. Drives SA-id-keyed
     * surrogate iid resolution for the modal CTO request's `sourceInstanceId`,
     * matching the iid the StateMapper emits on the matching
     * AbilityInstanceCreated. Zero for spell prompts or prompts without an exact ability source.
     */
    val forgeAbilityId: Int = 0,
    /** What asks a choice on the static-choice route; left out, the choice names only its card. The other routes read [forgeAbilityId]. */
    val askingAbility: AskingAbility = AskingAbility.NoAbility,
    /**
     * All revealed cards (unfiltered) for reveal-choose prompts.
     * Maps to `unfilteredIds` in SelectNReq — shows the full hand even when
     * only a subset is selectable (e.g., noncreature nonland for Duress).
     */
    val unfilteredRefs: List<PromptCandidateRefDto> = emptyList(),
    /** Static enum domain for SelectN prompts whose ids are not game object instanceIds. */
    val staticList: StaticList? = null,
    /**
     * Per-option static enum values frozen into coordinator-owned StaticChoice windows.
     * A type choice marks a type without an enum value with null.
     */
    val staticOptionIds: List<Int?> = emptyList(),
    /** A static choice the player may cancel; the runtime then throws [StaticChoiceCancelledException]. */
    val allowCancel: Boolean = false,
    /** Waterbend mana component carried into its PayCostsReq payment envelope. */
    val waterbendManaCost: List<Pair<forge.card.mana.ManaCostShard, Int>> = emptyList(),
    /** Non-localized cost string for Waterbend's PayCostsReq prompt parameter. */
    val waterbendCostString: String? = null,
    /** Frozen source/shape facts for the migrated library-search route. */
    val searchSource: SearchSourceValue? = null,
    /** Library owner supplied by the delayed-reveal callback, independent of the chooser. */
    val searchedSeatId: SeatId? = null,
    /** Ordered, disjoint option-index partitions for SearchFromGroupsReq. */
    val searchGroupOptionIndices: List<List<Int>> = emptyList(),
    /** Frozen source identity for coordinator-owned Scry and Surveil grouping. */
    val groupingSource: GroupingSourceValue? = null,
    /** Kind of a two-pile split; ignored by other prompts. */
    val pileSplit: PileSplit = PileSplit.Ordinary,
) {
    /** Diagnostic identity derived from the immutable route. */
    val semantic: PromptSemantic get() = route.semantic
}

/**
 * Marks the hand just shown as a look by this seat alone. "As this enters, look at a hand" is a replacement
 * effect, not on the stack, so the look is first recorded as a public reveal.
 */
internal fun InteractivePromptBridge.keepHandLookPrivate() {
    journal.activeReveal()?.takeIf { !it.lookOnly }?.let { journal.record(it.copy(lookOnly = true)) }
    drainReveals().forEach {
        val lookOnly = it.lookOnly || it.sourceZone == RevealZone.HAND
        recordReveal(it.forgeCardIds, it.ownerSeatId, it.viewerSeatId, it.sourceZone, it.sourceCardId, lookOnly)
    }
}
