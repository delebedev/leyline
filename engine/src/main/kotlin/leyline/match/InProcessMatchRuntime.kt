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
    val onFrame: (ByteArray) -> Unit,
    val onClosed: () -> Unit = {},
    val onSeat2Frame: ((ByteArray) -> Unit)? = null,
)

interface MatchRuntime {
    fun launch(launch: MatchRuntimeLaunch): MatchRuntimeHandle
}

interface MatchRuntimeHandle {
    val response: RuntimeMatchLaunchResponse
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

    /** Temporarily stop delivery to the guest. Its next handshake resynchronizes its seat. */
    fun detachSeat(seat: Int): Unit = throw IllegalArgumentException("Seat $seat cannot detach from this handle")

    /** Read-only advice for this handle's current human-seat prompt. */
    fun copilotProposal(): CopilotProposal = unavailableCopilotProposal("copilot advice is unavailable for this runtime handle")

    /** Read-only advice for the human guest's current prompt in a two-player match. */
    fun guestCopilotProposal(): CopilotProposal = unavailableCopilotProposal("this runtime handle has no human guest")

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

/** Owns one in-process engine lifecycle per launched handle. */
class InProcessMatchRuntime(
    private val engineSettings: EngineSettings,
    private val coordinator: MatchCoordinator,
    private val cardRepository: CardRepository,
    puzzlesDir: File,
) : MatchRuntime {
    private val runtimeMatchConfigs = RuntimeMatchConfigRegistry()
    private val launchOwners = ConcurrentHashMap<String, Any>()
    private val puzzleLibrary = PuzzleLibrary(puzzlesDir)

    override fun launch(launch: MatchRuntimeLaunch): MatchRuntimeHandle {
        require(launch.config.humanVsHuman == (launch.onSeat2Frame != null)) { "Two human seats require two frame sinks" }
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
        private val registry = MatchRegistry()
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
            resultObserver = { if (seat != SeatId(2)) result.complete(it) },
            boundSeat = seat,
            tableSize = tableSize,
            boundMatchId = response.matchId.takeIf { seat != null },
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
            SeatId(seat).takeIf { launch.config.humanVsHuman || tableSize > 2 },
        )

        private val connection = playerConnection(1, launch.onFrame)
        private val guestConnection = launch.onSeat2Frame?.let { playerConnection(2, it) }

        private val companionSeat = RuntimeCompanionSeat({ openConnection(it) }, ::needsCompanionSeat)

        init {
            connection.opened()
            guestConnection?.opened()
        }

        override fun receive(payload: ByteArray) = receive(1, payload)

        override fun receive(
            seat: Int,
            payload: ByteArray,
        ) {
            require(seat == 1 || (seat == 2 && guestConnection != null)) { "Unavailable match seat: $seat" }
            val player = if (seat == 1) connection else checkNotNull(guestConnection)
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
                            if (guestConnection == null && tableSize == 2) {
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
            require(seat == 2 && guestConnection != null) { "Only a human guest may detach" }
            synchronized(lock) {
                if (!closed) guestConnection.pauseDelivery()
            }
        }

        override fun copilotProposal(): CopilotProposal =
            synchronized(lock) {
                when {
                    guestConnection != null -> unavailableCopilotProposal("copilot advice is unavailable in two-player matches")
                    closed -> unavailableCopilotProposal("match runtime handle is closed")
                    result.isDone -> unavailableCopilotProposal("match runtime handle is terminal")
                    else ->
                        registry.activeHumanSession()?.copilotProposal()
                            ?: unavailableCopilotProposal("match runtime handle is not connected")
                }
            }

        override fun guestCopilotProposal(): CopilotProposal =
            synchronized(lock) {
                when {
                    guestConnection == null -> unavailableCopilotProposal("this runtime handle has no human guest")
                    closed -> unavailableCopilotProposal("match runtime handle is closed")
                    result.isDone -> unavailableCopilotProposal("match runtime handle is terminal")
                    else ->
                        (registry.getPeer(response.matchId, SeatId(1)) as? MatchSession)?.copilotProposal()
                            ?: unavailableCopilotProposal("the guest is not connected")
                }
            }

        override fun close() {
            synchronized(lock) {
                if (closed) return
                closed = true
                if (guestConnection == null) {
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
            val spectating = config?.spectatorMode ?: engineSettings.spectatorMode
            return !puzzle && !spectating && config?.additionalAiDecks.isNullOrEmpty()
        }

        private fun removeConfig() {
            if (launchOwners.remove(response.matchId, owner)) runtimeMatchConfigs.remove(response.matchId)
        }
    }
}
