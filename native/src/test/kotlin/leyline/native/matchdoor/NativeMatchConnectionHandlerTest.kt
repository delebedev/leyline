package leyline.native.matchdoor

import com.google.protobuf.ByteString
import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeStrictlyIncreasing
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelOutboundHandlerAdapter
import io.netty.channel.ChannelPromise
import io.netty.channel.MultiThreadIoEventLoopGroup
import io.netty.channel.local.LocalChannel
import io.netty.channel.local.LocalIoHandler
import leyline.bridge.bootstrap.GameBootstrap
import leyline.config.EngineSettings
import leyline.config.PuzzleDefinition
import leyline.config.RuntimeMatchConfig
import leyline.config.RuntimeMatchConfigRegistry
import leyline.game.data.ForgeCardRepository
import leyline.game.generator.PuzzleLibrary
import leyline.infra.MatchOutput
import leyline.match.MatchConnection
import leyline.match.MatchRegistry
import leyline.match.MatchTeardownReason
import leyline.native.NativeTag
import wotc.mtgo.gre.external.messaging.Messages.AuthenticateRequest
import wotc.mtgo.gre.external.messaging.Messages.ClientMessageType
import wotc.mtgo.gre.external.messaging.Messages.ClientToGREMessage
import wotc.mtgo.gre.external.messaging.Messages.ClientToMatchDoorConnectRequest
import wotc.mtgo.gre.external.messaging.Messages.ClientToMatchServiceMessage
import wotc.mtgo.gre.external.messaging.Messages.ClientToMatchServiceMessageType
import wotc.mtgo.gre.external.messaging.Messages.ConnectReq
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.MatchServiceToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.SetSettingsReq
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Client messages that reach a real match while its delivery thread is still sending the opponent's turn. */
class NativeMatchConnectionHandlerTest :
    FunSpec({
        tags(NativeTag)

        beforeSpec { GameBootstrap.initializeCardDatabase(quiet = true) }

        test("conceding during playback delivers the older states first and the match result last") {
            PlaybackMatch("concede-during-playback").use { match ->
                match.sendDuringPlayback(ClientToGREMessage.newBuilder().setType(ClientMessageType.ConcedeReq_097b))
                match.awaitWritten("the match result") { it.isMatchResult() }

                assertSoftly {
                    match.shouldHaveWrittenInOrder()
                    match.written
                        .last()
                        .isMatchResult()
                        .shouldBeTrue()
                    match.written.count { it.isMatchResult() } shouldBe 1
                }
            }
        }

        test("a settings change during playback is answered after the older states") {
            PlaybackMatch("settings-during-playback").use { match ->
                match.sendDuringPlayback(
                    ClientToGREMessage
                        .newBuilder()
                        .setType(ClientMessageType.SetSettingsReq_097b)
                        .setSetSettingsReq(SetSettingsReq.getDefaultInstance()),
                )
                match.awaitWritten("the settings response") { message -> message.gre().any { it.hasSetSettingsResp() } }

                match.shouldHaveWrittenInOrder()
            }
        }
    })

/**
 * A puzzle match behind [NativeMatchConnectionHandler] on a one-thread event loop.
 *
 * The player never answers, so the first priority window times out and the delivery thread sends what follows.
 * That thread is held inside its first send, with the session lock, until [sendDuringPlayback] releases it.
 */
