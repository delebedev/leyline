package leyline.match

import leyline.bridge.handoff.RuntimeHorizonMode
import leyline.config.EngineSettings
import leyline.domain.deck.DeckSource
import leyline.domain.service.MatchCoordinator
import leyline.game.data.CardRepository
import leyline.game.state.GameBridge
import org.slf4j.LoggerFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal data class ConnectAttempt(
    val matchId: String,
    val seatId: Int,
    val familiar: Boolean,
)

@Suppress("LongParameterList")
internal class MatchConnectFlow(
    private val registry: MatchRegistry,
    private val engineSettings: EngineSettings,
    private val coordinator: MatchCoordinator?,
    private val cardRepository: CardRepository,
    private val puzzleHandler: PuzzleHandler,
    private val createMatchSession: (GameBridge) -> MatchSession,
    private val createFamiliarSession: () -> FamiliarSession,
    private val createSpectatorSession: (GameBridge) -> SpectatorSession,
    private val sendRoomState: () -> Unit,
    private val sendInitialBundle: () -> Unit,
    private val resolveSeatDecks: () -> Pair<DeckSource, DeckSource>,
    private val resolveGameVariant: () -> String?,
    private val resolveSeed: () -> Long?,
    private val isSpectatorMode: () -> Boolean,
    private val onLocalPlayerConnected: (GameBridge) -> Unit,
) {
    private val log = LoggerFactory.getLogger(MatchConnectFlow::class.java)

    fun onConnect(attempt: ConnectAttempt) {
        val eventName = coordinator?.selectedEventName
        if (eventName != null) log.info("Match Door: event={}", eventName)

        // Evict stale bridges from previous matches and reset debug collectors.
        val evicted = registry.evictStale(attempt.matchId)
        if (evicted.isNotEmpty()) {
            log.info("Match Door: evicted {} stale match(es)", evicted.size)
        }

        if (puzzleHandler.isPuzzleMatch(attempt.matchId)) {
            connectPuzzle(attempt)
        } else {
            connectConstructed(attempt)
        }
    }

    private fun connectPuzzle(attempt: ConnectAttempt) {
        sendRoomState()
        if (attempt.familiar) {
            log.info("Match Door: puzzle mode, familiar (seat {}) connected — no-op", attempt.seatId)
            return
        }
        val bridge = puzzleHandler.getOrCreatePuzzleBridge(attempt.matchId)
        val ms = createMatchSession(bridge)
        puzzleHandler.sendPuzzleInitialBundle(ms, attempt.matchId, attempt.seatId)
    }

    private fun connectConstructed(attempt: ConnectAttempt) {
        // Constructed mode: normal local player + built-in AI flow.
        val gameVariant = resolveGameVariant()
        val observerStart = ObserverStart()
        val match =
            registry.getOrCreateMatch(attempt.matchId) {
                val bridge =
                    GameBridge(
                        matchId = attempt.matchId,
                        bridgeTimeoutMs = engineSettings.bridgeTimeoutMs,
                        promptFailsafeMs = engineSettings.promptFailsafeMs,
                        runtimeHorizonMode = RuntimeHorizonMode.Observed,
                        engineSettings = engineSettings,
                        cardRepository = cardRepository,
                    )
                observerStart.created = true
                Match(attempt.matchId, bridge).also { newMatch ->
                    // Start the game at match creation (once — CAS-guarded) so both
                    // client connections see a running game and just send their
                    // bundles. Mirrors the non-spectator flow; avoids two connects
                    // racing to start it.
                    val decks = resolveSeatDecks()
                    if (isSpectatorMode()) {
                        newMatch.startAiVsAi(
                            seed = resolveSeed(),
                            deck1 = decks.first,
                            deck2 = decks.second,
                            variant = gameVariant,
                            startGameHook = observerStart::holdGame,
                        )
                    } else {
                        newMatch.start(
                            seed = resolveSeed(),
                            deck1 = decks.first,
                            deck2 = decks.second,
                            variant = gameVariant,
                        )
                    }
                }
            }
        val bridge = match.bridge
        if (isSpectatorMode()) {
            connectSpectator(attempt, match, observerStart)
        } else if (attempt.familiar) {
            createFamiliarSession()
            sendRoomState()
            sendInitialBundle()
        } else {
            onLocalPlayerConnected(bridge)
        }
    }

    private fun connectSpectator(
        attempt: ConnectAttempt,
        match: Match,
        observerStart: ObserverStart,
    ) {
        // The connection that created the match sends its initial bundle while the
        // game waits after the opening hands; a later connection joins a running game.
        // Only the primary streams gameplay.
        val spectator = createSpectatorSession(match.bridge)
        sendRoomState()
        observerStart.whileGameHeld { sendInitialBundle() }
        if (!attempt.familiar) spectator.startPump()
    }
}

/**
 * Holds an AI-vs-AI game at Forge's start-game hook, after the opening hands and
 * before the first turn, while the observer that created the match sends its
 * initial bundle. The bundle then shows the same state on every run, and the
 * random values it draws from Forge's shared generator come at the same point
 * in the game's sequence, so a seeded game plays the same however fast the
 * machine is. Each wait is bounded so a failed start or connect never hangs.
 */
private class ObserverStart {
    private val held = CountDownLatch(1)
    private val released = CountDownLatch(1)

    /** Whether this connection created the match, and so holds its start. */
    var created = false

    /** Game thread: wait for the observer's initial bundle. */
    fun holdGame() {
        held.countDown()
        released.await(WAIT_SECONDS, TimeUnit.SECONDS)
    }

    /** Connect thread: run [send] while the game is held, or after the game ended or never reached the hook. */
    fun whileGameHeld(send: () -> Unit) {
        if (!created) return send()
        held.await(WAIT_SECONDS, TimeUnit.SECONDS)
        try {
            send()
        } finally {
            released.countDown()
        }
    }

    private companion object {
        const val WAIT_SECONDS = 30L
    }
}
