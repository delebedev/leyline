package leyline.game.state

import forge.ai.LobbyPlayerAi
import forge.game.Game
import forge.game.GameEntity
import forge.game.GameEntityView
import forge.game.GameType
import forge.game.ability.ApiType
import forge.game.card.Card
import forge.game.card.CardCollectionView
import forge.game.card.CardView
import forge.game.keyword.Keyword
import forge.game.keyword.KeywordInterface
import forge.game.player.Player
import forge.game.player.PlayerView
import forge.game.spellability.SpellAbility
import forge.game.staticability.StaticAbilityMode
import forge.game.trigger.Trigger
import forge.game.zone.ZoneType
import forge.gamemodes.puzzle.Puzzle
import forge.player.PlayerControllerHuman
import forge.util.MyRandom
import forge.util.ThreadUtil
import leyline.DevCheck
import leyline.bridge.AffordabilityDiagnostics
import leyline.bridge.CompanionAction
import leyline.bridge.OfferDiffDiagnostics
import leyline.bridge.bootstrap.ForgeCatalog
import leyline.bridge.bootstrap.ForgeGames
import leyline.bridge.coord.GameLoopController
import leyline.bridge.coord.MatchCutCoordinator
import leyline.bridge.coord.PriorityPolicyRuntime
import leyline.bridge.forge.RevealTrackingAiController
import leyline.bridge.handoff.BlockingInteraction
import leyline.bridge.handoff.BlockingInteractionRuntime
import leyline.bridge.handoff.GameActionBridge
import leyline.bridge.handoff.InteractivePromptBridge
import leyline.bridge.handoff.MulliganBridge
import leyline.bridge.handoff.PendingActionKind
import leyline.bridge.handoff.RuntimeHorizonMode
import leyline.bridge.handoff.SeatDeparture
import leyline.bridge.types.AbilityDefinitionRef
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.InstanceId
import leyline.bridge.types.MulliganPhase
import leyline.bridge.types.PrioritySignal
import leyline.bridge.types.ProjectionKey
import leyline.bridge.types.ResolvedAbilityIdentity
import leyline.bridge.types.SeatId
import leyline.bridge.types.Seating
import leyline.bridge.types.StackAbilityKey
import leyline.config.ARCHENEMY_COMMANDER
import leyline.config.EngineSettings
import leyline.config.TEAM_COMMANDER
import leyline.domain.deck.DeckSource
import leyline.game.GamePlayback
import leyline.game.annotations.AnnotationBuilder
import leyline.game.bundle.LogicalSequenceState
import leyline.game.codes.CounterTypes
import leyline.game.codes.KeywordGrpIds
import leyline.game.data.CardData
import leyline.game.data.CardProtoBuilder
import leyline.game.data.CardRepository
import leyline.game.data.KeywordAbilityIds
import leyline.game.data.OPENING_HAND_ABILITY_CATEGORY
import leyline.game.event.AttachmentTarget
import leyline.game.event.FrameEventLog
import leyline.game.event.GameEvent
import leyline.game.event.GameEventCollector
import leyline.game.mapping.ObjectMapper
import leyline.game.mapping.StateProjectionEnvironmentCapture
import leyline.game.mapping.ZoneIds
import leyline.game.snapshot.EmblemSnapshot
import leyline.game.snapshot.GrpIdResolver
import leyline.game.snapshot.GsmSnapshot
import org.jetbrains.annotations.VisibleForTesting
import org.slf4j.LoggerFactory
import wotc.mtgo.gre.external.messaging.Messages.ActionsAvailableReq
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import java.lang.reflect.InvocationTargetException
import java.security.SecureRandom
import java.util.Random
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeoutException
import forge.game.player.PlayerController as ForgePlayerController
import leyline.bridge.forge.PlayerController as BridgedPlayerController

/**
 * Bridges the client protocol to a real Forge [Game] engine.
 *
 * Creates a constructed game (human seat 1 + AI seat 2), starts the game loop,
 * and blocks until the engine reaches mulligan. The client handler reads hands
 * and submits keep/mull decisions through this bridge.
 *
 * [ProjectionState] is the single committed authority for client-facing history.
 * Prompt journals and live Forge reads remain shell-owned observations.
 *
 * Threading: [start] blocks the caller (~2-3s first call for card DB, <100ms after).
 * The engine thread blocks at mulligan via [MulliganBridge]. Projection compile
 * through commit is serialized per bridge; engine-thread lifecycle writes must
 * not overlap that boundary.
 */