private class PlaybackMatch(
    private val matchId: String,
) : AutoCloseable {
    val written = CopyOnWriteArrayList<MatchServiceToClientMessage>()
    private val heldFrame = AtomicReference<MatchServiceToClientMessage>()
    private val holding = CountDownLatch(1)
    private val release = CountDownLatch(1)
    private val registry = MatchRegistry()
    private val group = MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory())
    private val channel = LocalChannel()

    init {
        val configs = RuntimeMatchConfigRegistry()
        configs.put(RuntimeMatchConfig(matchId, puzzleDefinition = PuzzleDefinition(matchId, PUZZLE)))
        group.register(channel).sync()
        channel
            .pipeline()
            .addLast(
                object : ChannelOutboundHandlerAdapter() {
                    override fun write(
                        ctx: ChannelHandlerContext,
                        msg: Any,
                        promise: ChannelPromise,
                    ) {
                        written += msg as MatchServiceToClientMessage
                        promise.setSuccess()
                    }
                },
            ).addLast(
                NativeMatchConnectionHandler { output ->
                    MatchConnection(
                        registry = registry,
                        output = HoldingOutput(output),
                        engineSettings = EngineSettings(seed = 42L, bridgeTimeoutMs = 500L, aiSpeed = 0.0),
                        puzzleLibrary = PuzzleLibrary(File("unused")),
                        cardRepository = ForgeCardRepository.open(),
                        runtimeMatchConfigs = configs,
                    )
                },
            )
        receive(
            ClientToMatchServiceMessageType.AuthenticateRequest_f487,
            AuthenticateRequest
                .newBuilder()
                .setClientId("player")
                .setPlayerName("player")
                .build()
                .toByteString(),
        )
        val connect =
            ClientToGREMessage
                .newBuilder()
                .setSystemSeatId(1)
                .setType(ClientMessageType.ConnectReq_097b)
                .setConnectReq(ConnectReq.getDefaultInstance())
        receive(
            ClientToMatchServiceMessageType.ClientToMatchDoorConnectRequest_f487,
            ClientToMatchDoorConnectRequest
                .newBuilder()
                .setMatchId(matchId)
                .setClientToGreMessageBytes(connect.build().toByteString())
                .build()
                .toByteString(),
        )
    }

    /** Delivers [message] to the handler while the delivery thread holds the session lock mid-send. */
    fun sendDuringPlayback(message: ClientToGREMessage.Builder) {
        check(holding.await(30, TimeUnit.SECONDS)) { "The delivery thread sent nothing" }
        val loopThread = AtomicReference<Thread>()
        channel.eventLoop().submit { loopThread.set(Thread.currentThread()) }.sync()
        receive(ClientToMatchServiceMessageType.ClientToGremessage, message.setSystemSeatId(1).build().toByteString())
        awaitUntil("the event loop to wait for the session lock") { loopThread.get().state == Thread.State.BLOCKED }
        release.countDown()
    }

    /** Waits for a matching message and for every write already queued on the event loop. */
    fun awaitWritten(
        what: String,
        predicate: (MatchServiceToClientMessage) -> Boolean,
    ) {
        awaitUntil(what) { written.any(predicate) }
        channel.eventLoop().submit {}.sync()
    }

    fun shouldHaveWrittenInOrder() {
        val gre = written.flatMap { it.gre() }
        written shouldContain heldFrame.get()
        gre.map { it.msgId }.shouldBeStrictlyIncreasing()
        gre.filter { it.hasGameStateMessage() }.map { it.gameStateMessage.gameStateId }.shouldBeStrictlyIncreasing()
    }

    override fun close() {
        release.countDown()
        registry.teardownMatch(matchId, MatchTeardownReason.Disconnect)
        group.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync()
    }

    private fun receive(
        type: ClientToMatchServiceMessageType,
        payload: ByteString,
    ) {
        channel.pipeline().fireChannelRead(
            ClientToMatchServiceMessage
                .newBuilder()
                .setClientToMatchServiceMessageType(type)
                .setPayload(payload)
                .build(),
        )
    }

    private inner class HoldingOutput(
        private val output: MatchOutput,
    ) : MatchOutput {
        override fun send(message: MatchServiceToClientMessage) {
            if (Thread.currentThread().name.startsWith("match-runtime-delivery") && heldFrame.compareAndSet(null, message)) {
                holding.countDown()
                check(release.await(30, TimeUnit.SECONDS)) { "The delivery thread was never released" }
            }
            output.send(message)
        }

        override fun close() = output.close()
    }
}

private fun MatchServiceToClientMessage.gre(): List<GREToClientMessage> = greToClientEvent.greToClientMessagesList

private fun MatchServiceToClientMessage.isMatchResult(): Boolean = matchGameRoomStateChangedEvent.gameRoomInfo.hasFinalMatchResult()

private fun awaitUntil(
    what: String,
    condition: () -> Boolean,
) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
    while (!condition()) {
        check(System.nanoTime() < deadline) { "Timed out waiting for $what" }
        Thread.onSpinWait()
    }
}

private val PUZZLE =
    """
    [metadata]
    Name:Opponent turn
    Goal:Survive
    Turns:5
    Difficulty:Easy
    Description:The player passes and the opponent plays out a turn.

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanhand=Lightning Bolt
    humanbattlefield=Mountain
    humanlibrary=Forest;Forest;Forest;Forest;Forest;Forest
    aihand=Forest;Runeclaw Bear
    aibattlefield=Forest;Forest
    ailibrary=Forest;Forest;Forest;Forest;Forest;Forest
    """.trimIndent()
