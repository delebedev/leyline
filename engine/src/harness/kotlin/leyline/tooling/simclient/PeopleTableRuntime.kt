package leyline.tooling.simclient

import com.google.protobuf.ByteString
import leyline.config.EngineSettings
import leyline.config.RuntimeMatchConfig
import leyline.copilot.CopilotProposal
import leyline.domain.deck.DeckSource
import leyline.domain.service.MatchCoordinator
import leyline.game.data.CardRepository
import leyline.match.InProcessMatchRuntime
import leyline.match.MatchRuntimeLaunch
import leyline.tooling.headless.clientMessage
import wotc.mtgo.gre.external.messaging.Messages.AuthenticateRequest
import wotc.mtgo.gre.external.messaging.Messages.ClientMessageType
import wotc.mtgo.gre.external.messaging.Messages.ClientToGREMessage
import wotc.mtgo.gre.external.messaging.Messages.ClientToMatchDoorConnectRequest
import wotc.mtgo.gre.external.messaging.Messages.ClientToMatchServiceMessage
import wotc.mtgo.gre.external.messaging.Messages.ClientToMatchServiceMessageType
import wotc.mtgo.gre.external.messaging.Messages.ConnectReq
import wotc.mtgo.gre.external.messaging.Messages.MatchServiceToClientMessage
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** One frame as [seat] received it, on that seat's [connection] number. */
internal data class DeliveredFrame(
    val seat: Int,
    val connection: Int,
    val message: MatchServiceToClientMessage,
)

/** A match as the people at it reach it: messages in, answers out, connections made and lost. */
internal interface PeopleTable : AutoCloseable {
    fun nextFrame(waitMs: Long): DeliveredFrame?

    /** Whether [frame] came on the connection its seat has now; a client that lost its connection never reads the rest. */
    fun isCurrent(frame: DeliveredFrame): Boolean

    fun advice(seat: Int): CopilotProposal

    fun connect(seat: Int)

    /** The seat's connection is lost: it reads nothing more until it connects again. */
    fun disconnect(seat: Int)

    fun concede(seat: Int)

    fun answer(
        seat: Int,
        message: ClientToGREMessage,
    )

    fun engineThread(): Thread?

    /** Where the engine thread is right now, innermost call first. */
    fun enginePosition(): String
}

/**
 * One Commander match on [InProcessMatchRuntime] and the byte connection of each person at it. This
 * is the only place that names the runtime's launch, delivery, detach and advice calls.
 */
internal class PeopleTableRuntime(
    private val matchId: String,
    decks: List<String>,
    people: List<Int>,
    seed: Long,
    engineSettings: EngineSettings,
    cardRepository: CardRepository,
) : PeopleTable {
    private val requestId = AtomicInteger()
    private val frames = LinkedBlockingQueue<DeliveredFrame>()
    private val connections = people.associateWith { AtomicInteger() }

    /** One game runs at a time, but the engine thread of a match that timed out can outlive it. */
    private val earlierThreads = engineThreads()

    private val handle =
        InProcessMatchRuntime(engineSettings, MatchCoordinator.NOOP, cardRepository, File("data/puzzles"))
            .launch(launchFor(decks, people, seed))

    private fun launchFor(
        decks: List<String>,
        people: List<Int>,
        seed: Long,
    ): MatchRuntimeLaunch =
        MatchRuntimeLaunch(
            RuntimeMatchConfig(
                matchId,
                DeckSource.ForgeText(decks[0]),
                DeckSource.ForgeText(decks[1]),
                "commander",
                seed,
                additionalAiDecks = decks.drop(2).map { DeckSource.ForgeText(it) },
                people = people.toSet(),
            ),
            onFrame = { deliver(1, it) },
            onGuestFrame = ::deliver,
        )

    private fun deliver(
        seat: Int,
        frame: ByteArray,
    ) {
        frames += DeliveredFrame(seat, connections.getValue(seat).get(), MatchServiceToClientMessage.parseFrom(frame))
    }

    override fun nextFrame(waitMs: Long): DeliveredFrame? = frames.poll(waitMs, TimeUnit.MILLISECONDS)

    override fun isCurrent(frame: DeliveredFrame): Boolean = frame.connection == connections.getValue(frame.seat).get()

    override fun advice(seat: Int): CopilotProposal = handle.copilotProposal(seat)

    override fun connect(seat: Int) {
        val hello = AuthenticateRequest.newBuilder().setClientId("simclient-$seat").build()
        send(seat, ClientToMatchServiceMessageType.AuthenticateRequest_f487, hello.toByteString())
        val connect =
            clientMessage(ClientMessageType.ConnectReq_097b) {
                systemSeatId = seat
                connectReq = ConnectReq.getDefaultInstance()
            }
        val door =
            ClientToMatchDoorConnectRequest
                .newBuilder()
                .setMatchId(matchId)
                .setClientToGreMessageBytes(connect.toByteString())
                .build()
        send(seat, ClientToMatchServiceMessageType.ClientToMatchDoorConnectRequest_f487, door.toByteString())
    }

    override fun disconnect(seat: Int) {
        handle.detachSeat(seat)
        connections.getValue(seat).incrementAndGet()
    }

    override fun concede(seat: Int) = answer(seat, clientMessage(ClientMessageType.ConcedeReq_097b))

    override fun answer(
        seat: Int,
        message: ClientToGREMessage,
    ) = send(
        seat,
        ClientToMatchServiceMessageType.ClientToGremessage,
        message
            .toBuilder()
            .setSystemSeatId(seat)
            .build()
            .toByteString(),
    )

    private fun send(
        seat: Int,
        type: ClientToMatchServiceMessageType,
        payload: ByteString,
    ) = handle.receive(
        seat,
        ClientToMatchServiceMessage
            .newBuilder()
            .setRequestId(requestId.incrementAndGet())
            .setClientToMatchServiceMessageType(type)
            .setPayload(payload)
            .build()
            .toByteArray(),
    )

    override fun engineThread(): Thread? = (engineThreads() - earlierThreads).firstOrNull()

    override fun enginePosition(): String =
        engineThread()
            ?.let { thread ->
                "${thread.name}: " +
                    thread.stackTrace
                        .filter { it.className.startsWith("forge.") || it.className.startsWith("leyline.") }
                        .take(ENGINE_FRAMES)
                        .joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
            } ?: "no engine thread"

    override fun close() = handle.close()

    private companion object {
        const val ENGINE_FRAMES = 12

        fun engineThreads(): Set<Thread> = Thread.getAllStackTraces().keys.filterTo(mutableSetOf()) { it.name.startsWith("Game loop") }
    }
}
