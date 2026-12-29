package leyline.match

import com.google.protobuf.InvalidProtocolBufferException
import leyline.bridge.types.SeatId
import leyline.config.EngineSettings
import leyline.config.RuntimeMatchConfig
import leyline.config.RuntimeMatchConfigRegistry
import leyline.config.RuntimeMatchLaunchResponse
import leyline.copilot.CopilotProposal
import leyline.domain.service.MatchCoordinator
import leyline.game.data.CardRepository
import leyline.game.generator.PuzzleLibrary
import leyline.game.generator.PuzzleSource
import leyline.infra.MatchOutput
import org.slf4j.LoggerFactory
import wotc.mtgo.gre.external.messaging.Messages.ClientToMatchServiceMessage
import wotc.mtgo.gre.external.messaging.Messages.MatchServiceToClientMessage
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap

private val runtimeLog = LoggerFactory.getLogger("leyline.match.InProcessMatchRuntime")

data class MatchRuntimeLaunch(
    val config: RuntimeMatchConfig,
    /** Frames for seat 1. */
    val onFrame: (ByteArray) -> Unit,
    val onClosed: () -> Unit = {},
    /** Frames for a person in seat 2, when no other guest plays. */
    val onSeat2Frame: ((ByteArray) -> Unit)? = null,
    /** Frames for every person beyond seat 1, with the seat each belongs to. */
    val onGuestFrame: ((seat: Int, frame: ByteArray) -> Unit)? = onSeat2Frame?.let { sink -> { _, frame -> sink(frame) } },
)

interface MatchRuntime {
    fun launch(launch: MatchRuntimeLaunch): MatchRuntimeHandle
}

interface MatchRuntimeHandle {
    val response: RuntimeMatchLaunchResponse

    /**
     * Completes once: with the result of a finished match, or exceptionally when the match broke and cannot
     * go on, also when nobody sent anything, because its engine loop crashed. [close] alone does not complete it.
     */
    val result: CompletionStage<MatchResultObservation>

    val receiveDiagnostic: MatchReceiveDiagnostic? get() = null

    fun receive(payload: ByteArray)

    fun receive(
        seat: Int,
        payload: ByteArray,
    ) {
        require(seat == 1) { "Only seat 1 is available" }
        receive(payload)
    }

    /** Temporarily stop delivery to a guest. Its next handshake resynchronizes its seat. */
    fun detachSeat(seat: Int): Unit = throw IllegalArgumentException("Seat $seat cannot detach from this handle")

    /** Read-only advice for the current prompt of the person in seat 1. */
    fun copilotProposal(): CopilotProposal = unavailableCopilotProposal("copilot advice is unavailable for this runtime handle")

    /** Read-only advice for the current prompt of the person in [seat], at a table of any size. */
    fun copilotProposal(seat: Int): CopilotProposal = unavailableCopilotProposal("seat $seat has no copilot advice", seat = seat)

    /** Read-only advice for the person in seat 2 of a match between people. */
    fun guestCopilotProposal(): CopilotProposal = copilotProposal(2)

    fun close()
}

internal fun unavailableCopilotProposal(
    reason: String,
    prompt: wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage? = null,
    seat: Int = 1,
): CopilotProposal =
    CopilotProposal(
        intent = "unrealizable",
        promptType = prompt?.type?.name ?: "PromptReq",
        seat = seat,
        promptKey = prompt?.let { "${it.gameStateId}:${it.msgId}" },
        gameStateId = prompt?.gameStateId,
        respId = prompt?.msgId,
        reason = reason,
    )

private const val STALE_PROMPT = "stale prompt: "

/** No advice, because the engine is no longer waiting for an answer to [prompt]; what it asks next is a new prompt. */
internal fun staleCopilotProposal(
    reason: String,
    prompt: wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage,
    seat: Int,
): CopilotProposal = unavailableCopilotProposal(STALE_PROMPT + reason, prompt, seat)

internal val CopilotProposal.isStale: Boolean get() = reason.orEmpty().startsWith(STALE_PROMPT)

