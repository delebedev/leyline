package leyline.bridge.handoff

import forge.game.Game
import forge.game.spellability.SpellAbility
import leyline.DevCheck
import leyline.bridge.BridgeTimeoutDiagnostic
import leyline.bridge.PriorityActionCandidates
import leyline.bridge.types.PrioritySignal
import org.slf4j.LoggerFactory
import wotc.mtgo.gre.external.messaging.Messages.Action
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Thread-safe bridge between the blocking engine game loop and async Netty handlers.
 *
 * When the engine reaches a priority stop (via [leyline.bridge.forge.PlayerController.chooseSpellAbilityToPlay]),
 * it calls [awaitAction] which blocks the game thread. The match cut runtime publishes the
 * complete window before signalling and resolves a value response after the engine wakes.
 *
 * Sibling to [InteractivePromptBridge] which handles non-priority prompts (targeting, sacrifice).
 * One pending action at a time — the engine is single-threaded per game.
 */
class GameActionBridge(
    @Volatile private var timeoutMs: Long? = DEFAULT_TIMEOUT_MS,
    val prioritySignal: PrioritySignal? = null,
    private val windowRuntime: ActionWindowRuntime? = null,
    private val departure: SeatDeparture = SeatDeparture(),
) {
    companion object {
        const val DEFAULT_TIMEOUT_MS = 30_000L
        internal const val ENGINE_PASS_TOKEN = 0L
        internal const val ENGINE_RECHECK_TOKEN = -1L
        private val ENGINE_PASS =
            AwaitedSubmission(ActionSubmission.RuntimeToken(ENGINE_PASS_TOKEN), WindowCloseReason.TimedOut)
        private val log = LoggerFactory.getLogger(GameActionBridge::class.java)
    }

    fun getTimeoutMs(): Long? = timeoutMs

    fun setTimeoutMs(ms: Long?) {
        timeoutMs = ms
    }

    /**
     * Epoch-millis deadline for the current pending action, or null when no action
     * is pending or the game is paused. Frontend uses this to display a countdown timer.
     */
    @Volatile
    var deadlineMs: Long? = null
        private set

    /** True when the human player has paused the game (PvAI only). */
    @Volatile
    var paused: Boolean = false
        private set

    fun setPaused(value: Boolean) {
        paused = value
        if (value) {
            // Freeze the deadline — timer stops ticking
            deadlineMs = null
        }
    }

    /**
     * One executable priority offer.
     *
     * The command is created while Forge is blocked for this priority window
     * and is discarded when that window completes. It deliberately contains no
     * protocol identity; [action] is the Leyline-only projection sent to the
     * client.
     */
    data class ActionOffer(
        val action: Action,
        val command: PlayerAction,
        val stackAbilityGrpId: Int? = null,
        val forgeAbilityId: Int? = null,
        val spellGrpId: Int? = null,
        internal val castCandidates: List<SpellAbility> = emptyList(),
    )

    /**
     * One engine wait for a client answer.
     *
     * Window lifecycle — visibility, claim, completion, prompt correlation — is
     * owned by the [ActionWindowRuntime], not mirrored here. [promptGameStateId]
     * reads through to that owner.
     */
    data class PendingAction(
        val actionId: String,
        val state: PendingActionState,
        val future: CompletableFuture<ActionSubmission>,
        internal val priorityCandidates: PriorityActionCandidates? = null,
        internal val windowRuntime: ActionWindowRuntime,
    ) {
        val promptGameStateId: Int? get() = windowRuntime.promptGameStateId(actionId)
    }

    private data class AwaitedSubmission(
        val submission: ActionSubmission,
        val closeReason: WindowCloseReason,
    )

    sealed interface ActionSubmission {
        /** [ENGINE_PASS_TOKEN] and [ENGINE_RECHECK_TOKEN] are reserved for the engine; no client answer carries them. */
        data class RuntimeToken(
            val token: Long,
        ) : ActionSubmission
    }

    /**
     * Imperative-shell runtime for publishing and resolving one priority window.
     *
     * It is the sole authority on window lifecycle: [isVisible] and
     * [promptGameStateId] answer for the record it owns.
     */
    interface ActionWindowRuntime {
        fun publish(pending: PendingAction)

        /** True while the window is published and neither claimed nor completed. */
        fun isVisible(actionId: String): Boolean

        /**
         * True once publication completed, including after a session claimed or
         * completed the window. A client may claim a window between its
         * publication and the engine's next read, so visibility alone cannot
         * confirm that publication finished.
         */
        fun isPublished(actionId: String): Boolean

        /** Game-state id the client must answer against, or null before one is bound. */
        fun promptGameStateId(actionId: String): Int?

        fun resolve(
            pending: PendingAction,
            submission: ActionSubmission.RuntimeToken,
        ): PlayerAction?

        fun close(
            pending: PendingAction,
            reason: WindowCloseReason,
        )

        /** Atomically retire a timed-out window against a concurrent session answer. */
        fun claimTimeout(
            pending: PendingAction,
            cause: TimeoutException,
        ): Boolean = pending.future.completeExceptionally(cause)

        /**
         * Atomically retire the window of a player who left the game. Unlike a timeout this also
         * retires a window whose answer is still being completed, such as a cast waiting for its costs.
         */
        fun claimDeparture(
            pending: PendingAction,
            cause: TimeoutException,
        ): Boolean = pending.future.completeExceptionally(cause)

        /** Close an unanswered priority window so the engine rechecks the game and asks again. */
        fun withdraw(pending: PendingAction): Boolean = pending.future.complete(ActionSubmission.RuntimeToken(ENGINE_RECHECK_TOKEN))

        /** Atomically keep [withdraw] from closing an open window until [release]. False when it is not open or already held. */
        fun hold(pending: PendingAction): Boolean

        fun release(pending: PendingAction)

        /** Atomically claim timeout for a committed state-only delivery barrier. */
        fun claimSynchronizationTimeout(
            pending: PendingAction,
            cause: TimeoutException,
        ): Boolean = pending.future.completeExceptionally(cause)

        /** Complete a delivered state-only barrier with its engine-only pass. */
        fun completeSynchronization(pending: PendingAction): Boolean =
            pending.future.complete(ActionSubmission.RuntimeToken(ENGINE_PASS_TOKEN))
    }

    enum class WindowCloseReason { Answered, TimedOut, Cancelled, Failed }

    private val pending = AtomicReference<PendingAction?>(null)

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

    /**
     * When set, [leyline.bridge.forge.PlayerController.chooseSpellAbilityToPlay] auto-passes
     * without blocking on the bridge. Cleared on turn boundary.
     * Matches desktop Forge "End Turn" behavior.
     */
    private val _autoPassUntilEndOfTurn = AtomicBoolean(false)
    private val synchronizationContinuation = AtomicReference(SynchronizationContinuation.Reevaluate)

    val autoPassUntilEndOfTurn: Boolean get() = _autoPassUntilEndOfTurn.get()

    fun setAutoPassUntilEndOfTurn(value: Boolean) {
        _autoPassUntilEndOfTurn.set(value)
    }

    /** Arm the next engine priority decision after a synchronization wait returned successfully. */
    internal fun armSynchronizationContinuation(continuation: SynchronizationContinuation) {
        if (continuation == SynchronizationContinuation.Reevaluate) return
        check(
            synchronizationContinuation.compareAndSet(
                SynchronizationContinuation.Reevaluate,
                continuation,
            ),
        ) { "Synchronization continuation already armed" }
    }

    internal fun consumeSynchronizationContinuation(): SynchronizationContinuation =
        synchronizationContinuation.getAndSet(SynchronizationContinuation.Reevaluate)

    /**
     * Called from the engine thread (BLOCKS until client responds or timeout).
     *
     * @param state describes the current game state context for the pending action
     * @return the player's chosen action
     */
    @Suppress("ThrowsCount")
    fun awaitAction(
        state: PendingActionState,
        priorityCandidates: PriorityActionCandidates? = null,
    ): PlayerAction {
        val configuredTimeoutMs = timeoutMs
        if (configuredTimeoutMs == 0L || playerLeft) {
            return PlayerAction.PassPriority
        }

        val actionId = UUID.randomUUID().toString()
        val future = CompletableFuture<ActionSubmission>()
        val runtime = checkNotNull(windowRuntime) { "Blocking action waits require ActionWindowRuntime" }
        val action = PendingAction(actionId, state, future, priorityCandidates, runtime)

        if (!pending.compareAndSet(null, action)) {
            log.warn("Action bridge already has a pending action; auto-passing")
            DevCheck.failOnAutoPass { "Action bridge already has a pending action" }
            return PlayerAction.PassPriority
        }
        try {
            runtime.publish(action)
            check(runtime.isPublished(actionId) || future.isDone) {
                "Action window runtime returned before publication completed"
            }
        } catch (ex: Exception) {
            pending.compareAndSet(action, null)
            runtime.close(action, WindowCloseReason.Failed)
            throw ex
        }
        prioritySignal?.signal()
        resumeRecheck()

        val effectiveTimeout = if (paused) null else configuredTimeoutMs
        deadlineMs = effectiveTimeout?.let { System.currentTimeMillis() + it }

        val awaited = awaitSubmission(action, effectiveTimeout)
        var closeReason = awaited.closeReason
        return try {
            when (val submission = awaited.submission) {
                is ActionSubmission.RuntimeToken ->
                    checkNotNull(runtime.resolve(action, submission)) { "Action runtime token did not resolve" }
            }
        } catch (ex: Exception) {
            closeReason = WindowCloseReason.Failed
            throw ex
        } finally {
            runtime.close(action, closeReason)
        }
    }

    @Suppress("ThrowsCount")
    private fun awaitSubmission(
        action: PendingAction,
        effectiveTimeout: Long?,
    ): AwaitedSubmission =
        try {
            awaitUntilTimeoutOrDeparture(action, effectiveTimeout)
        } catch (ex: ExecutionException) {
            action.windowRuntime.close(action, WindowCloseReason.Failed)
            throw ex.cause ?: ex
        } catch (ex: Exception) {
            action.windowRuntime.close(action, WindowCloseReason.Failed)
            throw ex
        } finally {
            deadlineMs = null
            rememberClosed(action)
            pending.compareAndSet(action, null)
        }

    private fun awaitUntilTimeoutOrDeparture(
        action: PendingAction,
        effectiveTimeout: Long?,
    ): AwaitedSubmission =
        try {
            AwaitedSubmission(departure.await(action.future, effectiveTimeout), WindowCloseReason.Answered)
        } catch (_: TimeoutException) {
            rememberClosed(action)
            when {
                departure.left -> handleDeparture(action)
                effectiveTimeout != null -> handleActionTimeout(action, effectiveTimeout)
                else -> error("An action window without a deadline timed out")
            }
        }

    /** A delivery barrier asks the player nothing, so it completes; any other window passes for them. */
    private fun handleDeparture(action: PendingAction): AwaitedSubmission {
        val claimed =
            if (action.state.kind == PendingActionKind.SYNC_ONLY) {
                check(
                    action.windowRuntime.completeSynchronization(action) || action.future.isDone,
                ) { "The delivery barrier is already gone" }
                false
            } else {
                action.windowRuntime.claimDeparture(action, TimeoutException("The player left the game"))
            }
        if (!claimed) return settledSubmission(action)
        log.info("The player asked for {} left the game", action.state.phase)
        return ENGINE_PASS
    }

    private fun settledSubmission(action: PendingAction): AwaitedSubmission =
        try {
            AwaitedSubmission(action.future.getNow(null) ?: action.future.get(), WindowCloseReason.Answered)
        } catch (ex: Exception) {
            throw when (ex) {
                is ExecutionException -> ex.cause ?: ex
                is java.util.concurrent.CompletionException -> ex.cause ?: ex
                else -> ex
            }
        }

    private fun handleActionTimeout(
        action: PendingAction,
        effectiveTimeout: Long,
    ): AwaitedSubmission {
        val timeout = TimeoutException("Action window timed out")
        val claimed =
            if (action.state.kind == PendingActionKind.SYNC_ONLY) {
                action.windowRuntime.claimSynchronizationTimeout(action, timeout)
            } else {
                action.windowRuntime.claimTimeout(action, timeout)
            }
        if (!claimed) return settledSubmission(action)
        if (action.state.kind == PendingActionKind.SYNC_ONLY) {
            throw timeout
        }

        val diagnostic =
            BridgeTimeoutDiagnostic.buildMessage(
                bridgeName = "GameActionBridge",
                timeoutMs = effectiveTimeout,
                game = diagnosticGame,
                engineThread = diagnosticThread,
                lastContext =
                    "PendingAction(id=${action.actionId.take(8)}, phase=${action.state.phase}, " +
                        "active=${action.state.activePlayerId}, priority=${action.state.priorityPlayerId})",
            )
        log.warn("Action timed out, auto-passing\n{}", diagnostic)
        DevCheck.failOnAutoPass { "Action timed out after ${effectiveTimeout}ms" }
        return ENGINE_PASS
    }

    internal val playerLeft: Boolean get() = departure.left

    @Volatile private var recheckRequested = false

    /**
     * Closes this player's priority window without an action, now or as soon as one opens; the
     * engine rechecks the game and asks again. An answer already being completed stands.
     */
    internal fun recheckPriority() {
        recheckRequested = true
        val current = pending.get()?.takeIf { it.state.kind == PendingActionKind.PRIORITY } ?: return
        current.windowRuntime.withdraw(current)
    }

    /** A window just opened, reopened after a cancelled cast, or was released: a recheck asked for meanwhile closes it. */
    internal fun resumeRecheck() {
        if (recheckRequested) recheckPriority()
    }

    /** The prompt of the last priority window the engine left. */
    @Volatile private var closedPromptGameStateId: Int? = null

    /** Called before [pending] forgets the window, and before a timeout or departure makes the runtime forget its prompt. */
    private fun rememberClosed(action: PendingAction) {
        if (action.state.kind == PendingActionKind.PRIORITY) action.promptGameStateId?.let { closedPromptGameStateId = it }
    }

    /**
     * Runs [consult] and keeps a recheck from closing the priority question of [promptGameStateId]
     * meanwhile, because advice reads Forge's game and briefly puts an AI in this player's seat. A
     * recheck asked for meanwhile happens once [consult] returns or throws. Null when the engine has left that question
     * before or after. A question inside a resolving effect has no priority window and no recheck
     * closes it, so [consult] just runs.
     *
     * Only a recheck waits. The question's own time limit, or its player leaving, still ends it
     * during [consult].
     */
    internal fun <T : Any> whileAsked(
        promptGameStateId: Int,
        consult: () -> T,
    ): T? {
        val asked = pending.get()?.takeIf { it.state.kind == PendingActionKind.PRIORITY && it.promptGameStateId == promptGameStateId }
        if (asked == null) return if (promptGameStateId == closedPromptGameStateId) null else consult()
        if (!asked.windowRuntime.hold(asked)) return null
        val advice =
            try {
                consult()
            } finally {
                asked.windowRuntime.release(asked)
                resumeRecheck()
            }
        return advice.takeUnless { asked.future.isDone }
    }

    /** The engine is about to recheck the game for this player. */
    internal fun recheckStarted() {
        recheckRequested = false
    }

    /** Complete the exact pending window with a coordinator-owned runtime token. */
    fun submitRuntimeToken(
        actionId: String,
        token: Long,
    ): Boolean {
        val current = pending.get() ?: return false
        if (current.actionId != actionId) return false
        return current.future.complete(ActionSubmission.RuntimeToken(token))
    }

    /** Complete an engine-only synchronization stop without a client action catalog. */
    internal fun completeSyncPass(actionId: String): Boolean {
        val current = pending.get() ?: return false
        if (current.actionId != actionId || current.state.kind != PendingActionKind.SYNC_ONLY) return false
        return (
            current.windowRuntime.completeSynchronization(current)
        )
    }

    /**
     * Get the current pending action for client broadcast. Returns null if no action
     * is pending.
     *
     * A pending action whose future is already completed (submitted but not yet
     * cleared by the engine thread's `finally` block) is NOT considered pending —
     * the engine is still in its cleanup path and hasn't reached the next priority
     * stop. Without this check, [GameBridge.awaitPriorityWithTimeout] can see a
     * stale pending action and return prematurely, causing the session to send
     * state before the engine processes triggers (e.g. modal ETB).
     */
    fun getPending(): PendingAction? {
        val p = pending.get() ?: return null
        if (p.future.isDone) return null
        return if (p.windowRuntime.isVisible(p.actionId)) p else null
    }

    internal fun exactPending(actionId: String): PendingAction? = pending.get()?.takeIf { it.actionId == actionId && !it.future.isDone }

    /**
     * Cancel any pending action (e.g. on disconnect / game reset).
     */
    fun cancelPending() {
        synchronizationContinuation.set(SynchronizationContinuation.Reevaluate)
        val current = pending.getAndSet(null)
        current?.future?.cancel(true)
    }

    /** Wake an engine thread waiting in this bridge with the coordinator's terminal cause. */
    fun failPending(cause: Throwable) {
        synchronizationContinuation.set(SynchronizationContinuation.Reevaluate)
        pending.getAndSet(null)?.future?.completeExceptionally(cause)
    }
}
