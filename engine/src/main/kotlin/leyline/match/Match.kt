package leyline.match

import leyline.domain.deck.DeckSource
import leyline.game.state.GameBridge
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicReference

/** Lifecycle states for a match. */
enum class MatchState { WAITING, RUNNING, FINISHED }

/**
 * Owns the full lifecycle of a single game match.
 * Tracks state (WAITING → RUNNING → FINISHED) and provides deterministic teardown via [close].
 */
class Match(
    val matchId: String,
    val bridge: GameBridge,
) {
    private val log = LoggerFactory.getLogger(Match::class.java)
    private val stateRef = AtomicReference(MatchState.WAITING)

    /** Holds an AI-vs-AI game before it starts until an observer has its initial bundle. */
    internal val observerStart = ObserverStart()

    /** Current lifecycle state. */
    val state: MatchState get() = stateRef.get()

    /** Optional callback fired on every state transition. Volatile for JMM visibility. */
    @Volatile var onStateChanged: ((MatchState) -> Unit)? = null

    fun start(
        seed: Long? = null,
        deckList: String? = null,
        deckList1: String? = null,
        deckList2: String? = null,
        variant: String? = null,
    ) = startOwned {
        bridge.start(seed, deckList, deckList1, deckList2, variant)
        markStarted()
    }

    fun start(
        seed: Long? = null,
        deck1: DeckSource,
        deck2: DeckSource,
        variant: String? = null,
    ) = start(seed, listOf(deck1, deck2), variant)

    fun start(
        seed: Long?,
        decks: List<DeckSource>,
        variant: String?,
    ) = startOwned {
        bridge.start(seed, decks, variant)
        markStarted()
    }

    /** Startup can fail before the registry owns this match. */
    private inline fun startOwned(start: () -> Unit) {
        if (stateRef.get() != MatchState.WAITING) return
        try {
            start()
        } catch (failure: InterruptedException) {
            Thread.interrupted()
            closeFailedStart(failure, interrupted = true)
            throw failure
        } catch (failure: Throwable) {
            closeFailedStart(failure, interrupted = Thread.interrupted())
            throw failure
        }
    }

    private fun closeFailedStart(
        failure: Throwable,
        interrupted: Boolean,
    ) {
        try {
            close()
        } catch (cleanupFailure: Throwable) {
            if (cleanupFailure !== failure) failure.addSuppressed(cleanupFailure)
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    fun startHumanVsHuman(
        seed: Long? = null,
        deck1: DeckSource,
        deck2: DeckSource,
        variant: String? = null,
    ) {
        startOwned {
            bridge.startHumanVsHuman(seed, deck1, deck2, variant)
            markStarted()
        }
    }

    @Synchronized
    fun startAiVsAi(
        seed: Long? = null,
        deckList: String? = null,
        deckList1: String? = null,
        deckList2: String? = null,
        variant: String? = null,
        beforeStart: Runnable? = null,
    ) {
        if (stateRef.get() != MatchState.WAITING) return
        bridge.startAiVsAi(seed, deckList, deckList1, deckList2, variant, beforeStart)
        markStarted()
    }

    @Synchronized
    fun startAiVsAi(
        seed: Long? = null,
        deck1: DeckSource,
        deck2: DeckSource,
        variant: String? = null,
        beforeStart: Runnable? = null,
    ) {
        if (stateRef.get() != MatchState.WAITING) return
        bridge.startAiVsAi(seed, deck1, deck2, variant, beforeStart)
        markStarted()
    }

    private fun markStarted() {
        if (stateRef.compareAndSet(MatchState.WAITING, MatchState.RUNNING)) {
            log
                .atInfo()
                .addKeyValue("event", "match.started")
                .addKeyValue("match_id", matchId)
                .log("Match started")
            onStateChanged?.invoke(MatchState.RUNNING)
        }
    }

    /**
     * Idempotent teardown: transitions to FINISHED, deterministically tears down
     * heavyweight resources (EventBus, game loop), then clears per-seat bridge state.
     * Safe to call from any thread, multiple times.
     */
    fun close() {
        val prev = stateRef.getAndSet(MatchState.FINISHED)
        if (prev == MatchState.FINISHED) return // already closed
        bridge.shutdown()
        onStateChanged?.invoke(MatchState.FINISHED)
    }
}