/** Owns one in-process engine lifecycle per launched handle. */
class InProcessMatchRuntime internal constructor(
    private val engineSettings: EngineSettings,
    private val coordinator: MatchCoordinator,
    private val cardRepository: CardRepository,
    puzzlesDir: File,
    private val newRegistry: () -> MatchRegistry,
) : MatchRuntime {
    constructor(
        engineSettings: EngineSettings,
        coordinator: MatchCoordinator,
        cardRepository: CardRepository,
        puzzlesDir: File,
    ) : this(engineSettings, coordinator, cardRepository, puzzlesDir, ::MatchRegistry)

    private val runtimeMatchConfigs = RuntimeMatchConfigRegistry()
    private val launchOwners = ConcurrentHashMap<String, Any>()
    private val puzzleLibrary = PuzzleLibrary(puzzlesDir)

    override fun launch(launch: MatchRuntimeLaunch): MatchRuntimeHandle {
        val guests = launch.config.people - 1
        require(guests.isEmpty() == (launch.onGuestFrame == null)) { "A match has a guest frame sink exactly when guests play" }
        require(launch.onSeat2Frame == null || guests == setOf(2)) { "Guests beyond seat 2 require onGuestFrame" }
        val tableSize =
            with(launch.config) {
                val definition = puzzleDefinition ?: puzzle?.let(puzzleLibrary::find)
                definition?.let(PuzzleSource::playerCount) ?: (2 + additionalAiDecks.size)
            }
        val response = runtimeMatchConfigs.configure(launch.config)
        val owner = Any()
        launchOwners[response.matchId] = owner
        val result = CompletableFuture<MatchResultObservation>()
        return Handle(response, result, launch, owner, tableSize)
    }

    private inner class Handle(
        override val response: RuntimeMatchLaunchResponse,
        override val result: CompletableFuture<MatchResultObservation>,
        private val launch: MatchRuntimeLaunch,
        private val owner: Any,
        private val tableSize: Int,
    ) : MatchRuntimeHandle {
        private val lock = Any()
        private val receiveProbe = MatchReceiveProbe()
        override val receiveDiagnostic get() = receiveProbe.snapshot()
        private val registry = newRegistry()
        private var closed = false

        private fun openConnection(
            output: MatchOutput,
            seat: SeatId? = null,
        ) = MatchConnection(
            registry = registry,
            output = output,
            engineSettings = engineSettings,
            puzzleLibrary = puzzleLibrary,
            coordinator = coordinator,
            cardRepository = cardRepository,
            runtimeMatchConfigs = runtimeMatchConfigs,
            resultObserver = { if (seat == null || seat == SeatId(1)) result.complete(it) },
            boundSeat = seat,
            tableSize = tableSize,
            boundMatchId = response.matchId.takeIf { seat != null },
            onLoopCrash = { result.completeExceptionally(it) },
        )

        private fun playerConnection(
            seat: Int,
            onFrame: (ByteArray) -> Unit,
        ) = openConnection(
            object : MatchOutput {
                override fun send(message: MatchServiceToClientMessage) =
                    MatchReceiveProbe.inPhase(MatchReceivePhase.OutputDelivery) { onFrame(message.toByteArray()) }

                override fun close() = MatchReceiveProbe.inPhase(MatchReceivePhase.OutputDelivery) { launch.onClosed() }
            },
            SeatId(seat).takeIf { launch.config.people.size > 1 || tableSize > 2 },
        )

        private val connection = playerConnection(1, launch.onFrame)
        private val guests =
            (launch.config.people - 1).associateWith { seat ->
                playerConnection(seat) { frame -> checkNotNull(launch.onGuestFrame)(seat, frame) }
            }

        private val companionSeat = RuntimeCompanionSeat({ openConnection(it) }, ::needsCompanionSeat)

        init {
            connection.opened()
            guests.values.forEach { it.opened() }
        }

        override fun receive(payload: ByteArray) = receive(1, payload)

        override fun receive(
            seat: Int,
            payload: ByteArray,
        ) {
            val player = requireNotNull(if (seat == 1) connection else guests[seat]) { "Unavailable match seat: $seat" }
            receiveProbe.observe {
                val inbound =
                    try {
                        ClientToMatchServiceMessage.parseFrom(payload)
                    } catch (_: InvalidProtocolBufferException) {
                        return@observe
                    }
                MatchReceiveProbe.inPhase(MatchReceivePhase.LockWait) {
                    synchronized(lock) {
                        if (closed) return@inPhase
                        runCatching {
                            MatchReceiveProbe.inPhase(MatchReceivePhase.ActionProcessing) { player.receive(inbound) }
                            if (guests.isEmpty() && tableSize == 2) {
                                MatchReceiveProbe.inPhase(MatchReceivePhase.Companion) { companionSeat.follow(inbound) }
                            }
                        }.onFailure { error ->
                            runtimeLog.error("GRE engine error while handling client message", error)
                            closed = true
                            result.completeExceptionally(error)
                            player.failed(error)
                            companionSeat.close()
                            removeConfig()
                        }
                    }
                }
                Unit
            }
        }

        override fun detachSeat(seat: Int) {
            val guest = requireNotNull(guests[seat]) { "Only a human guest may detach" }
            synchronized(lock) {
                if (!closed) guest.pauseDelivery()
            }
        }

        override fun copilotProposal(): CopilotProposal = copilotProposal(1)

        override fun copilotProposal(seat: Int): CopilotProposal =
            synchronized(lock) {
                when {
                    seat !in launch.config.people -> super.copilotProposal(seat)
                    closed -> unavailableCopilotProposal("match runtime handle is closed", seat = seat)
                    result.isDone -> unavailableCopilotProposal("match runtime handle is terminal", seat = seat)
                    else ->
                        (registry.getConnection(response.matchId, SeatId(seat))?.session as? MatchSession)?.copilotProposal()
                            ?: unavailableCopilotProposal("seat $seat is not connected", seat = seat)
                }
            }

        override fun close() {
            synchronized(lock) {
                if (closed) return
                closed = true
                if (guests.isEmpty()) {
                    connection.disconnected()
                } else {
                    registry.teardownMatch(response.matchId, MatchTeardownReason.Disconnect)
                }
                companionSeat.close()
                removeConfig()
            }
        }

        private fun needsCompanionSeat(matchId: String): Boolean {
            val config = runtimeMatchConfigs.get(matchId)
            val puzzle = !config?.puzzle.isNullOrBlank() || config?.puzzleDefinition != null
            val watched = config?.people?.isEmpty() ?: engineSettings.spectatorMode
            return !puzzle && !watched
        }

        private fun removeConfig() {
            if (launchOwners.remove(response.matchId, owner)) runtimeMatchConfigs.remove(response.matchId)
        }
    }
}