@Suppress("LargeClass")
class GameBridge(
    /** Stable match identifier for cut compilation and outbound envelopes. */
    private val matchId: String = "forge-match-1",
    /** Whether runtime horizons are observed and delivered outside the engine loop. */
    private val runtimeHorizonMode: RuntimeHorizonMode = RuntimeHorizonMode.Direct,
    /** Playtest config: AI speed, die roll, and the priority and prompt timeouts. */
    val engineSettings: EngineSettings = EngineSettings(),
    /** Logical sequence at match creation, normally the protocol defaults. */
    initialSequence: LogicalSequenceState = LogicalSequenceState(),
    /** Card data repository — lookups for grpId ↔ name, card metadata. */
    val cardRepository: CardRepository,
    /** Proto builder for GameObjectInfo — uses [cardRepository] for static card data. */
    val cardProto: CardProtoBuilder = CardProtoBuilder(cardRepository),
    /** Monotonic deadline and bounded poll for pre-game handoff completion. */
    private val mulliganNowMillis: () -> Long = { System.nanoTime() / 1_000_000 },
    private val awaitMulliganPoll: () -> Unit = { Thread.sleep(POLL_INTERVAL_MS) },
    /** Told when this game's engine loop crashed; see [GameLoopController]. */
    private val onLoopCrash: (Throwable) -> Unit = {},
) : IdMapping,
    PlayerLookup,
    RuntimePriorityView,
    ZoneTracking,
    AnnotationIds,
    EventDrain {
    private val log = LoggerFactory.getLogger(GameBridge::class.java)

    /** One imperative-shell owner for projection cuts and committed playback feeds. */
    internal val cutCoordinator =
        MatchCutCoordinator(
            bridge = this,
            matchId = matchId,
            delayMultiplier = engineSettings.aiDelayMultiplier,
        )

    /** Shell observation state; it does not allocate logical output. */
    val responseAcceptance = ResponseAcceptanceTracker()

    /** Match-scoped owner of mutable priority policy and client settings. */
    val priorityPolicy = PriorityPolicyRuntime(matchId = matchId)
    private val seatPriorityPolicies = mutableMapOf<SeatId, PriorityPolicyRuntime>()

    fun priorityPolicy(seatId: SeatId): PriorityPolicyRuntime = seatPriorityPolicies[seatId] ?: priorityPolicy

    /** Set where a game names who plays; null leaves the one human seat [seating] found. */
    private var namedPeople: Set<SeatId>? = null

    /** Seats played by people; the rest are played by Forge's AI. Empty when the AI plays every seat. */
    val people: Set<SeatId> get() = namedPeople ?: setOf(seating.humanSeat)

    /**
     * More than one person plays. Each has their own prompts, priority policy and connection, and the
     * game waits for whoever must answer without a time limit.
     */
    val sharedTable: Boolean get() = namedPeople.orEmpty().size > 1

    /** When a player gives up or runs out of time, only that player is out and the others play on. */
    internal val playsOnAfterForfeit: Boolean get() = sharedTable && seatIds.size > 2
    private val playersReady = java.util.concurrent.CountDownLatch(1)

    fun releaseHumanStartup() = playersReady.countDown()

    /** A player forfeited; Forge plays no further. The match output stays open for the result. */
    internal fun stopAfterForfeit() = loopController?.shutdown()

    /** Whether the caller is the engine thread, on its way out of a stopped game. */
    internal fun isEngineStoppingHere() = loopController?.isStoppingHere() == true

    private val departures = ConcurrentHashMap<SeatId, SeatDeparture>()

    internal fun departure(seatId: SeatId): SeatDeparture = departures.computeIfAbsent(seatId) { SeatDeparture() }

    /**
     * [seatId]'s player leaves for good and the others play on. An open question to them ends now;
     * a player who holds priority is asked again, once Forge has removed the leaver.
     */
    internal fun leaveTable(seatId: SeatId) {
        departure(seatId).leave()
        cutCoordinator.clocks.left(seatId)
        (people - seatId).forEach { actionBridge(it).recheckPriority() }
    }

    /**
     * Concede for the players who left. Runs on the engine thread between two actions, so no
     * resolving effect meets a player who lost halfway. When this is true the caller has Forge check
     * state-based actions before anything else happens, which removes them.
     */
    internal fun concedeLeavers(): Boolean {
        // A finished game has its winner; conceding now would take the win away.
        if (getGame()?.isGameOver == true) return false
        val leavers =
            departures
                .filterValues { it.left }
                .keys
                .mapNotNull(::getPlayer)
                .filterNot { it.hasLost() }
        leavers.forEach { it.concede() }
        return leavers.isNotEmpty()
    }

    fun isInteractiveSeat(seatId: SeatId): Boolean = seatId in people

    /** Offers made on uncertain affordability and offered actions whose payment failed. */
    val affordabilityDiagnostics = AffordabilityDiagnostics()

    /** Differences between published priority windows and Forge's enumeration; filled when `engine.dev.offer_diff` is on. */
    val offerDiffDiagnostics = OfferDiffDiagnostics()

    /** Puzzle application uses inert choices before journal/feed ownership starts. */
    private val setupBlockingInteractionRuntime =
        object : BlockingInteractionRuntime {
            /**
             * A permanent placed with an "as this enters, choose a card name" replacement names
             * itself; a puzzle's `NamedCard:` entry replaces that name once every card is placed.
             * An effect that rejects its own source's name has no inert answer.
             */
            override fun awaitCardName(interaction: BlockingInteraction.CardName): String {
                check(interaction.validationMessage == null) { "Puzzle setup has no card name the effect accepts" }
                return checkNotNull(
                    this@GameBridge.getGame()?.findById(interaction.sourceId.value),
                ) { "Puzzle setup lost the card naming a card" }.name
            }

            override fun awaitOptional(
                interaction: BlockingInteraction.Optional,
                timeoutMs: Long?,
                defaultOnTimeout: Boolean,
            ): Boolean = defaultOnTimeout

            override fun awaitNumeric(
                interaction: BlockingInteraction.Numeric,
                timeoutMs: Long?,
            ): Int = interaction.defaultValue

            override fun awaitDamage(
                interaction: BlockingInteraction.Damage,
                attacker: Card,
                blockers: CardCollectionView,
                defender: GameEntity?,
                timeoutMs: Long?,
                fallback: () -> MutableMap<Card?, Int>?,
            ): MutableMap<Card?, Int>? = fallback()

            override fun takeCachedDamage(
                attacker: Card,
                blockers: CardCollectionView,
            ): MutableMap<Card?, Int>? = null
        }

    /** Rebind an unpublished puzzle priority window to its initial wire state. */
    fun bindInitialActionWindow(
        actionId: String,
        gameStateId: Int,
    ): ActionsAvailableReq = cutCoordinator.bindInitialActionWindow(actionId, gameStateId)

    /** Bind a client-owned puzzle horizon, or preserve a state-only barrier for runtime delivery. */
    fun bindInitialPuzzleHorizon(
        actionId: String,
        gameStateId: Int,
    ): ActionsAvailableReq? {
        val pending = actionBridge(seating.humanSeat).exactPending(actionId) ?: error("Puzzle action window is no longer pending")
        if (pending.state.kind != PendingActionKind.SYNC_ONLY) return bindInitialActionWindow(actionId, gameStateId)
        cutCoordinator.replaceWithPhaseTransition(actionId, includePriorityPrompt = false)
        return null
    }

    /** Immutable reference data shared by every projection path for this match. */
    internal val stateProjectionEnvironment by lazy { StateProjectionEnvironmentCapture.from(this) }

    /** Guards the committed projection value and compare-and-set installation. */
    internal val projectionLock = Any()

    private var projectionState = ProjectionState.initial(sequence = initialSequence)
    private val activeProjectionEditor = ThreadLocal<ProjectionState.Editor?>()

    internal fun projectionStateSnapshot(): ProjectionState = synchronized(projectionLock) { projectionState }

    fun committedSequence(): LogicalSequenceState = projectionStateSnapshot().sequence

    @VisibleForTesting
    internal fun replaceProjectionStateForTest(state: ProjectionState) {
        synchronized(projectionLock) { projectionState = state }
    }

    internal fun <T> editProjection(
        prior: ProjectionState,
        block: (ProjectionState.Editor) -> T,
    ): Pair<T, ProjectionState> {
        check(activeProjectionEditor.get() == null) { "Nested projection edits are not supported" }
        val editor = prior.editor()
        activeProjectionEditor.set(editor)
        return try {
            block(editor) to editor.freeze()
        } finally {
            activeProjectionEditor.remove()
        }
    }

    internal fun installProjection(transition: ProjectionTransition): Boolean =
        synchronized(projectionLock) {
            if (projectionState.revision != transition.expectedRevision) return false
            check(transition.nextState.revision == transition.expectedRevision + 1) {
                "Projection transition revision must advance exactly once"
            }
            projectionState = transition.nextState
            true
        }

    internal fun commitProjection(
        transition: ProjectionTransition,
        afterInstall: () -> Unit = {},
    ) {
        if (!installProjection(transition)) throw StaleProjectionTransitionException()
        afterInstall()
        pendingEarthbendResolutions.removeAll {
            it.version in transition.acknowledgements.consumedEarthbendResolutionVersions
        }
        consumePromptFacts(transition.acknowledgements.promptFacts)
    }

    private fun <T> updateProjection(block: (ProjectionState.Editor) -> T): T =
        synchronized(projectionLock) {
            val prior = projectionState
            val editor = prior.editor()
            val result = block(editor)
            val next = editor.freeze()
            check(next.sequence == prior.sequence) { "Direct projection edits cannot change logical sequence" }
            if (next.copy(revision = prior.revision) != prior) {
                projectionState = next
            }
            result
        }

    internal fun viewerProjectionCursor(seatId: SeatId = seating.humanSeat): ViewerProjectionCursor =
        projectionStateSnapshot().viewerCursors[seatId] ?: ViewerProjectionCursor()

    internal fun updateViewerProjectionCursor(
        seatId: SeatId = seating.humanSeat,
        block: (ViewerProjectionCursor) -> ViewerProjectionCursor,
    ) {
        updateProjection { editor ->
            editor.viewerCursors[seatId] = block(editor.viewerCursors[seatId] ?: ViewerProjectionCursor())
        }
    }

    private var game: Game? = null
        set(value) {
            field = value
            if (value != null) stopped = false
        }

    /** Set by [shutdown] until the next game is attached; waits return at once while it holds. */
    @Volatile
    private var stopped = false

    /** True when the active game uses Commander/Brawl/Oathbreaker rules. */
    val isBrawlOrCommander: Boolean
        get() = game?.let { isCommanderGame(it) } ?: false
    val isArchenemyCommander: Boolean
        get() = game?.rules?.isArchenemyCommander == true

    private val players: MutableMap<Int, Player> = mutableMapOf()
    internal val deckPrintings = DeckPrintings()

    internal fun bindDeckPrintings() = deckPrintings.bind(players)

    private var loopController: GameLoopController? = null

    /** Ability identity state and lookups; [AbilityIdentities.ledger] counts how each lookup ended. */
    val abilityIdentities = AbilityIdentities(cardRepository, ::abilityCardData)
    internal val dynamicAbilities = DynamicAbilities()

    fun recordStackAbilityIdentity(
        runtimeAbilityId: Int,
        identity: ResolvedAbilityIdentity,
    ) = abilityIdentities.recordStackIdentity(runtimeAbilityId, identity)

    fun stackAbilityIdentity(runtimeAbilityId: Int): ResolvedAbilityIdentity? = abilityIdentities.stackIdentity(runtimeAbilityId)

    fun consumeStackAbilityIdentity(runtimeAbilityId: Int): ResolvedAbilityIdentity? =
        abilityIdentities.consumeStackIdentity(runtimeAbilityId)

    /** Read-only committed correlation for event collection and snapshot capture. */
    fun pendingSpellCast(cardId: ForgeCardId): GameEvent.SpellCast? =
        projectionStateSnapshot().annotations.pendingSpellCasts.find(cardId, cardGrpId(cardId))

    /** Read-only committed correlation for event collection and snapshot capture. */
    fun pendingSpellResolution(cardId: ForgeCardId): GameEvent.SpellResolved? =
        projectionStateSnapshot().annotations.pendingSpellResolutions.find(cardId, cardGrpId(cardId))

    internal fun cardGrpId(cardId: ForgeCardId): Int? = findCard(cardId)?.let(::cardGrpId)

    /**
     * Client grpId of a live card through [GrpIdResolver.peek], so tokens and face-down cards
     * resolve like their projected objects. Read-only: never registers a token identity,
     * and a miss is null rather than a logged or failed resolution.
     */
    internal fun cardGrpId(card: Card): Int? =
        GrpIdResolver
            .peek(card, cardRepository, peekInstanceId(ForgeCardId(card.id))?.value ?: 0, tokenRegistry, deckPrintings[card])
            .takeIf { it != FALLBACK_GRPID }

    fun recordSelectedModalAbilityGrpId(
        rootAbilityId: Int,
        abilityGrpId: Int,
    ) = abilityIdentities.recordSelectedModalAbilityGrpId(rootAbilityId, abilityGrpId)

    fun resolvePendingTriggerAbilityIdentity(
        triggerId: Int,
        spawningRootAbilityId: Int,
        fallback: () -> Int?,
    ): Int? = abilityIdentities.resolvePendingTriggerAbilityIdentity(triggerId, spawningRootAbilityId, fallback)

    fun retainPendingTriggerAbilityIdentities(
        triggerIds: Set<Int>,
        stackRootAbilityIds: Set<Int>,
    ) = abilityIdentities.retainPendingTriggerAbilityIdentities(triggerIds, stackRootAbilityIds)

    fun recordPendingTriggerCleanupIdentity(
        triggerId: Int,
        cleanupAbilityGrpId: Int,
    ) = abilityIdentities.recordPendingTriggerCleanupIdentity(triggerId, cleanupAbilityGrpId)

    fun pendingTriggerCleanupAbilityGrpId(triggerId: Int): Int? = abilityIdentities.pendingTriggerCleanupAbilityGrpId(triggerId)

    internal fun pendingTriggerAbilityGrpId(triggerId: Int): Int? = abilityIdentities.pendingTriggerAbilityGrpId(triggerId)

    internal fun resolveSpawningTriggerAbilityGrpId(trigger: Trigger): Int? = abilityIdentities.spawningTriggerAbilityGrpId(trigger)

    fun paradigmSourceStackIidFor(fid: ForgeCardId): Int? =
        projectionStateSnapshot().annotations.paradigmSourceStackIids[fid]
            ?: findCard(fid)
                ?.effectSource
                ?.let { source -> projectionStateSnapshot().annotations.paradigmSourceStackIids[ForgeCardId(source.id)] }

    /** Shared signal — bridges notify when they have a pending item, replacing poll loops. */
    val prioritySignal = PrioritySignal()

    /** Seed of the current match; [start] and the puzzle start set it. */
    @Volatile
    private var matchSeed: Long? = engineSettings.seed

    /**
     * The die roll that decides who chooses the starting player, drawn once per
     * match. A seeded match draws it from its own generator seeded by the match
     * seed, never from Forge's process-wide one, so earlier games in the process
     * and the order viewers connect in leave it unchanged. The Archenemy takes
     * the first turn. Other matches can fix the winner to a configured seat.
     */
    val dieRoll: DieRoll by lazy {
        val seats = seatIds.size.coerceAtLeast(2)
        val boss =
            game
                ?.takeIf { isArchenemyCommander }
                ?.registeredPlayers
                ?.firstOrNull { it.registeredPlayer.schemes.any() }
        val fixedWinner = seatOf(boss)?.value ?: engineSettings.dieRollWinner
        val winner = fixedWinner?.takeIf { it <= seats }
        if (winner != fixedWinner) {
            log.warn("GameBridge: die-roll winner {} has no seat at a table of {}; drawing one", fixedWinner, seats)
        }
        DieRoll.draw(matchSeed?.let(::Random) ?: Random(), winner, seats)
    }

    /** Seat that won [dieRoll]. */
    val dieRollWinner: Int get() = dieRoll.winner

    // --- Per-seat bridge maps ---

    private val actionBridges = mutableMapOf<Int, GameActionBridge>()
    private val promptBridges = mutableMapOf<Int, InteractivePromptBridge>()
    private val mulliganBridges = mutableMapOf<Int, MulliganBridge>()

    init {
        configureInteractiveSeat(SeatId(1))
    }

    /** People who share a table wait for each other without a limit, and match clocks own the limit where they run. */
    private fun Long?.unlessClocksRule(): Long? = takeUnless { sharedTable || cutCoordinator.clocks.enabled }

    private fun configureInteractiveSeat(seatId: SeatId) {
        actionBridges[seatId.value] =
            GameActionBridge(
                timeoutMs = engineSettings.bridgeTimeoutMs.unlessClocksRule(),
                prioritySignal = prioritySignal,
                windowRuntime = cutCoordinator.actionWindowRuntime(seatId),
                departure = departure(seatId),
            )
        promptBridges[seatId.value] =
            InteractivePromptBridge(
                timeoutMs = engineSettings.promptFailsafeMs.unlessClocksRule(),
                prioritySignal = prioritySignal,
                departure = departure(seatId),
            ).also {
                it.forgeIidResolver = ::getOrAllocInstanceId
                it.trackedZoneResolver = ::trackedZoneFor
                it.instanceIdReservoir = ::reserveInstanceId
                it.abilityIdentityResolver = { sa -> sa.hostCard?.let { card -> resolvePromptAbilityIdentity(card, sa) } }
                it.cardGrpIdResolver = ::resolveGrpId
                it.cardNameGrpIdResolver = { name ->
                    leyline.game.snapshot.DungeonSnapshot
                        .grpId(name, cardRepository)
                }
                it.triggerStackAbilityInstanceIdResolver = { abilityId ->
                    peekProjectionId(StackAbilityKey.FromAbility(abilityId))?.value
                }
            }
        mulliganBridges[seatId.value] =
            MulliganBridge(
                autoKeep = engineSettings.skipMulligan && !sharedTable,
                departure = departure(seatId),
            )
    }

    /** Small seat-scoped facade — keeps handlers off global seat-1 defaults. */
    data class SeatBridges(
        val action: GameActionBridge,
        val prompt: InteractivePromptBridge,
        val mulligan: MulliganBridge,
    )

    /** Parameterized accessor — throws if seat not populated. */
    fun actionBridge(seatId: SeatId): GameActionBridge = actionBridges[seatId.value] ?: error("No action bridge for seat ${seatId.value}")

    internal fun failActionWindows(cause: Throwable) {
        actionBridges.values.forEach { it.failPending(cause) }
    }

    /** Parameterized accessor — throws if seat not populated. */
    fun promptBridge(seatId: SeatId): InteractivePromptBridge =
        promptBridges[seatId.value] ?: error("No prompt bridge for seat ${seatId.value}")

    /** All populated bridge seat IDs (for iterating prompt bridges). */
    fun allSeatIds(): Set<Int> = promptBridges.keys

    /** All protocol seat IDs for players in the current game. */
    val seatIds: List<SeatId> get() = players.keys.sorted().map(::SeatId)

    /** Parameterized accessor — throws if seat not populated. */
    fun mulliganBridge(seatId: SeatId): MulliganBridge =
        mulliganBridges[seatId.value] ?: error("No mulligan bridge for seat ${seatId.value}")

    /** Seat-scoped facade — use in handlers instead of raw seat-1 aliases. */
    override fun seat(seatId: SeatId): SeatBridges =
        SeatBridges(
            action = actionBridge(seatId),
            prompt = promptBridge(seatId),
            mulligan = mulliganBridge(seatId),
        )

    /**
     * A card copy a play effect made in exile and is about to cast, while its state publishes. Forge
     * keeps a token off every zone's card list but the battlefield's, so the snapshot adds it here.
     */
    @Volatile
    internal var copyAwaitingCast: Card? = null

    /** Test observer: each reveal record as a frame drains it. Null in a real match. */
    @VisibleForTesting
    @Volatile
    internal var revealObserver: ((InteractivePromptBridge.RevealRecord) -> Unit)? = null

    /** Drain every seat's reveal queue: each record names its own viewer. */
    fun drainReveals(): List<InteractivePromptBridge.RevealRecord> =
        promptBridges
            .toSortedMap()
            .values
            .flatMap { it.drainReveals() }
            .also { records -> revealObserver?.let(records::forEach) }

    /**
     * Pre-populate auto-pass bridges for a synthetic seat.
     * Used by tests that need an extra passive seat without AI wiring.
     *
     * timeout=0 means: action bridge returns PassPriority immediately,
     * prompt bridge returns defaultIndex immediately, mulligan auto-keeps.
     */
    fun configureSyntheticSeat(seatId: SeatId) {
        actionBridges[seatId.value] = GameActionBridge(timeoutMs = 0, prioritySignal = prioritySignal)
        promptBridges[seatId.value] =
            InteractivePromptBridge(timeoutMs = 0, prioritySignal = prioritySignal).also {
                it.forgeIidResolver = ::getOrAllocInstanceId
                it.trackedZoneResolver = ::trackedZoneFor
                it.instanceIdReservoir = ::reserveInstanceId
                it.abilityIdentityResolver = { sa -> sa.hostCard?.let { card -> resolvePromptAbilityIdentity(card, sa) } }
            }
        mulliganBridges[seatId.value] = MulliganBridge(autoKeep = true)
        log.info("GameBridge: seat {} configured as synthetic (auto-pass)", seatId.value)
    }

    /** Human player's controller — set during [start]/[startFromPuzzle] for debug observability. */
    var humanController: BridgedPlayerController? = null
        private set

    private class PlaybackRegistry {
        private val bySeat = mutableMapOf<SeatId, GamePlayback>()

        fun get(seatId: SeatId): GamePlayback? = bySeat[seatId]

        fun register(
            seatId: SeatId,
            playback: GamePlayback,
        ) {
            bySeat[seatId] = playback
        }

        fun values(): Collection<GamePlayback> = bySeat.values

        fun clear() = bySeat.clear()
    }

    /** Per-seat action playback — captures remote-action state diffs via EventBus. Empty before start(). */
    private val playbackRegistry = PlaybackRegistry()

    /** Convenience: controlled-player playback for single-player (1vAI) matches. */
    val playback: GamePlayback? get() = playbackFor(seating.humanSeat)

    override fun playbackFor(seatId: SeatId): GamePlayback? = playbackRegistry.get(seatId)

    /** Publishes a card copy awaiting its cast through the match's playback. */
    internal fun publishCardCopyCreated(copy: Card) = playbackRegistry.values().forEach { it.publishCardCopyCreated(copy) }

    fun throwIfGameLoopFailed() {
        loopController?.throwIfFailed()
        playbackRegistry.values().firstNotNullOfOrNull(GamePlayback::failure)?.let { throw it }
    }

    @VisibleForTesting
    internal fun gameLoopControllerForTest(): GameLoopController? = loopController

    internal fun acknowledgePlaybackFrame(seatId: SeatId) {
        playbackFor(if (sharedTable) SeatId(1) else seatId)?.onFrameCommitted()
    }

    @VisibleForTesting
    internal fun registerPlaybackForTest(
        seatId: SeatId,
        playback: GamePlayback,
    ) {
        playbackRegistry.register(seatId, playback)
    }

    private fun registerPlayback(
        game: Game,
        seatId: SeatId,
        captureLocalActions: Boolean,
    ): GamePlayback {
        val playback =
            GamePlayback(
                bridge = this,
                seatId = seatId.value,
                captureLocalActions = captureLocalActions,
            )
        playbackRegistry.register(seatId, playback)
        game.subscribeToEvents(playback)
        return playback
    }

    /** Registers journal collection and playback hooks before the engine thread starts. */
    private fun registerPlaybackPipeline(
        game: Game,
        seatId: SeatId,
        captureLocalActions: Boolean,
    ) {
        promptBridge(seatId).runtimeBindings = cutCoordinator.promptRuntimes(seatId).bindings(seatId)
        val collector = GameEventCollector(this)
        eventCollector = collector
        game.subscribeToEvents(collector)
        registerContinuousEffectCapture(game)
        val playback = registerPlayback(game, seatId, captureLocalActions)
        game.phaseHandler.setMainGameLoopStartedHook(playback::onMainGameLoopStarted)
        game.phaseHandler.setMainLoopStepCompletionHook {
            // Remove a leaver before the next step: Forge's turn change never gets past a player who conceded but is still seated.
            if (concedeLeavers()) game.action.checkGameOverCondition()
            playback.onMainLoopStepCompleted()
        }
        game.phaseHandler.setAttackersDeclaredCompletionHook(playback::onAttackersDeclaredCompleted)
        game.phaseHandler.setBlockersDeclaredCompletionHook(playback::onBlockersDeclaredCompleted)
        game.phaseHandler.setCombatEndedCompletionHook(playback::onCombatEndedCompleted)
    }

    /** Event collector — captures Forge engine events for annotation building. Null before start(). */
    var eventCollector: GameEventCollector? = null
        private set

    private var continuousEffectCapture: ContinuousEffectCapture? = null

    private fun registerContinuousEffectCapture(game: Game) {
        val capture = ContinuousEffectCapture(this, game)
        continuousEffectCapture = capture
        game.continuousEffectObserver.setListener(capture::record)
    }

    /**
     * Look up a Forge [Card] by [ForgeCardId]. Used by snapshot-based pipeline stages
     * that need per-card Forge state while [ObjectMapper] and downstream callers
     * migrate to [GsmSnapshot]. Returns null if the card is not in any zone.
     */
    fun findCard(fid: ForgeCardId): Card? = game?.findById(fid.value)

    /** Resolve a batch on the engine thread without running any ability or registry code during the walk. */
    internal fun findCardsForRegistryPrewarm(ids: Set<ForgeCardId>): Map<ForgeCardId, Card> {
        if (ids.isEmpty()) return emptyMap()
        val firstById = HashMap<ForgeCardId, Card>()
        game?.forEachCardInGame { card ->
            val id = ForgeCardId(card.id)
            if (id in ids) firstById.putIfAbsent(id, card)
            firstById.size < ids.size
        }
        return firstById
    }

    /**
     * Resolve a Forge [Card] to its client grpId — single entry point for runtime
     * callers that hold a live Forge card without a [leyline.game.snapshot.CardSnapshot]
     * in scope (e.g. [leyline.match.ActionPerformer] resolving an incoming action).
     *
     * Threads the token registry + card repository so callers can't accidentally
     * omit dependencies. Delegates to [GrpIdResolver.resolve].
     *
     * @param card the Forge card to resolve
     * @param instanceId client instanceId for registry cache lookups (0 = skip cache)
     */
    fun resolveGrpId(
        card: Card,
        instanceId: Int = 0,
    ): Int = GrpIdResolver.resolve(card, cardRepository, instanceId, tokenRegistry, deckPrintings[card])

    // --- Composed components ---

    data class ProjectionFoldViewer(
        val input: leyline.game.mapping.StateProjectionCompiler.ViewerInput,
        val diff: GameStateMessage,
    )

    /** Test-only hook invoked once per ordered viewer fold immediately before commit. */
    @VisibleForTesting
    @Volatile
    var diffListener: (
        (
            prior: ProjectionState,
            viewers: List<ProjectionFoldViewer>,
        ) -> Unit
    )? = null

    // ── Reveal proxy lifecycle ──────────────────────────────────────────────
    // RevealedCard proxies exist during an active reveal-choose effect.
    // StateMapper drives RevealProxyTracker (allocate/lookup/drain) during
    // GSM assembly. After the choice resolves, proxy IDs move to
    // pendingProxyDeletions so the next diff emits RevealedCardDeleted +
    // diffDeletedInstanceIds.

    /** Explicit projection identity operation for frame-local resolvers. */
    internal fun projectionIdentityWorkspace(): ProjectionIdentityWorkspace =
        activeProjectionEditor.get()?.identities ?: ProjectionIdentityWorkspace(::getOrAllocInstanceId)

    private val pendingEarthbendResolutions = mutableListOf<EffectProjectionFacts.PendingEarthbendResolution>()
    private var nextEarthbendResolutionVersion = 1L

    /** Cached token grpId per instanceId — stable across diff ticks. */
    val tokenRegistry =
        TokenIdentityRegistry(
            read = { iid -> activeProjectionEditor.get()?.tokenGrpIds?.get(iid) ?: projectionStateSnapshot().tokenGrpIds[iid] },
            write = { iid, grpId ->
                val editor = activeProjectionEditor.get()
                if (editor != null) {
                    editor.tokenGrpIds.putIfAbsent(iid, grpId)
                } else {
                    updateProjection { it.tokenGrpIds.putIfAbsent(iid, grpId) }
                }
            },
            remove = { iid ->
                val editor = activeProjectionEditor.get()
                if (editor != null) {
                    editor.tokenGrpIds.remove(iid)
                } else {
                    updateProjection { it.tokenGrpIds.remove(iid) }
                }
            },
            clearAll = {
                activeProjectionEditor.get()?.tokenGrpIds?.clear()
                    ?: updateProjection { it.tokenGrpIds.clear() }
            },
        )

    fun activeDecayedCleanupSources(): Set<ForgeCardId> = projectionStateSnapshot().annotations.decayedCleanupSources

    internal fun annotationProjectionStateSnapshot(): AnnotationProjectionState = projectionStateSnapshot().annotations

    internal fun emblemLineage(cardId: ForgeCardId): EmblemSnapshot? =
        activeProjectionEditor.get()?.emblemLineage?.get(cardId) ?: projectionStateSnapshot().emblemLineage[cardId]

    /** The emblem already published for a rules emblem's fixed source, with the Forge card it was first seen as. */
    internal fun emblemLineageOf(sourceGrpId: Int): Map.Entry<ForgeCardId, EmblemSnapshot>? =
        (activeProjectionEditor.get()?.emblemLineage ?: projectionStateSnapshot().emblemLineage)
            .entries
            .firstOrNull { it.value.sourceGrpId == sourceGrpId }

    internal fun recordEmblemLineage(
        cardId: ForgeCardId,
        emblem: EmblemSnapshot,
    ) {
        editActiveOrCommitted { it.emblemLineage.putIfAbsent(cardId, emblem) }
    }

    internal fun tokenParentInstanceId(cardId: ForgeCardId): Int? =
        activeProjectionEditor.get()?.tokenParentInstanceIds?.get(cardId) ?: projectionStateSnapshot().tokenParentInstanceIds[cardId]

    /** Records callback data; synthetic ids and lifecycle changes belong to projection compilation. */
    fun recordEarthbendResolution(
        sourceCardId: ForgeCardId,
        sourceAbilityGrpId: Int,
        abilityForgeId: Int,
        targetCardIds: List<ForgeCardId>,
    ) {
        pendingEarthbendResolutions +=
            EffectProjectionFacts.PendingEarthbendResolution(
                version = nextEarthbendResolutionVersion++,
                sourceCardId = sourceCardId,
                sourceAbilityGrpId = sourceAbilityGrpId,
                abilityForgeId = abilityForgeId,
                targetCardIds = targetCardIds.toList(),
            )
    }

    /** Snapshot pending target specs from all seat prompt bridges without consuming them. */
    fun snapshotPendingTargetSpecs(): List<TargetSpecFact> =
        promptBridges.toSortedMap().flatMap { (seatId, prompt) ->
            prompt.snapshotPendingTargetSpecEntries().map { entry ->
                TargetSpecFact(
                    PromptFactKey(SeatId(seatId), entry.version),
                    entry.spec.let { spec ->
                        TargetSpec(
                            spec.spellForgeCardId,
                            spec.spellName,
                            spec.index,
                            spec.affectorInstanceIdAtRecord,
                            spec.affectees.toList(),
                            spec.isStackAbility,
                            spec.promptId,
                            spec.abilityIdentity,
                            spec.forgeAbilityId,
                        )
                    },
                )
            }
        }

    /** Materialize the prompt data projection needs for one immutable frame input. */
    fun materializePromptProjectionFacts(): PromptProjectionFacts {
        val choiceResults = mutableListOf<PromptProjectionFacts.ChoiceResultFact>()
        val reveals = mutableListOf<PromptProjectionFacts.RevealFact>()
        val convokePayments = mutableListOf<PromptProjectionFacts.ConvokePaymentsFact>()
        val collectEvidenceCosts = mutableListOf<PromptProjectionFacts.CollectEvidenceFact>()
        for ((seatValue, prompt) in promptBridges.toSortedMap()) {
            val seatId = SeatId(seatValue)
            choiceResults +=
                prompt.journal.snapshotChoiceResults().map { entry ->
                    PromptProjectionFacts.ChoiceResultFact(
                        PromptFactKey(seatId, entry.version),
                        entry.result.let {
                            ChoiceResult(
                                it.sourceForgeCardId,
                                it.chooserSeatId,
                                it.choiceValue,
                                it.choiceDomain,
                                it.sentiment,
                                it.numberDomain,
                                it.options,
                            )
                        },
                    )
                }
            prompt.journal.activeRevealEntry()?.let { entry ->
                reveals +=
                    PromptProjectionFacts.RevealFact(
                        PromptFactKey(seatId, entry.version),
                        RevealStarted(entry.reveal.allHandCardIds.toList(), entry.reveal.ownerSeatId, entry.reveal.lookOnly),
                        cutCoordinator.allPromptRuntimes().any { it.hasRevealProjectionPrompt() },
                    )
            }
            convokePayments +=
                prompt.journal.activeConvokePaymentEntries().map { entry ->
                    PromptProjectionFacts.ConvokePaymentsFact(
                        PromptFactKey(seatId, entry.version),
                        entry.sourceForgeCardId,
                        entry.payments.map {
                            ConvokePayment(it.paymentForgeCardId, it.color, it.substitutionGrpId, it.paymentAbilityGrpId)
                        },
                    )
                }
            prompt.journal.activeCollectEvidenceEntry()?.let { entry ->
                collectEvidenceCosts +=
                    PromptProjectionFacts.CollectEvidenceFact(
                        PromptFactKey(seatId, entry.version),
                        CollectEvidenceCost(entry.context.sourceForgeCardId, entry.context.threshold),
                    )
            }
        }
        return PromptProjectionFacts(
            choiceResults = choiceResults.toList(),
            reveals = reveals.toList(),
            convokePayments = convokePayments.toList(),
            collectEvidenceCosts = collectEvidenceCosts.toList(),
            targetSpecs = snapshotPendingTargetSpecs().toList(),
        )
    }

    /** Consume only the observed pending target records represented in an applied frame. */
    fun consumePendingTargetSpecs(keys: List<PromptFactKey>) {
        keys.groupBy({ it.seatId }, { it.version }).forEach { (seatId, versions) ->
            val entries = promptBridge(seatId).snapshotPendingTargetSpecEntries().filter { it.version in versions }
            promptBridge(seatId).consumePendingTargetSpecEntries(entries)
        }
    }

    private fun consumePromptFacts(consumption: PromptFactConsumption) {
        consumption.choiceResults.groupBy { it.seatId }.forEach { (seatId, keys) ->
            val versions = keys.mapTo(hashSetOf()) { it.version }
            promptBridge(seatId).journal.consumeChoiceResults(
                promptBridge(seatId).journal.snapshotChoiceResults().filter { it.version in versions },
            )
        }
        consumption.staleReveals.forEach { key ->
            promptBridge(key.seatId).journal.activeRevealEntry()?.takeIf { it.version == key.version }?.let {
                promptBridge(key.seatId).journal.clearActiveReveal(it)
            }
        }
        consumption.convokePayments.forEach { key ->
            promptBridge(key.seatId).journal.activeConvokePaymentEntries().firstOrNull { it.version == key.version }?.let {
                promptBridge(key.seatId).journal.clearConvokePayments(it)
            }
        }
        consumption.collectEvidenceCosts.forEach { key ->
            promptBridge(key.seatId).journal.activeCollectEvidenceEntry()?.takeIf { it.version == key.version }?.let {
                promptBridge(key.seatId).journal.clearCollectEvidenceCost(it)
            }
        }
        consumePendingTargetSpecs(consumption.targetSpecs)
    }

    override fun nextAnnotationId(): Int =
        editActiveOrCommitted { editor ->
            val id = editor.persistentAnnotations.nextAnnotationId
            editor.persistentAnnotations = editor.persistentAnnotations.copy(nextAnnotationId = id + 1)
            id
        }

    override fun nextPersistentAnnotationId(): Int =
        editActiveOrCommitted { editor ->
            val id = editor.persistentAnnotations.nextPersistentId
            editor.persistentAnnotations = editor.persistentAnnotations.copy(nextPersistentId = id + 1)
            id
        }

    private fun nextCounterIdentity(): Int =
        editActiveOrCommitted { editor ->
            val id = editor.persistentAnnotations.nextCounterIdentity
            editor.persistentAnnotations = editor.persistentAnnotations.copy(nextCounterIdentity = id + 1)
            id
        }

    private fun addPersistentAnnotation(annotation: wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo) {
        editActiveOrCommitted { editor ->
            editor.persistentAnnotations =
                editor.persistentAnnotations.copy(
                    activeAnnotations = editor.persistentAnnotations.activeAnnotations + (annotation.id to annotation),
                )
        }
    }

    private fun <T> editActiveOrCommitted(block: (ProjectionState.Editor) -> T): T {
        val editor = activeProjectionEditor.get() ?: return updateProjection(block)
        return block(editor)
    }

    // --- Interface implementations (IdMapping, PlayerLookup, ZoneTracking, etc.) ---

    override fun getOrAllocInstanceId(forgeCardId: ForgeCardId): InstanceId = getOrAllocInstanceId(key = forgeCardId)

    internal fun getOrAllocInstanceId(key: ProjectionKey): InstanceId {
        activeProjectionEditor.get()?.let { return it.identities.getOrAlloc(key) }
        return synchronized(projectionLock) {
            projectionState.identities.keyToInstanceId[key]
                ?: run {
                    val prior = projectionState
                    val editor = projectionState.editor()
                    val allocated = editor.identities.getOrAlloc(key)
                    val next = editor.freeze()
                    check(next.sequence == prior.sequence) { "Direct identity allocation cannot change logical sequence" }
                    projectionState = next
                    allocated
                }
        }
    }

    fun reserveInstanceId(): InstanceId =
        activeProjectionEditor.get()?.identities?.reserve()
            ?: updateProjection { it.identities.reserve() }

    fun bindInstanceId(
        forgeCardId: ForgeCardId,
        instanceId: InstanceId,
    ) {
        activeProjectionEditor.get()?.identities?.bind(forgeCardId, instanceId)
            ?: updateProjection { it.identities.bind(forgeCardId, instanceId) }
    }

    /** Gives [alias] the instance of [existing], unless it already has one of its own. */
    internal fun aliasInstanceId(
        existing: ForgeCardId,
        alias: ForgeCardId,
    ) {
        if (peekInstanceId(alias) == null) editActiveOrCommitted { it.identities.alias(existing, alias) }
    }

    fun peekInstanceId(forgeCardId: ForgeCardId): InstanceId? = peekProjectionId(forgeCardId)

    private fun peekProjectionId(key: ProjectionKey): InstanceId? =
        activeProjectionEditor.get()?.identities?.peek(key)
            ?: synchronized(projectionLock) { projectionState.identities.keyToInstanceId[key] }

    override fun reallocInstanceId(forgeCardId: ForgeCardId): InstanceIdRegistry.IdReallocation =
        activeProjectionEditor.get()?.identities?.realloc(forgeCardId)
            ?: updateProjection { it.identities.realloc(forgeCardId) }

    override fun getForgeCardId(instanceId: InstanceId): ForgeCardId? =
        activeProjectionEditor.get()?.identities?.getForgeCardId(instanceId)
            ?: synchronized(projectionLock) { projectionState.identities.instanceIdToKey[instanceId] as? ForgeCardId }

    /** Read-only card identity history, including retired instances. */
    fun getInstanceIdMap(): Map<InstanceId, ForgeCardId> =
        synchronized(projectionLock) {
            projectionState.identities.instanceIdToKey
                .mapNotNull { (iid, key) ->
                    (key as? ForgeCardId)?.let { iid to it }
                }.toMap()
        }

    internal fun projectionIdentities(): InstanceIdRegistry.State =
        activeProjectionEditor.get()?.identities?.freeze() ?: projectionStateSnapshot().identities

    @VisibleForTesting
    internal fun committedEffectProjection(): SyntheticEffectProjection = projectionStateSnapshot().effects

    fun resetInstanceIds(): List<InstanceId> =
        updateProjection { editor ->
            val old =
                editor.identities
                    .freeze()
                    .keyToInstanceId.values
                    .toList()
            val nextId = editor.identities.freeze().nextInstanceId
            editor.identities.replace(InstanceIdRegistry.initialState(nextId))
            old
        }

    /** Proto zone tracking — where the protocol last placed each instanceId. */
    fun getProtoZones(): Map<Int, Int> = activeProjectionEditor.get()?.protoZones?.toMap() ?: projectionStateSnapshot().protoZones

    override fun retireToLimbo(instanceId: InstanceId) {
        activeProjectionEditor.get()?.limboInstanceIds?.add(instanceId.value)
            ?: updateProjection { it.limboInstanceIds += instanceId.value }
        tokenRegistry.retire(instanceId.value)
    }

    override fun getLimboInstanceIds(): List<InstanceId> =
        (activeProjectionEditor.get()?.limboInstanceIds ?: projectionStateSnapshot().limboInstanceIds).map(::InstanceId)

    override fun recordZone(
        instanceId: InstanceId,
        zoneId: Int,
    ): Int? {
        val editor = activeProjectionEditor.get()
        if (editor != null) return editor.protoZones.put(instanceId.value, zoneId)
        return updateProjection { it.protoZones.put(instanceId.value, zoneId) }
    }

    override fun getPreviousZone(instanceId: InstanceId): Int? =
        activeProjectionEditor.get()?.protoZones?.get(instanceId.value)
            ?: projectionStateSnapshot().protoZones[instanceId.value]

    override fun closeFrame(): FrameEventLog = eventCollector?.closeFrame() ?: FrameEventLog.EMPTY

    /**
     * Close the event frame for one bundle build: collector events + every seat's reveal
     * records (promoted to [GameEvent.CardsRevealed]). Caller passes the returned log to
     * [leyline.game.mapping.StateProjectionCompiler].
     *
     * One frame is projected for every viewer, and Forge tells each player's controller of a
     * reveal on its own, so the frame needs all of those records to name each viewer.
     */
    fun closeBundleFrame(): FrameEventLog {
        val frame = closeFrame()
        val events = frame.events.toMutableList()
        for (reveal in drainReveals()) {
            events.add(
                GameEvent.CardsRevealed(
                    reveal.forgeCardIds,
                    reveal.ownerSeatId,
                    reveal.viewerSeatId,
                    reveal.sourceZone,
                    reveal.sourceCardId,
                    reveal.lookOnly,
                ),
            )
        }
        return FrameEventLog(events, frame.zoneMoves)
    }

    /** True if the open frame has accumulated events not yet closed into a GSM. */
    fun hasPendingEvents(): Boolean = eventCollector?.hasEvents() ?: false

    companion object {
        private val PT_BOOST_KEYWORDS = listOf(KeywordAbilityIds.PROWESS, KeywordAbilityIds.ENLIST)

        /** Fallback grpId for cards not in client DB (renders face-down). */
        const val FALLBACK_GRPID = 0

        /** Synthetic identity range for engine-level pending trigger records. */
        const val PENDING_TRIGGER_HOLDER_FORGE_OFFSET = 91_000_000

        /** Separate range for recurring-effect holders whose card ids may overlap trigger ids. */
        const val PARADIGM_TRIGGER_HOLDER_FORGE_OFFSET = 92_000_000

        /** Default deck when no decklist is provided (tests, puzzles without decks). */
        private const val FALLBACK_DECK = """
20 Llanowar Elves
4 Elvish Mystic
4 Giant Growth
32 Forest
"""

        private const val DEFAULT_PRIORITY_WAIT_MS = 15_000L

        /** Poll interval for mulligan ready check (no signal available for mulligan). */
        private const val POLL_INTERVAL_MS = 5L
    }

    /**
     * How long [awaitPriority] waits for the engine to reach a priority stop.
     * Production default: 15s. Tests should use ~2s since the engine responds
     * in <100ms and the extra headroom only delays timeout-based test failures.
     */
    var priorityWaitMs: Long = DEFAULT_PRIORITY_WAIT_MS

    /**
     * Wrap an existing [Game] without starting the engine loop thread.
     *
     * The game should already be at the desired phase (via `devModeSet`).
     * Cards should already be in zones (via `Zone.add`). This method wires
     * the components needed for proto output — [GameEventCollector] for
     * annotations, [InstanceIdRegistry] for card IDs — and registers the
     * bridged player controller so engine callbacks (cost calculation,
     * choice answers) behave as in a started game.
     *
     * No threads, no game loop — fully synchronous. Forge events fire
     * inline when you call `game.action.*` methods.
     *
     * Use in conformance tests where you need [leyline.game.mapping.StateMapper] + [leyline.game.bundle.BundleBuilder]
     * but don't need the game loop or player interaction.
     */
    fun wrapGame(g: Game) {
        deckPrintings.clear()
        game = g
        applyAiTimeout(g)
        populateSeatMap(g)
        // Register the bridged controller exactly as the started-game paths
        // do — a wrapped game whose cost calculations reach the default
        // controller would block on desktop input machinery.
        registerControllers(g)
        val collector = GameEventCollector(this)
        eventCollector = collector
        g.subscribeToEvents(collector)
        registerContinuousEffectCapture(g)
    }

    private fun applyAiTimeout(g: Game) {
        engineSettings.aiTimeoutSeconds?.let { g.AI_TIMEOUT = it }
    }

    /**
     * Installs this match's own random stream on the starting thread. Forge keeps one stream per
     * thread and the engine thread inherits the starting thread's stream object, so an unseeded
     * match also needs a fresh stream: otherwise it shares the one an earlier match on this thread
     * left behind, and each game's draws (and undo's draw count) shift the other's.
     */
    private fun seedRandom(seed: Long?) {
        matchSeed = seed
        if (seed != null) {
            log.info("GameBridge: using deterministic seed={}", seed)
            MyRandom.setRandom(Random(seed))
        } else {
            log.info("GameBridge: using random seed")
            MyRandom.setRandom(SecureRandom())
        }
    }

    /** Gives every seat its controller: people answer through their seat's bridges, the rest are Forge's AI. */
    private fun registerControllers(g: Game) {
        if (g.players.all { it.lobbyPlayer is LobbyPlayerAi }) return
        // A solo game leaves the first player to Forge; at a shared table the die roll decides it.
        val startingPlayer = if (sharedTable) ({ checkNotNull(getPlayer(SeatId(dieRollWinner))) }) else null
        people.forEach { registerPerson(g, it, startingPlayer) }
        for (aiPlayer in g.players.filter { it.lobbyPlayer is LobbyPlayerAi }) {
            aiPlayer.dangerouslySetController(
                RevealTrackingAiController(
                    g,
                    aiPlayer,
                    promptBridge(seating.humanSeat),
                    seating.seatOf(aiPlayer),
                    seating,
                    onCardCopyCreated = ::publishCardCopyCreated,
                    startingPlayer = startingPlayer,
                ),
            )
        }
    }

    private fun registerPerson(
        g: Game,
        seat: SeatId,
        startingPlayer: (() -> Player)?,
    ) {
        val player = checkNotNull(getPlayer(seat))
        val policy =
            if (seat == seating.humanSeat) priorityPolicy else seatPriorityPolicies.getOrPut(seat) { PriorityPolicyRuntime(matchId) }
        policy.installPhaseStops(
            player.id,
            g.players
                .filter { it != player }
                .map { it.id }
                .toSet(),
        )
        val controller =
            BridgedPlayerController(
                game = g,
                player = player,
                lobbyPlayer = player.lobbyPlayer,
                bridge = promptBridge(seat),
                seating = seating,
                actionBridge = actionBridge(seat),
                mulliganBridge = mulliganBridge(seat),
                priorityPolicy = policy,
                runtimeHorizonMode = runtimeHorizonMode,
                interactionRuntime = if (sharedTable) cutCoordinator.promptRuntimes(seat).blocking else cutCoordinator,
                startingPlayer = startingPlayer,
                concedeLeavers = ::concedeLeavers,
                onCompanionToHand = { eventCollector?.recordCompanionToHand(it) },
                affordabilityDiagnostics = affordabilityDiagnostics,
                onManaPaymentFailed = { cutCoordinator.publishUnpayableCost(seat) },
            )
        if (seat == seating.humanSeat) humanController = controller
        player.dangerouslySetController(controller)
        if (!sharedTable) return
        promptBridge(seat).runtimeBindings = cutCoordinator.promptRuntimes(seat).bindings(seat)
        mulliganBridge(seat).onPrompt = { prompt ->
            playersReady.await()
            cutCoordinator.lifecycle.publishHumanMulliganPrompt(seat, prompt)
        }
    }

    /**
     * Initialize card DB, create game, start engine loop, wait for mulligan.
     * Blocks caller until engine has dealt hands and is waiting for keep/mull.
     *
     * @param seed if non-null, seeds the RNG for deterministic shuffles (tests/replays)
     * @param deckList1 decklist text for seat 1 (human). Falls back to [deckList] or built-in fallback.
     * @param deckList2 decklist text for seat 2 (AI). Falls back to [deckList1].
     * @param deckList single-deck shorthand — applies to both seats when deckList1/deckList2 omitted.
     */
    fun start(
        seed: Long? = null,
        deckList: String? = null,
        deckList1: String? = null,
        deckList2: String? = null,
        variant: String? = null,
    ) {
        val seat1Str = (deckList1 ?: deckList ?: FALLBACK_DECK).trimIndent()
        val seat2Str = (deckList2 ?: deckList ?: seat1Str).trimIndent()
        start(
            seed = seed,
            deck1 = DeckSource.ForgeText(seat1Str),
            deck2 = DeckSource.ForgeText(seat2Str),
            variant = variant,
        )
    }

    /**
     * Initialize card DB, realize both decks through [leyline.bridge.bootstrap.DeckLoader], create game, start
     * engine loop, wait for mulligan. Blocks caller until engine has dealt hands and is
     * waiting for keep/mull.
     *
     * Card database initialization runs before deck realization: [DeckSource.ForgeText]
     * resolves card names against the Forge card database via
     * [forge.deck.DeckRecognizer], which requires it to already be loaded.
     *
     * @param seed if non-null, seeds the RNG for deterministic shuffles (tests/replays)
     * @param deck1 seat 1 (human) deck source.
     * @param deck2 seat 2 (AI) deck source.
     */
    fun start(
        seed: Long? = null,
        deck1: DeckSource,
        deck2: DeckSource,
        variant: String? = null,
    ) = start(seed, listOf(deck1, deck2), variant)

    /**
     * Starts one rules engine for a table with one deck per seat. The seats in [people] answer for
     * themselves and the rest are Forge's AI.
     *
     * With one person this returns at their first decision. With more it returns once somebody's opening
     * hand is ready; nobody is asked until every person has their first view ([releaseHumanStartup]).
     */
    fun start(
        seed: Long?,
        decks: List<DeckSource>,
        variant: String?,
        people: Set<SeatId> = setOf(SeatId(1)),
    ) {
        requireTable(decks, variant)
        require(SeatId(1) in people && people.all { it.value in 1..decks.size }) { "People $people do not fit ${decks.size} seats" }
        ForgeCatalog.awaitLoaded()
        seedRandom(seed)
        if (people.size > 1) {
            namedPeople = people
            people.forEach(::configureInteractiveSeat)
        }
        val g = ForgeGames.createDeckGame(deckPrintings.load(decks, cardRepository), variant, people)
        game = g
        applyAiTimeout(g)

        populateSeatMap(g)
        registerControllers(g)

        val viewers = people.mapTo(mutableListOf()) { ProjectionViewer(it, ProjectionViewerRole.Player) }
        if (!sharedTable && decks.size == 2) viewers.add(ProjectionViewer(seating.familiarSeat, ProjectionViewerRole.Observer))
        cutCoordinator.registerViewers(viewers)
        // One collector and playback journal own the shared Forge event stream.
        registerPlaybackPipeline(g, seating.humanSeat, captureLocalActions = false)
        log.info("GameBridge: registered playback pipeline for seat 1")

        val loop =
            GameLoopController(
                g,
                actionBridges = actionBridges.values.toList(),
                promptBridges = promptBridges.values.toList(),
                mulliganBridges = mulliganBridges.values.toList(),
                prioritySignal = prioritySignal,
                onCrash = onLoopCrash,
            )
        loopController = loop
        loop.start()
        loop.awaitStarted()

        if (sharedTable) {
            awaitAnyMulliganPrompt(loop)
        } else if (engineSettings.skipMulligan) {
            log.info("GameBridge: skipMulligan — engine auto-kept, waiting for priority")
            awaitPriority()
            log.info("GameBridge: engine reached priority after auto-keep")
        } else {
            log.info("GameBridge: game loop started, waiting for mulligan")
            awaitMulliganReady()
            log.info("GameBridge: engine reached mulligan, hand ready")
        }
    }

    private fun requireTable(
        decks: List<DeckSource>,
        variant: String?,
    ) = require(
        decks.size in 2..4 && (decks.size == 2 || variant?.lowercase() in setOf("commander", TEAM_COMMANDER, ARCHENEMY_COMMANDER)),
    ) {
        "A match seats two players, or up to four in Commander"
    }

    private fun awaitAnyMulliganPrompt(loop: GameLoopController) {
        val deadline = System.currentTimeMillis() + engineSettings.mulliganWaitMs
        while (people.none { mulliganBridge(it).pendingPrompt() != null }) {
            loop.throwIfFailed()
            check(System.currentTimeMillis() < deadline) { "The game did not reach its first mulligan" }
            Thread.sleep(POLL_INTERVAL_MS)
        }
    }

    /**
     * Initialize a native Forge AI-vs-AI game for spectator mode.
     *
     * No bridged [PlayerController] is installed; both seats keep Forge's AI
     * controllers. [beforeStart] is as in the [DeckSource] overload.
     */
    fun startAiVsAi(
        seed: Long? = null,
        deckList: String? = null,
        deckList1: String? = null,
        deckList2: String? = null,
        variant: String? = null,
        beforeStart: Runnable? = null,
    ) {
        val seat1Str = (deckList1 ?: deckList ?: FALLBACK_DECK).trimIndent()
        val seat2Str = (deckList2 ?: deckList ?: seat1Str).trimIndent()
        startAiVsAi(
            seed = seed,
            decks = listOf(DeckSource.ForgeText(seat1Str), DeckSource.ForgeText(seat2Str)),
            variant = variant,
            beforeStart = beforeStart,
        )
    }

    /**
     * Initialize a native Forge game that only the AI plays, for spectator mode, with one deck per
     * seat. [leyline.bridge.bootstrap.DeckLoader] realizes them before Forge card-lookup-dependent construction runs.
     *
     * No bridged [PlayerController] is installed; every seat keeps Forge's AI
     * controller. [beforeStart] runs on the game thread before Forge starts the
     * game (before any shuffle or draw), giving an observer a fixed point to emit
     * its initial GSM. Forge's start-game hook is deliberately not offered: passing
     * one makes Forge give priority during the first untap, which changes play.
     */
    fun startAiVsAi(
        seed: Long? = null,
        decks: List<DeckSource>,
        variant: String? = null,
        beforeStart: Runnable? = null,
    ) {
        requireTable(decks, variant)
        namedPeople = emptySet()
        log.info("GameBridge: initializing AI-vs-AI spectator game")
        ForgeCatalog.awaitLoaded()
        seedRandom(seed)
        val g = ForgeGames.createDeckGame(deckPrintings.load(decks, cardRepository), variant, people)
        game = g
        applyAiTimeout(g)
        populateSeatMap(g)

        g.players.forEachIndexed { index, player ->
            player.dangerouslySetController(
                RevealTrackingAiController(
                    g,
                    player,
                    promptBridge(SeatId(1)),
                    SeatId(index + 1),
                    seating,
                    onCardCopyCreated = ::publishCardCopyCreated,
                ),
            )
        }

        // A duel keeps the second channel a Familiar joins; a larger table is watched from seat 1 alone.
        val watched = if (decks.size == 2) listOf(SeatId(1), SeatId(2)) else listOf(SeatId(1))
        cutCoordinator.registerViewers(watched.map { ProjectionViewer(it, ProjectionViewerRole.SeatObserver) })
        registerPlaybackPipeline(g, SeatId(1), captureLocalActions = true)
        log.info("GameBridge: registered spectator playback pipeline")

        val loop = GameLoopController(g, prioritySignal = prioritySignal, onCrash = onLoopCrash)
        loopController = loop
        loop.start(beforeStart = beforeStart)

        loop.awaitStarted()
    }

    /** Get the current hand for a seat as client grpIds. */
    fun getHandGrpIds(seatId: SeatId): List<Int> {
        val player = getPlayer(seatId) ?: return emptyList()
        return player.getZone(ZoneType.Hand).cards.map { card ->
            DevCheck.requireOrNull(cardRepository.findGrpIdByName(card.name)) { "hand grpId miss: '${card.name}'" }
                ?: FALLBACK_GRPID
        }
    }

    /** Full deck as client grpIds (for initial bundle deck message). */
    fun getDeckGrpIds(seatId: SeatId): List<Int> {
        val player = getPlayer(seatId) ?: return emptyList()
        // Combine library + hand + any other zones to reconstruct full deck
        val allCards = mutableListOf<Card>()
        for (zone in listOf(ZoneType.Library, ZoneType.Hand)) {
            player.getZone(zone).cards.forEach { allCards.add(it) }
        }
        return allCards.map {
            deckPrintings[it] ?: DevCheck.requireOrNull(cardRepository.findGrpIdByName(it.name)) { "deck grpId miss: '${it.name}'" }
                ?: FALLBACK_GRPID
        }
    }

    /** Commander grpIds for the initial handshake deck message. */
    fun getCommanderGrpIds(seatId: SeatId): List<Int> {
        val seatFirst = listOfNotNull(getPlayer(seatId))
        val remaining = players.values.filterNot { it === seatFirst.firstOrNull() }
        return (seatFirst + remaining).flatMap { player -> player.commanders }.map { card ->
            deckPrintings[card]
                ?: DevCheck.requireOrNull(cardRepository.findGrpIdByName(card.name)) { "commander grpId miss: '${card.name}'" }
                ?: FALLBACK_GRPID
        }
    }

    override fun getGame(): Game? = game

    override fun getPlayer(seatId: SeatId): Player? = players[seatId.value]

    /** Resolve an engine player to its protocol seat for this match. */
    fun seatOf(player: Player?): SeatId? {
        if (player == null) return null
        return players.entries.firstOrNull { (_, candidate) -> candidate === player || candidate.id == player.id }?.let { SeatId(it.key) }
    }

    /** Resolve a Forge player view to its protocol seat for this match. */
    fun seatOf(player: PlayerView?): SeatId? {
        if (player == null) return null
        return players.entries.firstOrNull { (_, candidate) -> candidate.id == player.id }?.let { SeatId(it.key) }
    }

    internal fun attachmentTarget(entity: GameEntityView?): AttachmentTarget? =
        when (entity) {
            is CardView -> AttachmentTarget.Permanent(ForgeCardId(entity.id))
            is PlayerView -> seatOf(entity)?.let(AttachmentTarget::Player)
            else -> null
        }

    /**
     * Look up or lazily build the [AbilityRegistry] for a Forge card.
     *
     * Pre-populated for puzzle cards via [registerPuzzleCards]. For all other
     * game types (constructed, tokens, zone transfers), built on first access
     * from the live [card] + [cardData]. Rebuilt when Forge has regenerated the
     * card's spell ability instances, which invalidates definition-id rows.
     * For an emblem [cardData] is ignored: its rows come from [EmblemSnapshot.abilityData], which reads the card
     * that made it, or the fixed catalog for the Ring and the Monarch.
     */
    fun abilityRegistryFor(
        card: Card,
        cardData: CardData?,
    ): AbilityRegistry? = abilityIdentities.registryFor(card, if (isEmblem(card)) abilityCardData(card) else cardData)

    @VisibleForTesting
    internal fun cachedAbilityRegistryCardIds(): Set<ForgeCardId> = abilityIdentities.cachedRegistryCardIds()

    @VisibleForTesting
    internal fun grantedAbilityIdentityCardIds(): Set<ForgeCardId> = abilityIdentities.grantedAbilityIdentityCardIds()

    @VisibleForTesting
    internal fun clearAbilityRegistryCacheForTesting() = abilityIdentities.clearRegistries()

    fun resolveAbilityIdentity(
        card: Card,
        ability: SpellAbility,
    ): ResolvedAbilityIdentity? = abilityIdentities.lookup(card, ability).valueOrNull()

    internal fun openingHandAbilityGrpId(cardName: String): Int? {
        val grpId = cardRepository.findGrpIdByName(cardName) ?: return null
        val cardData = cardRepository.findByGrpId(grpId) ?: return null
        if (cardData.abilityCategories.size != cardData.abilityIds.size) return null
        return cardData.abilityIds
            .zip(cardData.abilityCategories)
            .singleOrNull { (_, category) -> category == OPENING_HAND_ABILITY_CATEGORY }
            ?.first
            ?.first
    }

    private fun resolvePromptAbilityIdentity(
        card: Card,
        ability: SpellAbility,
    ): ResolvedAbilityIdentity? = abilityIdentities.lookupPrompt(card, ability).valueOrNull()

    fun resolveAbilityIdentity(
        card: Card,
        definition: AbilityDefinitionRef,
    ): ResolvedAbilityIdentity? = abilityIdentities.lookup(card, definition).valueOrNull()

    private fun abilityCardData(card: Card): CardData? =
        if (isEmblem(card)) {
            EmblemSnapshot.abilityData(card, this)
        } else {
            cardRepository.findByGrpId(resolveGrpId(card))
        }

    private fun isEmblem(card: Card): Boolean = card.isEmblem || EmblemSnapshot.isRulesEmblem(card)

    /** Evict cached AbilityRegistry for a card (e.g. after DFC transform). */
    fun evictAbilityRegistry(forgeCardId: Int) = abilityIdentities.evictRegistry(forgeCardId)

    /** Shell-side cache invalidation for normalized state-frame facts. */
    fun invalidateAbilityRegistries(events: List<GameEvent>) {
        events.filterIsInstance<GameEvent.CardTransformed>().forEach { evictAbilityRegistry(it.cardId.value) }
        events.filterIsInstance<GameEvent.ZoneChanged>().forEach {
            evictAbilityRegistry(it.cardId.value)
            if (it.from != it.to) abilityIdentities.retireGrantedAbilityIds(it.cardId.value)
        }
    }

    /** Build identities that may execute before the next client action projection. */
    internal fun prewarmAbilityRegistries(snapshot: GsmSnapshot) {
        val immediateActionSources =
            (listOf(ZoneIds.BATTLEFIELD) + ZoneIds.hands)
                .flatMap { snapshot.zones[it]?.contents.orEmpty() }
                .toSet()
        // Snapshot and exhaustion may probe Forge abilities. Do not share this
        // batch with those stages; registry construction reads definitions only.
        val cards = findCardsForRegistryPrewarm(immediateActionSources)
        for (forgeCardId in immediateActionSources) {
            val bound = snapshot.boundCards[forgeCardId] ?: continue
            val card = cards[forgeCardId] ?: continue
            abilityRegistryFor(card, bound.data)
        }
    }

    /**
     * Seat role mapping for this match — human vs Familiar.
     * Populated by [populateSeatMap] at game-start.
     */
    lateinit var seating: Seating
        private set

    /** Populate seat map by registration order (seat 1 = first, seat 2 = second). */
    private fun populateSeatMap(g: Game) {
        g.players.forEachIndexed { index, player -> players[index + 1] = player }
        val humanIdx = g.players.indexOfFirst { it.lobbyPlayer !is LobbyPlayerAi }.takeIf { it >= 0 } ?: 0
        val humanSeat = SeatId(humanIdx + 1)
        seating =
            Seating(
                humanSeat = humanSeat,
                familiarSeat =
                    SeatId(
                        if (humanSeat.value ==
                            1
                        ) {
                            2
                        } else {
                            1
                        },
                    ),
                playerSeats = players.map { (seat, player) -> player.id to SeatId(seat) }.toMap(),
                sharedTeams =
                    if (g.rules.hasSharedTeamTurns()) {
                        players.map { (seat, player) -> SeatId(seat) to player.team }.toMap()
                    } else {
                        emptyMap()
                    },
            )
        log.info("GameBridge: seating resolved human={} familiar={}", seating.humanSeat.value, seating.familiarSeat.value)
    }

    private fun isCommanderGame(game: Game): Boolean =
        listOf(GameType.Commander, GameType.Brawl, GameType.Oathbreaker)
            .any { game.rules.gameType == it || game.rules.hasAppliedVariant(it) }

    /**
     * Block until the engine reaches a priority stop (via [GameActionBridge]).
     * After keep, the engine auto-advances through Beginning → Main1.
     */
    override fun awaitPriority() {
        awaitPriorityWithTimeout(priorityWaitMs)
    }

    /** Wait specifically for this seat's next executable priority window. */
    fun awaitActionPriority(seatId: SeatId): Boolean {
        val deadline = System.currentTimeMillis() + priorityWaitMs
        val actionBridge = seat(seatId).action
        while (true) {
            loopController?.throwIfFailed()
            if (actionBridge.getPending() != null) return true
            val g = game
            if (g == null || g.isGameOver || cutCoordinator.committedGameOverOutcome() != null) return false
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) return false
            prioritySignal.awaitSignal(remaining)
        }
    }

    /** Wait for this seat's next committed action or routed interaction horizon. */
    fun awaitSeatHorizonWithTimeout(
        seatId: SeatId,
        timeoutMs: Long,
        ignoredActionId: String? = null,
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        val actionBridge = seat(seatId).action
        while (true) {
            loopController?.throwIfFailed()
            if (stopped) return false
            val g = game
            if (g?.isGameOver == true || cutCoordinator.committedGameOverOutcome() != null) return false
            val pending = actionBridge.getPending()
            if (sharedTable && cutCoordinator.hasCommittedBatches(seatId)) return true
            if ((pending != null && pending.actionId != ignoredActionId) || hasPendingNonActionInteraction()) return true
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) return false
            prioritySignal.awaitSignal(remaining)
        }
    }

    /**
     * Block until the engine reaches a priority stop, an interactive prompt
     * is pending, or the game ends.
     *
     * Uses [PrioritySignal] (generation broadcast) instead of polling — both
     * [GameActionBridge] and [InteractivePromptBridge] signal when they post
     * a pending item, so we wake up immediately with no 50ms poll latency.
     *
     * The prompt check is needed because targeted spells (e.g. Giant Growth)
     * block the engine thread in [InteractivePromptBridge.requestChoice] before
     * the next action-bridge priority stop is reached. Without this, casting a
     * targeted spell would appear to time out.
     *
     * Migrated action and blocking-interaction signals are emitted only after
     * their coordinator-owned output is committed. Routed prompt bridges keep
     * their own publication contract.
     *
     * @param timeoutMs max wait time (use longer values for AI turns)
     * @return true if priority was reached, false if timed out, game over, or the bridge shut down
     */
    override fun awaitPriorityWithTimeout(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            loopController?.throwIfFailed()
            if (stopped) {
                log.info("GameBridge: bridge shut down while waiting for priority")
                return false
            }
            // Check conditions first (handles already-pending case)
            val g = game
            if (g?.isGameOver == true || cutCoordinator.committedGameOverOutcome() != null) {
                log.info("GameBridge: game over detected while waiting for priority")
                return false
            }
            if (hasPendingInteraction()) {
                return true
            }

            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) {
                log.warn("GameBridge: timed out waiting for priority ({}ms)", timeoutMs)
                return false
            }

            // Wait for signal from either bridge (or timeout)
            prioritySignal.awaitSignal(remaining)
        }
    }

    private fun hasPendingInteraction(): Boolean =
        actionBridges.values.any { it.getPending() != null } ||
            hasPendingNonActionInteraction()

    fun hasPendingNonActionInteraction(): Boolean = cutCoordinator.allPromptRuntimes().any { it.hasPendingInteraction() }

    /** Submit keep only to a seat with an interactive controller. */
    fun submitKeep(seatId: SeatId): Boolean {
        log.info("GameBridge: seat {} keeps hand", seatId.value)
        if (!isInteractiveSeat(seatId)) return false
        val accepted = mulliganBridge(seatId).submitKeep()
        if (!accepted) log.debug("ignored stale keep for seat {}", seatId.value)
        return accepted
    }

    /** Submit a mulligan, waiting for the redraw horizon in a solo game. */
    fun submitMull(seatId: SeatId): Boolean {
        log.info("GameBridge: seat {} mulligans", seatId.value)
        if (sharedTable) return mulliganBridge(seatId).submitMull()
        if (seatId == seating.humanSeat) {
            // Capture current prompt sequence BEFORE submitting —
            // avoids race where we see the stale WaitingKeep from the current round.
            val bridge = mulliganBridge(seatId)
            val seqBefore = bridge.promptSequence
            if (!bridge.submitMull()) {
                log.debug("ignored stale mulligan for seat {}", seatId.value)
                return false
            }
            awaitMulliganHandoff("redraw", afterSequence = seqBefore)
            return true
        }
        return false
    }

    /**
     * Block until the engine reaches the tuck phase after a kept mulligan.
     * The engine calls [MulliganBridge.awaitTuckDecision] on the game thread,
     * publishing a [MulliganPhase.WaitingTuck] prompt.
     */
    fun awaitTuckReady() = awaitMulliganHandoff("tuck", phase = MulliganPhase.WaitingTuck)

    // TODO: parameterize by seatId for paired-flow mulligan support

    /** How many cards the player must put on bottom (London mulligan). */
    fun getTuckCount(): Int = mulliganBridge(SeatId(1)).pendingPrompt()?.cardsToTuck ?: 0

    /** Get the current hand as Card objects for a seat. */
    fun getHandCards(seatId: SeatId): List<Card> {
        val player = getPlayer(seatId) ?: return emptyList()
        return player.getZone(ZoneType.Hand).cards.toList()
    }

    /** Submit tuck decision — cards to put on bottom of library. */
    fun submitTuck(
        seatId: SeatId,
        cards: List<Card>,
    ): Boolean {
        log.info("GameBridge: seat {} tucking {} cards", seatId.value, cards.size)
        return isInteractiveSeat(seatId) && mulliganBridge(seatId).submitTuck(cards)
    }

    /** True when this bridge is running a puzzle game. */
    val isPuzzle: Boolean
        get() = game?.rules?.gameType == GameType.Puzzle

    /**
     * Initialize card DB, create a puzzle game, apply puzzle state, finalize,
     * start the game loop from current state (no mulligan), and wait for priority.
     *
     * @param puzzle the parsed [Puzzle] object to apply
     * @param seed if non-null, seeds the RNG so RNG-dependent puzzle decisions
     *             are reproducible and independent of prior games in this JVM
     */
    fun startPuzzle(
        puzzle: Puzzle,
        controlledSeat: SeatId = SeatId(1),
        seed: Long? = null,
        aiControllerFactory: ((Game, Player) -> ForgePlayerController)? = null,
        beforeRuntimeStart: ((Game) -> Unit)? = null,
    ) = startPuzzle(
        puzzle,
        controlledSeat,
        seed,
        aiControllerFactory,
        beforeRuntimeStart,
        startRuntime = true,
    )

    /** Initialize a disposable puzzle snapshot without launching an autonomous game loop. */
    internal fun startStaticPuzzle(
        puzzle: Puzzle,
        controlledSeat: SeatId,
        beforeRuntimeStart: (Game) -> Unit,
    ) = startPuzzle(
        puzzle,
        controlledSeat,
        seed = null,
        aiControllerFactory = null,
        beforeRuntimeStart,
        startRuntime = false,
    )

    private fun startPuzzle(
        puzzle: Puzzle,
        controlledSeat: SeatId,
        seed: Long?,
        aiControllerFactory: ((Game, Player) -> ForgePlayerController)?,
        beforeRuntimeStart: ((Game) -> Unit)?,
        startRuntime: Boolean,
    ) {
        deckPrintings.clear()
        log.info("GameBridge: starting puzzle mode")
        ForgeCatalog.awaitLoaded()

        seedRandom(seed)
        configureInteractiveSeat(controlledSeat)

        val playerCount = (puzzle as? leyline.game.generator.PuzzleSource.TablePuzzle)?.playerCount ?: 2
        val g = ForgeGames.createPuzzleGame(controlledSeat, playerCount)
        game = g
        applyAiTimeout(g)
        populateSeatMap(g)
        check(seating.humanSeat == controlledSeat) {
            "Puzzle controlled seat ${controlledSeat.value} resolved as human seat ${seating.humanSeat.value}"
        }

        // Apply puzzle state via reflection (applyGameOnThread is protected).
        // Install temp PlayerControllers with autoKeep + zero-timeout bridges
        // to handle any SBAs/triggers during setup (forge-web pattern).
        applyPuzzleSafely(puzzle, g)

        // Auto-detect commander presence → apply Brawl variant for commander tax,
        // zone-return rules, and correct starting life. Must happen after puzzle
        // state is applied (commanders are placed by GameState.applyToGame).
        val hasCommander = g.players.any { it.commanders.isNotEmpty() }
        if (hasCommander) {
            g.rules.addAppliedVariant(if (playerCount == 2) GameType.Brawl else GameType.Commander)
        }

        // Finalize: set age=Play, position at MAIN1 turn 1
        ForgeGames.finalizeForPuzzle(g)
        log.info("GameBridge: puzzle applied, game at {} turn {}", g.phaseHandler.phase, g.phaseHandler.turn)

        beforeRuntimeStart?.invoke(g)

        // Register all puzzle cards in CardRepository and InstanceIdRegistry.
        // Puzzle.applyGameOnThread creates cards via Card.fromPaperCard — they
        // need synthetic grpIds and instanceId mappings for proto output.
        registerPuzzleCards(g)

        // Seed persistent Attachment annotations for pre-attached cards (equipment/auras).
        // No CardAttached events fire for cards that start attached — seed from engine state.
        seedAttachmentAnnotations(g)

        // Forge's puzzle loader applies counters via addCounterInternal(fireEvents=false),
        // so no CountersChanged event reaches MechanicAnnotations. Without Counter_803b,
        // MTGA renders permanents at 0 counters (planeswalkers lose their loyalty UI and
        // suppress the activation modal). Seed from engine state.
        seedCounterAnnotations(g)

        // Wire PlayerController for the controlled seat — same as constructed
        // but no mulligan bridge needed (autoKeep=true, unused).
        val human = g.players.first { it.lobbyPlayer !is LobbyPlayerAi }
        if (aiControllerFactory == null) {
            registerControllers(g)
        } else {
            priorityPolicy.installPhaseStops(
                human.id,
                g.players
                    .filter { it != human }
                    .map { it.id }
                    .toSet(),
            )
            human.dangerouslySetController(aiControllerFactory(g, human))
        }

        cutCoordinator.registerViewers(listOf(ProjectionViewer(controlledSeat, ProjectionViewerRole.Player)))
        registerPlaybackPipeline(g, controlledSeat, captureLocalActions = false)

        if (!startRuntime) return

        // Start game loop from current state (skip Match.startGame/mulligan)
        val loop =
            GameLoopController(
                g,
                actionBridges = actionBridges.values.toList(),
                promptBridges = promptBridges.values.toList(),
                mulliganBridges = mulliganBridges.values.toList(),
                prioritySignal = prioritySignal,
                onCrash = onLoopCrash,
            )
        loopController = loop
        loop.startFromCurrentState()
        loop.awaitStarted()

        if (aiControllerFactory == null) {
            log.info("GameBridge: puzzle loop started, waiting for priority")
            awaitPriority()
            log.info("GameBridge: puzzle engine reached priority, ready")
        } else {
            log.info("GameBridge: puzzle loop started with direct AI controller")
        }
    }

    /**
     * Tear down the current game and start a new puzzle in-place.
     * Clears all bridge state (instanceIds, limbo, zones, snapshots, annotations)
     * so the new puzzle gets a clean slate. The client receives a Full GSM after.
     *
     * @return old instanceIds that the client should delete (for diffDeletedInstanceIds)
     */
    fun resetForPuzzle(puzzle: Puzzle): List<Int> {
        log.info("GameBridge: resetting for new puzzle")

        shutdown()

        // Clear all mapping/tracking state from the previous game
        val deletedIds = resetInstanceIds().map { it.value }
        pendingEarthbendResolutions.clear()
        nextEarthbendResolutionVersion = 1L
        abilityIdentities.clearRegistries()
        abilityIdentities.clearChoices()
        tokenRegistry.clear()
        synchronized(projectionLock) {
            val prior = projectionState
            val next =
                ProjectionState.initial(
                    startInstanceId = prior.identities.nextInstanceId,
                    sequence = prior.sequence,
                )
            check(next.sequence == prior.sequence) { "Puzzle reset cannot change logical sequence" }
            projectionState = next
        }

        // Drain bridge state from previous game
        for (bridge in promptBridges.values) bridge.resetForPuzzle()

        cutCoordinator.resetForNewGame()
        startPuzzle(puzzle, seed = engineSettings.seed)
        log.info("GameBridge: puzzle hot-swap complete, deleted {} old instanceIds", deletedIds.size)
        return deletedIds
    }

    /**
     * Tear down heavyweight resources: unsubscribe EventBus listeners, stop game loop.
     * Called by [leyline.match.Match.close] for deterministic lifecycle management.
     * Idempotent — safe to call before [shutdown].
     */
    @Synchronized
    fun teardownResources() {
        val loop = loopController
        loop?.beginShutdown()
        cutCoordinator.shutdown()
        promptBridges.values.forEach { it.runtimeBindings = leyline.bridge.handoff.PromptRuntimeBindings() }
        val g = game
        if (g != null) {
            g.phaseHandler.setMainGameLoopStartedHook(null)
            g.phaseHandler.setMainLoopStepCompletionHook(null)
            g.phaseHandler.setAttackersDeclaredCompletionHook(null)
            g.phaseHandler.setBlockersDeclaredCompletionHook(null)
            g.phaseHandler.setCombatEndedCompletionHook(null)
            eventCollector?.let { unsubscribeFromEventsIfPresent(g, it) }
            for (pb in playbackRegistry.values()) {
                unsubscribeFromEventsIfPresent(g, pb)
            }
        }
        loop?.shutdown()
        if (loop?.getEngineThread()?.isAlive != true) g?.continuousEffectObserver?.setListener(null)
        loopController = null
        playbackRegistry.clear()
        cutCoordinator.unregisterViewers()
        eventCollector = null
        continuousEffectCapture = null
    }

    private fun unsubscribeFromEventsIfPresent(
        game: Game,
        subscriber: Any,
    ) {
        try {
            game.unsubscribeFromEvents(subscriber)
        } catch (_: IllegalArgumentException) {
            log.debug("Event subscriber was already absent during teardown: {}", subscriber.javaClass.simpleName)
        }
    }

    /**
     * Full shutdown: tear down resources + clear per-seat state.
     * Tests and puzzle reset call this directly. Production code goes through
     * [leyline.match.Match.close] which calls [teardownResources] then this.
     */
    fun shutdown() {
        log.info("GameBridge: shutting down")
        // Before teardown: the coordinator's shutdown wakes parked waiters, which must see the stop.
        stopped = true
        teardownResources()
        game = null
        players.clear()
        abilityIdentities.clearCatalogState()
    }

    // --- Puzzle internals ---

    /**
     * Apply puzzle state to the game via reflection.
     * Installs temp [PlayerController]s with autoKeep/zero-timeout during
     * application to handle any SBAs or triggers that fire during setup.
     *
     * Forge runs [forge.game.GameAction.invoke] work inline only on a Forge game thread and
     * queues it on the game-thread pool otherwise; a puzzle's starting mana pool is such work.
     * Application therefore runs on that pool and this call waits for it, so the whole imported
     * position exists before the runtime loop evaluates the first priority window. The pool
     * reuses its threads, and each keeps the random stream it was born with, so the task draws
     * from this match's stream and then gives the thread its own back.
     *
     * An interrupt does not cut application short: the call still waits for the pool task, so
     * no teardown can overlap a half-applied game, then restores the interrupt flag and throws.
     */
    private fun applyPuzzleSafely(
        puzzle: Puzzle,
        game: Game,
    ) {
        val method = forge.game.GameState::class.java.getDeclaredMethod("applyGameOnThread", Game::class.java)
        method.isAccessible = true
        val matchStream = MyRandom.getRandom()
        val application =
            FutureTask {
                val threadStream = MyRandom.getRandom()
                MyRandom.setRandom(matchStream)
                try {
                    runWithTempControllers(game.players.filter { it.controller is PlayerControllerHuman }) {
                        try {
                            method.invoke(puzzle, game)
                            for (player in game.players) {
                                for (card in player.getCardsIn(ZoneType.Command).filter {
                                    it.hasKeyword(Keyword.COMPANION) &&
                                        !it.isCommander
                                }) {
                                    player.getZone(ZoneType.Command).add(Player.createCompanionEffect(card))
                                }
                            }
                            game.action.checkStaticAbilities(false)
                        } catch (e: InvocationTargetException) {
                            throw e.targetException
                        }
                    }
                } finally {
                    MyRandom.setRandom(threadStream)
                }
            }
        ThreadUtil.invokeInGameThread(application)
        awaitPuzzleApplication(application)
        // The task's restore made the pool thread's stream the one [MyRandom.lastSet] names.
        MyRandom.setRandom(matchStream)
    }

    /** Wait for [application] even across interrupts; then rethrow its failure or the interrupt. */
    @Suppress("SwallowedException") // ExecutionException.cause is rethrown as the cause; the interrupt is re-raised
    private fun awaitPuzzleApplication(application: FutureTask<Unit>) {
        var interrupted = false
        try {
            while (true) {
                try {
                    application.get()
                    // get() returns without consuming an interrupt that arrived as the task completed.
                    if (Thread.interrupted()) interrupted = true
                    break
                } catch (e: InterruptedException) {
                    interrupted = true
                }
            }
        } catch (e: ExecutionException) {
            throw IllegalStateException("Puzzle application failed", e.cause ?: e)
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
        if (interrupted) throw InterruptedException("Interrupted during puzzle application")
    }

    /**
     * Recursively install temp [PlayerController]s with zero-timeout bridges
     * on each human-controlled player during [block]. Removed automatically after.
     */
    private fun runWithTempControllers(
        players: List<Player>,
        block: () -> Unit,
    ) {
        val player =
            players.firstOrNull() ?: run {
                block()
                return
            }
        val tempPrompt = InteractivePromptBridge(timeoutMs = 0)
        val tempAction = GameActionBridge(timeoutMs = 0)
        val tempMulligan = MulliganBridge(autoKeep = true)
        val tempController =
            BridgedPlayerController(
                game = player.game,
                player = player,
                lobbyPlayer = player.lobbyPlayer,
                bridge = tempPrompt,
                seating = seating,
                actionBridge = tempAction,
                mulliganBridge = tempMulligan,
                interactionRuntime = setupBlockingInteractionRuntime,
                concedeLeavers = { false },
            )
        player.runWithController(
            { runWithTempControllers(players.drop(1), block) },
            tempController,
        )
    }

    /**
     * After puzzle application: allocate instanceIds and pre-populate
     * [AbilityRegistry] for all cards in all zones.
     */
    private fun registerPuzzleCards(game: Game) {
        val allZones =
            listOf(
                ZoneType.Hand,
                ZoneType.Battlefield,
                ZoneType.Library,
                ZoneType.Graveyard,
                ZoneType.Exile,
                ZoneType.Command,
                ZoneType.Sideboard,
            )
        var registered = 0
        val playerToSeat: Map<forge.game.player.Player, Int> =
            players.entries.associate { it.value to it.key }
        for (player in game.players) {
            val seatId = playerToSeat[player] ?: continue
            for (zone in allZones) {
                val protocolZoneId = puzzleZoneId(zone, seatId) ?: continue
                for (card in player.getZone(zone).cards) {
                    if (card.rules != null) {
                        val grpId = cardRepository.findGrpIdByName(card.name)
                        if (grpId != null) {
                            val cardData = cardRepository.findByGrpId(grpId)
                            abilityRegistryFor(card, cardData)
                        }
                    }
                    val iid = instance(card)
                    // Seed zone tracking so the FIRST diff after the puzzle
                    // GSM can detect zone changes against the puzzle's
                    // initial state (cycling discard, unearth return, …).
                    // Without this seed, ZoneTransferDetector reads
                    // previousZones[iid]==null and silently skips emission.
                    val projectedZoneId =
                        if (zone == ZoneType.Command &&
                            CompanionAction
                                .chosenCard(player)
                                ?.id == card.id
                        ) {
                            ZoneIds.sideboardOf(seatId)
                        } else {
                            protocolZoneId
                        }
                    recordZone(iid, projectedZoneId)
                    registered++
                }
            }
        }
        log.info("GameBridge: registered {} puzzle cards in InstanceIdRegistry", registered)
    }

    @Suppress("ElseCaseInsteadOfExhaustiveWhen")
    private fun puzzleZoneId(
        zone: ZoneType,
        seatId: Int,
    ): Int? =
        when (zone) {
            ZoneType.Hand -> ZoneIds.handOf(seatId)
            ZoneType.Library -> ZoneIds.libraryOf(seatId)
            ZoneType.Graveyard -> ZoneIds.graveyardOf(seatId)
            ZoneType.Battlefield -> ZoneIds.BATTLEFIELD
            ZoneType.Exile -> ZoneIds.EXILE
            ZoneType.Command -> ZoneIds.COMMAND
            ZoneType.Sideboard -> ZoneIds.sideboardOf(seatId)
            // Stack / RareAside / etc. — not zones we seed for puzzles.
            else -> null
        }

    private fun trackedZoneFor(cardId: ForgeCardId): ZoneType? {
        val instanceId = peekInstanceId(cardId) ?: return null
        return when (getPreviousZone(instanceId)) {
            ZoneIds.BATTLEFIELD -> ZoneType.Battlefield
            ZoneIds.EXILE -> ZoneType.Exile
            ZoneIds.COMMAND -> ZoneType.Command
            in ZoneIds.hands -> ZoneType.Hand
            in ZoneIds.libraries -> ZoneType.Library
            in ZoneIds.graveyards -> ZoneType.Graveyard
            else -> null
        }
    }

    /**
     * Seed persistent [AnnotationType.Attachment] annotations for cards that start
     * pre-attached in a puzzle. No [GameEventCardAttachment] fires for these — the
     * attachment relationship comes from Forge's [Card.getEntityAttachedTo].
     */
    private fun seedAttachmentAnnotations(game: Game) {
        for (player in game.players) {
            for (card in player.getZone(ZoneType.Battlefield).cards) {
                val entity = card.entityAttachedTo ?: continue
                val target = attachmentTarget(entity.view) ?: continue
                val auraIid = instance(card)
                val targetId = target.affectedId(::getOrAllocInstanceId)
                val ann =
                    AnnotationBuilder
                        .attachment(auraIid, targetId)
                        .toBuilder()
                        .setId(nextPersistentAnnotationId())
                        .build()
                addPersistentAnnotation(ann)
                log.debug(
                    "seedAttachment: {} (iid={}) → {} (id={})",
                    card.name,
                    auraIid.value,
                    entity.name,
                    targetId,
                )
            }
        }
    }

    /**
     * Seed persistent [AnnotationType.Counter_803b] annotations for supported player
     * counters and permanents with initial counters.
     */
    private fun seedCounterAnnotations(game: Game) {
        for ((seatNum, player) in players) {
            for (entry in player.counters.entrySet()) {
                val counterType = CounterTypes.forgeName(entry.element)
                val count = entry.count
                val counterTypeId = CounterTypes.counterTypeId(counterType)
                if (count <= 0 || counterTypeId == 0) continue
                val ann =
                    AnnotationBuilder
                        .counterWithIdentity(
                            AnnotationBuilder.playerCounter(SeatId(seatNum), counterTypeId, count),
                            nextCounterIdentity(),
                            grant = null,
                        ).toBuilder()
                        .setId(nextPersistentAnnotationId())
                        .build()
                addPersistentAnnotation(ann)
                log.debug("seedCounter: seat={} {} = {}", seatNum, counterType, count)
            }
        }
        for (player in game.players) {
            for (card in player.getZone(ZoneType.Battlefield).cards) {
                val counters = card.counters
                if (counters.isEmpty()) continue
                val instanceId = instance(card)
                for (entry in counters.entrySet()) {
                    val counterType = entry.element
                    val count = entry.count
                    if (count <= 0) continue
                    val counterTypeId = CounterTypes.counterTypeId(CounterTypes.forgeName(counterType))
                    if (counterTypeId == 0) {
                        log.debug("seedCounter: skipped unknown counter type {} on {}", counterType.name, card.name)
                        continue
                    }
                    val ann =
                        AnnotationBuilder
                            .counterWithIdentity(
                                AnnotationBuilder.counter(instanceId, counterTypeId, count),
                                nextCounterIdentity(),
                                grant = null,
                            ).toBuilder()
                            .setId(nextPersistentAnnotationId())
                            .build()
                    addPersistentAnnotation(ann)
                    log.debug(
                        "seedCounter: {} (iid={}) {} = {}",
                        card.name,
                        instanceId.value,
                        counterType.name,
                        count,
                    )
                }
            }
        }
    }

    /** Materialize all synthetic-effect inputs once at the bundle safe point. */
    fun materializeEffectProjectionFacts(): EffectProjectionFacts {
        val currentGame = game ?: return EffectProjectionFacts(pendingEarthbendResolutions = pendingEarthbendResolutions.toList())
        val boosts = mutableListOf<EffectProjectionFacts.BoostEntry>()
        val keywords = mutableListOf<EffectProjectionFacts.KeywordEntry>()
        val grantedAbilities = materializeGrantedAbilityEntries(currentGame)
        val crew = mutableListOf<EffectProjectionFacts.CrewState>()
        val saddle = mutableListOf<EffectProjectionFacts.SaddleState>()
        val reconfigure = mutableListOf<EffectProjectionFacts.ReconfigureState>()
        val earthbendSignatures = mutableListOf<EffectProjectionFacts.BattlefieldEarthbendSignature>()
        val battlefieldCards =
            currentGame.players.flatMap { player ->
                player.getZone(ZoneType.Battlefield).cards
            }
        val keywordAffectorByStaticId = keywordAffectorByStaticId(battlefieldCards)
        val boostSourceByStaticId = boostSourceByStaticId(battlefieldCards)

        for (player in currentGame.players) {
            for (card in player.getZone(ZoneType.Graveyard).cards) {
                keywords += dynamicAbilities.graveyardEntries(card)
            }
            for (card in player.getZone(ZoneType.Battlefield).cards) {
                val forgeCardId = ForgeCardId(card.id)
                val boostTable = card.ptBoostTable
                if (!boostTable.isEmpty) {
                    for (cell in boostTable.cellSet()) {
                        val sourceCard = boostSourceByStaticId[cell.columnKey]
                        boosts +=
                            EffectProjectionFacts.BoostEntry(
                                forgeCardId = forgeCardId,
                                timestamp = cell.rowKey,
                                staticId = cell.columnKey,
                                power = cell.value.left,
                                toughness = cell.value.right,
                                sourceAbilityGrpId = resolveBoostSourceAbilityGrpId(card, cell.columnKey, sourceCard),
                                sourceForgeCardId = sourceCard?.let { ForgeCardId(it.id) },
                            )
                    }
                }
                keywords += keywordEntries(card, keywordAffectorByStaticId)

                card.getCrewedByThisTurn()?.takeIf { it.isNotEmpty() }?.let { sources ->
                    crew +=
                        EffectProjectionFacts.CrewState(
                            vehicleForgeCardId = forgeCardId,
                            crewSourceForgeCardIds = sources.map { ForgeCardId(it.id) },
                            isCreature = card.isCreature,
                            crewAbilityGrpId = resolveCrewAbilityGrpId(card),
                        )
                }
                card.getSaddledByThisTurn()?.takeIf { it.isNotEmpty() }?.let { sources ->
                    saddle +=
                        EffectProjectionFacts.SaddleState(
                            mountForgeCardId = forgeCardId,
                            saddleSourceForgeCardIds = sources.map { ForgeCardId(it.id) },
                        )
                }
                val isAttached = card.attachedTo != null
                if (isAttached && hasReconfigureUnattach(card)) {
                    val grpId = cardRepository.findGrpIdByName(card.name)
                    reconfigure +=
                        EffectProjectionFacts.ReconfigureState(
                            forgeCardId = forgeCardId,
                            isAttached = true,
                            isCreature = card.isCreature,
                            attachAbilityGrpId = grpId?.let { cardRepository.findKeywordAbilityGrpId(it, KeywordAbilityIds.RECONFIGURE) },
                        )
                }
                earthbendSignatureFor(card)?.let { signature ->
                    earthbendSignatures +=
                        EffectProjectionFacts.BattlefieldEarthbendSignature(forgeCardId, signature)
                }
            }
        }

        return EffectProjectionFacts(
            boostEntries = boosts,
            keywordEntries = keywords,
            grantedAbilityEntries = grantedAbilities,
            crewStates = crew,
            saddleStates = saddle,
            reconfigureStates = reconfigure,
            pendingEarthbendResolutions = pendingEarthbendResolutions.toList(),
            battlefieldEarthbendSignatures = earthbendSignatures,
            ptStatics = ptStatics(battlefieldCards),
            sourcedLayers = continuousEffectCapture?.activeLayers().orEmpty(),
        ).withLegacyControlObservations(continuousEffectCapture?.activeLegacyControlLayers().orEmpty())
    }

    /** A Case's solved P/T statics on the battlefield and whether each applies (`protocol: LayeredEffectCreated.dormant-static`). */
    private fun ptStatics(cards: List<Card>): List<EffectTracker.PtStatic> =
        cards.flatMap { card ->
            card.staticAbilities
                .orEmpty()
                .filter { static ->
                    static.id > 0 &&
                        static.checkMode(StaticAbilityMode.Continuous) &&
                        (static.hasParam("AddPower") || static.hasParam("AddToughness")) &&
                        static.getParamOrDefault("IsPresent", "").contains("IsSolved")
                }.map { EffectTracker.PtStatic(ForgeCardId(card.id), it.id.toLong(), it.checkConditions()) }
        }

    /**
     * Keywords of one grant, ordered by keyword definition. Forge groups them under hash-ordered keyword keys,
     * and the order assigns each grant's effect and occurrence ids, so it must not vary between runs.
     */
    private fun grantOrder(keywords: Iterable<KeywordInterface>): List<KeywordInterface> = keywords.sortedBy { it.keyword.ordinal }

    private fun boostSourceByStaticId(cards: List<Card>): Map<Long, Card> =
        buildMap {
            for (card in cards) {
                for (staticAbility in card.staticAbilities.orEmpty()) {
                    if (staticAbility.id > 0) putIfAbsent(staticAbility.id.toLong(), card)
                }
            }
        }

    private fun sortGrantedAbilityEntries(
        entries: List<EffectProjectionFacts.GrantedAbilityEntry>,
    ): List<EffectProjectionFacts.GrantedAbilityEntry> =
        entries.sortedWith(
            compareBy(
                { it.forgeCardId.value },
                { it.timestamp },
                { it.staticId },
                { it.abilityGrpId },
            ),
        )

    /**
     * Observe current battlefield grants. Identities follow the live allocator,
     * so a caller that observes after retirement sees the resulting generation.
     */
    internal fun materializeGrantedAbilityEntries(): List<EffectProjectionFacts.GrantedAbilityEntry> =
        game?.let(::materializeGrantedAbilityEntries).orEmpty()

    private fun materializeGrantedAbilityEntries(currentGame: Game): List<EffectProjectionFacts.GrantedAbilityEntry> =
        sortGrantedAbilityEntries(
            currentGame.players
                .flatMap { player -> player.getZone(ZoneType.Battlefield).cards }
                .flatMap(::grantedAbilityEntries),
        )

    private fun grantedAbilityEntries(card: Card): List<EffectProjectionFacts.GrantedAbilityEntry> =
        AbilityRegistry.grantedAbilityEntries(
            card,
            { cardRepository.findByGrpId(resolveGrpId(it)) },
            ::abilityRegistryFor,
        )

    /** Resolve boost source ability metadata while the shell owns the live Forge cut. */
    private fun resolveBoostSourceAbilityGrpId(
        card: Card,
        staticId: Long,
        sourceCard: Card? = null,
    ): Int? {
        val source = sourceCard ?: card
        val grpId = cardRepository.findGrpIdByName(source.name) ?: return null
        val cardData = cardRepository.findByGrpId(grpId) ?: return null

        if (staticId == 0L) {
            return PT_BOOST_KEYWORDS.firstNotNullOfOrNull { keywordId ->
                cardRepository.findKeywordAbilityGrpId(grpId, keywordId)
            }
        }
        if (staticId > Int.MAX_VALUE) return null

        val registry = abilityRegistryFor(source, cardData) ?: return null
        val sourceStatic = source.staticAbilities?.firstOrNull { it.id == staticId.toInt() } ?: return null
        return registry.forStaticAbility(sourceStatic.definitionId)
            ?: sourceStatic.keyword?.let { keyword ->
                keyword.abilities.firstNotNullOfOrNull { registry.forSpellAbility(it.definitionId) }
                    ?: keyword.triggers.firstNotNullOfOrNull { registry.forTrigger(it.definitionId) }
                    ?: keyword.staticAbilities.firstNotNullOfOrNull { registry.forStaticAbility(it.definitionId) }
            }
    }

    /** Keyword grants on [card], one entry per granted keyword per effect. */
    private fun keywordEntries(
        card: Card,
        keywordAffectorByStaticId: Map<Long, ForgeCardId>,
    ): List<EffectProjectionFacts.KeywordEntry> {
        val keywordTable = card.changedCardKeywords
        if (keywordTable.isEmpty) return emptyList()
        // Keyword counters grant through hidden statics on the card itself (CR 122.1b).
        val counterStaticIds = card.hiddenStaticAbilities.filter { it !== card.suspectedStatic }.mapTo(mutableSetOf()) { it.id.toLong() }
        return keywordTable.cellSet().flatMap { cell ->
            grantOrder(cell.value.keywords).map { keyword ->
                EffectProjectionFacts.KeywordEntry(
                    forgeCardId = ForgeCardId(card.id),
                    timestamp = cell.rowKey,
                    staticId = cell.columnKey,
                    keyword = keyword.title,
                    affectorForgeCardId = keywordAffectorByStaticId[cell.columnKey],
                    abilityGrpId = grantedKeywordAbilityGrpId(keyword, ::resolveGrpId),
                    counterType = if (cell.columnKey in counterStaticIds) CounterTypes.counterTypeId(keyword.title) else 0,
                )
            }
        }
    }

    /** The catalog id of a granted [keyword]: its own, or the one the card that grants it lists, found with [grpIdOf]. */
    internal fun grantedKeywordAbilityGrpId(
        keyword: KeywordInterface,
        grpIdOf: (Card) -> Int?,
    ): Int? {
        val sharedRow = KeywordGrpIds.forKeyword(keyword.title, keyword.keyword.toString())
        // Static Defender grants can already have a catalog row on their granting source.
        return sharedRow?.takeUnless { keyword.keyword == Keyword.DEFENDER && keyword.static != null }
            ?: keyword.static
                ?.hostCard
                ?.let(grpIdOf)
                ?.let { cardRepository.findGrantedKeywordAbilityGrpId(it, keyword.original) }
            ?: sharedRow
    }

    /** First battlefield owner for each live static ability, in player/zone order. */
    private fun keywordAffectorByStaticId(cards: List<Card>): Map<Long, ForgeCardId> =
        buildMap {
            for (card in cards) {
                val forgeCardId = ForgeCardId(card.id)
                for (staticAbility in card.staticAbilities.orEmpty()) {
                    if (staticAbility.id > 0) putIfAbsent(staticAbility.id.toLong(), forgeCardId)
                }
            }
        }

    /** Forge-only extraction; projection consumes the resulting signature value. */
    private fun earthbendSignatureFor(card: Card): EarthbendTracker.Signature? {
        if (!card.isInZone(ZoneType.Battlefield) || !card.type.isLand || !card.type.isCreature) return null

        val hasteKeys =
            card.changedCardKeywords.cellSet().mapNotNullTo(mutableSetOf()) { cell ->
                if (cell.value.keywords.any { it.keyword.toString() == "Haste" }) {
                    EarthbendTracker.Signature(cell.rowKey, cell.columnKey)
                } else {
                    null
                }
            }
        if (hasteKeys.isEmpty()) return null

        return card.setPTTable
            .cellSet()
            .asSequence()
            .mapNotNull { cell ->
                if (cell.value.left == 0 && cell.value.right == 0) {
                    EarthbendTracker.Signature(cell.rowKey, cell.columnKey)
                } else {
                    null
                }
            }.filter { it in hasteKeys }
            .maxWithOrNull(compareBy<EarthbendTracker.Signature> { it.timestamp }.thenBy { it.staticId })
    }

    private fun hasReconfigureUnattach(card: Card): Boolean =
        card.allSpellAbilities.orEmpty().any {
            it.api == ApiType.Unattach && it.getParam("PrecostDesc") == "Reconfigure"
        }

    /** Row of the card's Crew ability, through the same lookup as its offer, so a copy's Crew names the copied card's row. */
    private fun resolveCrewAbilityGrpId(card: Card): Int? {
        val crewSa = card.spellAbilities?.firstOrNull { it.isCrew } ?: return null
        return resolveAbilityIdentity(card, crewSa)?.abilityGrpId
    }

    // --- Internal ---

    /**
     * Poll until seat 1's mulligan bridge is in "waiting_keep" state,
     * meaning the engine has dealt the hand and is blocking.
     */
    @VisibleForTesting
    internal fun awaitMulliganReady(
        nowMillis: () -> Long = mulliganNowMillis,
        awaitNextPoll: () -> Unit = awaitMulliganPoll,
    ) = awaitMulliganHandoff("initial", phase = MulliganPhase.WaitingKeep, nowMillis = nowMillis, awaitNextPoll = awaitNextPoll)

    /** Rejected answers never enter this wait. An accepted transition cannot expire silently. */
    private fun awaitMulliganHandoff(
        transition: String,
        afterSequence: Int = -1,
        phase: MulliganPhase? = null,
        nowMillis: () -> Long = mulliganNowMillis,
        awaitNextPoll: () -> Unit = awaitMulliganPoll,
    ) {
        val started = nowMillis()
        try {
            while (true) {
                checkMulliganHandoff()
                if (nowMillis() - started >= engineSettings.mulliganWaitMs) {
                    throw TimeoutException("Engine did not reach the $transition mulligan handoff before its readiness deadline")
                }
                val prompt = mulliganBridge(seating.humanSeat).pendingPromptAfter(afterSequence)
                if (prompt != null && (phase == null || prompt.phase == phase)) return
                awaitNextPoll()
            }
        } catch (failure: Throwable) {
            cutCoordinator.shutdown(failure)
            throw failure
        }
    }

    private fun checkMulliganHandoff() {
        if (Thread.currentThread().isInterrupted) throw InterruptedException("Interrupted during mulligan handoff")
        throwIfGameLoopFailed()
        cutCoordinator.failure()?.let { throw it }
    }
}
