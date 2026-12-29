package leyline.match

import leyline.bridge.handoff.RuntimeHorizonMode
import leyline.bridge.types.SeatId
import leyline.config.EngineSettings
import leyline.domain.deck.DeckSource
import leyline.domain.service.MatchCoordinator
import leyline.game.data.CardRepository
import leyline.game.state.GameBridge
import org.slf4j.LoggerFactory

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
    private val resolveSeatDecks: () -> List<DeckSource>,
    private val resolveGameVariant: () -> String?,
    private val resolveSeed: () -> Long?,
    private val resolvePeople: () -> Set<SeatId>,
    private val onLocalPlayerConnected: (GameBridge) -> Unit,
    private val onLoopCrash: (Throwable) -> Unit,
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
        val people = resolvePeople()
        require(people.size <= 1 || !attempt.familiar) { "Matches between people do not accept Familiar observers" }
        val gameVariant = resolveGameVariant()
        val match =
            registry.getOrCreateMatch(attempt.matchId) {
                val bridge =
                    GameBridge(
                        matchId = attempt.matchId,
                        runtimeHorizonMode = RuntimeHorizonMode.Observed,
                        engineSettings = engineSettings,
                        cardRepository = cardRepository,
                        onLoopCrash = onLoopCrash,
                    )
                Match(attempt.matchId, bridge).also { newMatch ->
                    // Start the game at match creation (once — CAS-guarded) so both
                    // client connections see a running game and just send their
                    // bundles. Mirrors the non-spectator flow; avoids two connects
                    // racing to start it.
                    val decks = resolveSeatDecks()
                    if (people.isEmpty()) {
                        newMatch.startAiVsAi(
                            seed = resolveSeed(),
                            decks = decks,
                            variant = gameVariant,
                            beforeStart = newMatch.observerStart::holdGame,
                        )
                    } else {
                        newMatch.start(
                            seed = resolveSeed(),
                            decks = decks,
                            variant = gameVariant,
                            people = people,
                        )
                    }
                }
            }
        val bridge = match.bridge
        if (people.isEmpty()) {
            connectSpectator(attempt, match)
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
    ) {
        // The game waits before it starts until a connection has sent its initial
        // bundle; a connection that comes later joins a running game.
        // Only the primary streams gameplay.
        val spectator = createSpectatorSession(match.bridge)
        sendRoomState()
        match.observerStart.whileGameHeld { sendInitialBundle() }
        if (!attempt.familiar) spectator.startPump()
    }
}
