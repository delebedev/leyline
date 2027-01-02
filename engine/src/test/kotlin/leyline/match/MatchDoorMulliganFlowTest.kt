package leyline.match

import com.google.common.eventbus.Subscribe
import com.google.protobuf.ByteString
import forge.game.event.GameEventPlayerPriority
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelOutboundHandlerAdapter
import io.netty.channel.ChannelPromise
import io.netty.channel.embedded.EmbeddedChannel
import leyline.IntegrationTag
import leyline.bridge.bootstrap.GameBootstrap
import leyline.bridge.types.SeatId
import leyline.config.EngineSettings
import leyline.config.RuntimeMatchConfig
import leyline.config.RuntimeMatchConfigRegistry
import leyline.domain.DeckCard
import leyline.domain.deck.DeckCards
import leyline.domain.deck.DeckSource
import leyline.domain.service.MatchCoordinator
import leyline.game.mapping.ZoneIds
import leyline.testkit.ProtocolContract
import leyline.testkit.TestCardRegistry
import leyline.testkit.detailInt
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.AuthenticateRequest
import wotc.mtgo.gre.external.messaging.Messages.ChooseStartingPlayerResp
import wotc.mtgo.gre.external.messaging.Messages.ClientMessageType
import wotc.mtgo.gre.external.messaging.Messages.ClientToGREMessage
import wotc.mtgo.gre.external.messaging.Messages.ClientToMatchDoorConnectRequest
import wotc.mtgo.gre.external.messaging.Messages.ClientToMatchServiceMessage
import wotc.mtgo.gre.external.messaging.Messages.ClientToMatchServiceMessageType
import wotc.mtgo.gre.external.messaging.Messages.ConnectReq
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameStateType
import wotc.mtgo.gre.external.messaging.Messages.Group
import wotc.mtgo.gre.external.messaging.Messages.GroupResp
import wotc.mtgo.gre.external.messaging.Messages.GroupType
import wotc.mtgo.gre.external.messaging.Messages.GroupingContext
import wotc.mtgo.gre.external.messaging.Messages.MatchServiceToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.MulliganOption
import wotc.mtgo.gre.external.messaging.Messages.MulliganResp
import wotc.mtgo.gre.external.messaging.Messages.PerformActionResp
import wotc.mtgo.gre.external.messaging.Messages.SubZoneType
import wotc.mtgo.gre.external.messaging.Messages.TeamType
import wotc.mtgo.gre.external.messaging.Messages.Visibility
import wotc.mtgo.gre.external.messaging.Messages.ZoneType
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.seconds

private const val DECK = "60 Forest"

private fun engineSettings() =
    EngineSettings(
        seed = 42L,
        dieRollWinner = 1,
        skipMulligan = false,
        bridgeTimeoutMs = 2_000L,
        promptFailsafeMs = 10_000L,
        aiTurnWaitMs = 2_000L,
        mulliganWaitMs = 2_000L,
    )

private val runtimeMatchConfigs = RuntimeMatchConfigRegistry()

private fun handler(
    registry: MatchRegistry,
    settings: EngineSettings = engineSettings(),
) = MatchHandler(
    registry = registry,
    engineSettings = settings,
    cardRepository = TestCardRegistry.repo,
    runtimeMatchConfigs = runtimeMatchConfigs,
)

private fun serviceMessage(
    type: ClientToMatchServiceMessageType,
    payload: ByteString,
    requestId: Int,
): ClientToMatchServiceMessage =
    ClientToMatchServiceMessage
        .newBuilder()
        .setRequestId(requestId)
        .setClientToMatchServiceMessageType(type)
        .setPayload(payload)
        .build()

private fun greMessage(
    seatId: Int,
    type: ClientMessageType,
    customize: ClientToGREMessage.Builder.() -> Unit = {},
): ClientToGREMessage =
    ClientToGREMessage
        .newBuilder()
        .setSystemSeatId(seatId)
        .setType(type)
        .apply(customize)
        .build()

private fun auth(
    clientId: String,
    requestId: Int,
): ClientToMatchServiceMessage =
    serviceMessage(
        ClientToMatchServiceMessageType.AuthenticateRequest_f487,
        AuthenticateRequest
            .newBuilder()
            .setClientId(clientId)
            .setPlayerName(clientId)
            .build()
            .toByteString(),
        requestId,
    )

private fun connect(
    matchId: String,
    seatId: Int,
    requestId: Int,
): ClientToMatchServiceMessage =
    serviceMessage(
        ClientToMatchServiceMessageType.ClientToMatchDoorConnectRequest_f487,
        ClientToMatchDoorConnectRequest
            .newBuilder()
            .setMatchId(matchId)
            .setClientToGreMessageBytes(
                greMessage(seatId, ClientMessageType.ConnectReq_097b) {
                    setConnectReq(ConnectReq.newBuilder())
                }.toByteString(),
            ).build()
            .toByteString(),
        requestId,
    )

private fun greServiceMessage(
    gre: ClientToGREMessage,
    requestId: Int,
): ClientToMatchServiceMessage =
    serviceMessage(
        ClientToMatchServiceMessageType.ClientToGremessage,
        gre.toByteString(),
        requestId,
    )

private fun greOutbound(channel: EmbeddedChannel): List<GREToClientMessage> =
    generateSequence { channel.readOutbound<MatchServiceToClientMessage>() }
        .filter { it.hasGreToClientEvent() }
        .flatMap { it.greToClientEvent.greToClientMessagesList }
        .toList()

private fun connectPair(
    registry: MatchRegistry,
    matchId: String,
    deckList: String = DECK,
    gameVariant: String? = null,
    familiarFirst: Boolean = false,
    drainInitial: Boolean = true,
    settings: EngineSettings = engineSettings(),
): Pair<EmbeddedChannel, EmbeddedChannel> {
    runtimeMatchConfigs.put(
        RuntimeMatchConfig(
            matchId = matchId,
            seat1 = DeckSource.ForgeText(deckList),
            seat2 = DeckSource.ForgeText(deckList),
            gameVariant = gameVariant,
        ),
    )
    val local = EmbeddedChannel(handler(registry, settings))
    val familiar = EmbeddedChannel(handler(registry, settings))

    local.writeInbound(auth("local-player", 1))
    familiar.writeInbound(auth("local-player_Familiar", 2))
    greOutbound(local)
    greOutbound(familiar)

    if (familiarFirst) {
        familiar.writeInbound(connect(matchId, seatId = 2, requestId = 4))
        local.writeInbound(connect(matchId, seatId = 1, requestId = 3))
    } else {
        local.writeInbound(connect(matchId, seatId = 1, requestId = 3))
        familiar.writeInbound(connect(matchId, seatId = 2, requestId = 4))
    }
    if (drainInitial) {
        greOutbound(local)
        greOutbound(familiar)
    }
    return local to familiar
}

private fun dealHandCount(messages: List<GREToClientMessage>): Int =
    messages.count { message ->
        message.hasGameStateMessage() &&
            message.gameStateMessage.playersList.any {
                it.pendingMessageType == ClientMessageType.MulliganResp_097b
            }
    }

private fun chooseStartingPlayer(
    respId: Int,
    seatId: Int = 1,
): ClientToGREMessage =
    greMessage(2, ClientMessageType.ChooseStartingPlayerResp_097b) {
        setRespId(respId)
        setChooseStartingPlayerResp(
            ChooseStartingPlayerResp
                .newBuilder()
                .setTeamType(TeamType.Individual)
                .setSystemSeatId(seatId)
                .setTeamId(seatId),
        )
    }

@Suppress("LargeClass") // Match Door lifecycle assertions share one embedded transport fixture.
class MatchDoorMulliganFlowTest :
    FunSpec({
        tags(IntegrationTag)

        beforeSpec {
            GameBootstrap.initializeCardDatabase(quiet = true)
            TestCardRegistry.ensureRegistered()
        }

        listOf(false to "player-first", true to "Familiar-first").forEach { (familiarFirst, order) ->
            test("$order startup progresses exactly once after both sessions connect") {
                val registry = MatchRegistry()
                val matchId = "startup-$order"
                val (local, familiar) =
                    connectPair(registry, matchId, familiarFirst = familiarFirst, drainInitial = false)

                try {
                    val playerMessages = greOutbound(local)
                    val observerMessages = greOutbound(familiar)
                    assertSoftly {
                        dealHandCount(playerMessages) shouldBe 1
                        playerMessages.count { it.type == GREMessageType.MulliganReq_aa0d } shouldBe 1
                        observerMessages.count { it.type == GREMessageType.MulliganReq_aa0d } shouldBe 0
                        observerMessages.count { it.type == GREMessageType.ChooseStartingPlayerReq_695e } shouldBe 0
                    }
                } finally {
                    local.close()
                    familiar.close()
                }
            }
        }

        test("Familiar reconnect and legacy starting-player response do not replay startup") {
            val registry = MatchRegistry()
            val matchId = "familiar-startup-replay"
            val (local, familiar) = connectPair(registry, matchId, drainInitial = false)

            try {
                val initialPlayerMessages = greOutbound(local)
                greOutbound(familiar)
                val bridge = registry.getMatch(matchId)!!.bridge
                val committedAfterStartup = bridge.committedSequence()

                familiar.writeInbound(auth("local-player_Familiar", 5))
                greOutbound(familiar)
                familiar.writeInbound(connect(matchId, seatId = 2, requestId = 6))
                val reconnectMessages = greOutbound(familiar)
                val committedAfterReconnect = bridge.committedSequence()

                familiar.writeInbound(
                    greServiceMessage(
                        chooseStartingPlayer(committedAfterStartup.lastPromptMsgId),
                        7,
                    ),
                )
                val legacyResponseMessages = greOutbound(familiar)

                assertSoftly {
                    dealHandCount(initialPlayerMessages) shouldBe 1
                    initialPlayerMessages.count { it.type == GREMessageType.MulliganReq_aa0d } shouldBe 1
                    reconnectMessages.count { it.type == GREMessageType.MulliganReq_aa0d } shouldBe 0
                    reconnectMessages.map { it.type } shouldBe listOf(GREMessageType.GameStateMessage_695e)
                    legacyResponseMessages shouldBe emptyList()
                    greOutbound(local) shouldBe emptyList()
                    committedAfterReconnect.currentGsId shouldBeGreaterThan committedAfterStartup.currentGsId
                    bridge.committedSequence() shouldBe committedAfterReconnect
                }
            } finally {
                local.close()
                familiar.close()
            }
        }

        test("one-shot AI deck override is consumed once per shared match") {
            val registry = MatchRegistry()
            val configs = RuntimeMatchConfigRegistry()
            val override = AtomicReference<String?>("Green test")
            val overrideReads = AtomicInteger()
            val forestGrpId = TestCardRegistry.repo.findGrpIdByName("Forest")!!
            val mountainGrpId = TestCardRegistry.repo.findGrpIdByName("Mountain")!!
            val coordinator =
                object : MatchCoordinator by MatchCoordinator.NOOP {
                    override fun resolveDeckCardsByName(name: String): DeckCards? =
                        if (name == "Green test") {
                            DeckCards(mainDeck = listOf(DeckCard(forestGrpId, 60)))
                        } else {
                            null
                        }
                }

            fun testHandler() =
                MatchHandler(
                    registry = registry,
                    engineSettings = engineSettings(),
                    coordinator = coordinator,
                    cardRepository = TestCardRegistry.repo,
                    runtimeMatchConfigs = configs,
                    aiDeckNameOverride = {
                        overrideReads.incrementAndGet()
                        override.getAndSet(null)
                    },
                )

            fun connectWithSeatOneDeck(matchId: String): Pair<EmbeddedChannel, EmbeddedChannel> {
                configs.put(RuntimeMatchConfig(matchId = matchId, seat1 = DeckSource.ForgeText("60 Mountain")))
                val local = EmbeddedChannel(testHandler())
                val familiar = EmbeddedChannel(testHandler())
                local.writeInbound(auth("local-player", 1))
                familiar.writeInbound(auth("local-player_Familiar", 2))
                greOutbound(local)
                greOutbound(familiar)
                local.writeInbound(connect(matchId, seatId = 1, requestId = 3))
                familiar.writeInbound(connect(matchId, seatId = 2, requestId = 4))
                greOutbound(local)
                greOutbound(familiar)
                return local to familiar
            }

            val first = connectWithSeatOneDeck("ai-override-first")
            try {
                assertSoftly {
                    override.get() shouldBe null
                    overrideReads.get() shouldBe 1
                    registry
                        .getMatch("ai-override-first")!!
                        .bridge
                        .getDeckGrpIds(SeatId(2))
                        .toSet() shouldBe setOf(forestGrpId)
                }
            } finally {
                first.first.close()
                first.second.close()
            }

            val second = connectWithSeatOneDeck("ai-override-second")
            try {
                assertSoftly {
                    overrideReads.get() shouldBe 2
                    registry
                        .getMatch("ai-override-second")!!
                        .bridge
                        .getDeckGrpIds(SeatId(2))
                        .toSet() shouldBe setOf(mountainGrpId)
                }
            } finally {
                second.first.close()
                second.second.close()
            }
        }

        fun passPriority(prompt: GREToClientMessage): ClientToGREMessage =
            greMessage(1, ClientMessageType.PerformActionResp_097b) {
                setGameStateId(prompt.gameStateId)
                setRespId(prompt.msgId)
                setPerformActionResp(
                    PerformActionResp
                        .newBuilder()
                        .addActions(Action.newBuilder().setActionType(ActionType.Pass)),
                )
            }

        test("normal keep flows through MatchHandler mulligan request and response path") {
            val registry = MatchRegistry()
            val matchId = "mulligan-flow-keep"
            val (local, familiar) = connectPair(registry, matchId, drainInitial = false)

            try {
                val mulliganPrompt = greOutbound(local).map { it.type }
                greOutbound(familiar)

                local.writeInbound(
                    greServiceMessage(
                        mulliganDecision(
                            MulliganOption.AcceptHand,
                            registry
                                .getMatch(matchId)!!
                                .bridge
                                .committedSequence()
                                .lastPromptMsgId,
                        ),
                        6,
                    ),
                )
                val postKeepGre = greOutbound(local)
                val postKeep = postKeepGre.map { it.type }
                val session = registry.getConnection(matchId, leyline.bridge.types.SeatId(1))?.session as MatchSession
                val pending = checkNotNull(session.gameBridge.actionBridge(leyline.bridge.types.SeatId(1)).getPending())
                val pendingGameStateId = checkNotNull(pending.promptGameStateId)
                val committedPromptMsgId = session.gameBridge.committedSequence().lastPromptMsgId
                val actionPrompt =
                    postKeepGre.single {
                        it.hasActionsAvailableReq() &&
                            it.gameStateId == pendingGameStateId &&
                            it.msgId == committedPromptMsgId
                    }

                assertSoftly {
                    mulliganPrompt shouldContain GREMessageType.GameStateMessage_695e
                    mulliganPrompt shouldContain GREMessageType.PromptReq
                    mulliganPrompt shouldContain GREMessageType.MulliganReq_aa0d
                    postKeep shouldContain GREMessageType.GameStateMessage_695e
                    postKeep shouldContain GREMessageType.ActionsAvailableReq_695e
                    pendingGameStateId shouldBe actionPrompt.gameStateId
                    session.gameBridge
                        .getGame()
                        ?.isGameOver shouldBe false
                }
            } finally {
                local.close()
                familiar.close()
            }
        }

        test("connected player can keep after the mulligan transition deadline") {
            val registry = MatchRegistry()
            val matchId = "mulligan-flow-delayed-keep"
            val (local, familiar) = connectPair(registry, matchId, drainInitial = false)

            try {
                val mulliganPrompt = greOutbound(local).single { it.hasMulliganReq() }
                greOutbound(familiar)
                val bridge = registry.getMatch(matchId)!!.bridge
                CountDownLatch(1).await(2_500, TimeUnit.MILLISECONDS) shouldBe false

                val whileWaiting = greOutbound(local)
                local.writeInbound(
                    greServiceMessage(
                        mulliganDecision(MulliganOption.AcceptHand, mulliganPrompt.msgId),
                        6,
                    ),
                )
                val postKeep = greOutbound(local)

                assertSoftly {
                    whileWaiting.none { it.hasActionsAvailableReq() } shouldBe true
                    bridge.mulliganBridge(SeatId(1)).pendingPrompt() shouldBe null
                    postKeep.map { it.type } shouldContain GREMessageType.ActionsAvailableReq_695e
                    postKeep.any { it.hasGameStateMessage() } shouldBe true
                }
            } finally {
                local.close()
                familiar.close()
            }
        }

        test("actual match session preserves opening-hand lifecycle for both seats") {
            TestCardRegistry.ensureCardRegistered("Leyline Axe")
            val registry = MatchRegistry()
            val matchId = "opening-hand-lifecycle-both-seats"
            // No land in either deck: seat 1 never gets a stop of its own, so the keep's drain plays
            // the whole game to the first cleanup discard. Unpaced AI turns keep that drain short.
            val (local, familiar) =
                connectPair(
                    registry,
                    matchId,
                    deckList = "60 Leyline Axe",
                    drainInitial = false,
                    settings = engineSettings().copy(aiSpeed = 0.0),
                )

            try {
                greOutbound(local)
                greOutbound(familiar)
                val openingBridge = registry.getMatch(matchId)!!.bridge
                val originalHandIds =
                    listOf(SeatId(1), SeatId(2))
                        .flatMap { seat ->
                            openingBridge.getHandCards(seat).map { openingBridge.instance(it).value }
                        }.toSet()
                local.writeInbound(
                    greServiceMessage(
                        mulliganDecision(
                            MulliganOption.AcceptHand,
                            registry
                                .getMatch(matchId)!!
                                .bridge
                                .committedSequence()
                                .lastPromptMsgId,
                        ),
                        6,
                    ),
                )
                // The client takes every action, all selected by default, one per response; each response
                // asks again about the rest.
                val postKeep = greOutbound(local).toMutableList()
                val requests = mutableListOf<GREToClientMessage>()
                var requestId = 7
                while (postKeep
                        .lastOrNull()
                        ?.actionsAvailableReq
                        ?.actionsList
                        .orEmpty()
                        .any { it.actionType == ActionType.OpeningHandAction }
                ) {
                    val request = postKeep.last().also(requests::add)
                    local.writeInbound(
                        greServiceMessage(
                            ClientToGREMessage
                                .newBuilder()
                                .setType(ClientMessageType.PerformActionResp_097b)
                                .setGameStateId(request.gameStateId)
                                .setRespId(request.msgId)
                                .setPerformActionResp(
                                    PerformActionResp.newBuilder().addActions(
                                        request.actionsAvailableReq.actionsList.first { it.actionType == ActionType.OpeningHandAction },
                                    ),
                                ).build(),
                            requestId++,
                        ),
                    )
                    postKeep += greOutbound(local)
                }
                requests.map { request ->
                    request.actionsAvailableReq.actionsList.count { it.actionType == ActionType.OpeningHandAction }
                } shouldBe
                    (7 downTo 1).toList()
                val openingGameStates =
                    postKeep.filter { it.hasGameStateMessage() }.map { it.gameStateMessage }
                val openingActions =
                    openingGameStates
                        .flatMap { message ->
                            message.annotationsList
                        }.filter { annotation ->
                            AnnotationType.UserActionTaken in annotation.typeList &&
                                annotation.detailInt("actionType") == ActionType.OpeningHandAction.number
                        }
                val openingAbilityIds = openingActions.flatMap { it.affectedIdsList }.toSet()
                val deletedInstanceIds = openingGameStates.flatMap { it.diffDeletedInstanceIdsList }.toSet()
                val axeGrpId = checkNotNull(TestCardRegistry.repo.findGrpIdByName("Leyline Axe"))
                val battlefieldIds =
                    openingGameStates
                        .flatMap { gsm ->
                            gsm.zonesList
                                .filter { it.zoneId == ZoneIds.BATTLEFIELD }
                                .flatMap { it.objectInstanceIdsList }
                        }.toSet()
                val battlefieldAxeIds =
                    openingGameStates
                        .flatMap { it.gameObjectsList }
                        .filter { it.zoneId == ZoneIds.BATTLEFIELD && it.grpId == axeGrpId }
                        .map { it.instanceId }
                        .toSet()

                openingGameStates.forEach { state ->
                    val annotations = state.annotationsList
                    annotations.filter { it in openingActions }.forEach { action ->
                        val abilityId = action.affectedIdsList.single()
                        val created =
                            annotations.single {
                                AnnotationType.AbilityInstanceCreated in it.typeList &&
                                    it.affectedIdsList == listOf(abilityId)
                            }
                        originalHandIds shouldContain created.affectorId
                        val started = annotations.single { AnnotationType.ResolutionStart in it.typeList && it.affectorId == abilityId }
                        started.detailInt("grpid") shouldBe 175903
                        val changed =
                            annotations.single {
                                AnnotationType.ObjectIdChanged in it.typeList &&
                                    it.detailInt("orig_id") == created.affectorId
                            }
                        val put = annotations.single { AnnotationType.ZoneTransfer_af5a in it.typeList && it.affectorId == abilityId }
                        assertSoftly {
                            put.affectedIdsList shouldBe listOf(changed.detailInt("new_id"))
                            put.detailInt("zone_src") shouldBe created.detailInt("source_zone")
                            put.detailInt("zone_dest") shouldBe ZoneIds.BATTLEFIELD
                            put.detailsList.single { it.key == "category" }.valueStringList shouldBe listOf("Put")
                        }
                        val retired =
                            annotations.single {
                                AnnotationType.AbilityInstanceDeleted in it.typeList &&
                                    it.affectedIdsList == listOf(abilityId)
                            }
                        retired.affectorId shouldBe created.affectorId
                        val positions = listOf(created, started, changed, put, retired, action).map { annotations.indexOf(it) }
                        positions shouldBe positions.sorted()
                        annotations.subList(positions.first(), positions.last()).none { AnnotationType.ManaPaid in it.typeList } shouldBe
                            true
                    }
                }
                assertSoftly {
                    openingActions.size shouldBe 14
                    openingActions.map { it.affectorId }.toSet() shouldBe setOf(1, 2)
                    openingActions.map { it.detailInt("abilityGrpId") }.toSet() shouldBe setOf(175903)
                    deletedInstanceIds shouldBe openingAbilityIds
                    battlefieldAxeIds.size shouldBe 14
                    battlefieldIds shouldBe battlefieldAxeIds
                }
            } finally {
                local.close()
                familiar.close()
            }
        }

        suspend fun assertFamiliarDiffs(
            familiar: EmbeddedChannel,
            throughGameStateId: Int,
        ) {
            val updates = mutableListOf<GREToClientMessage>()
            eventually(3.seconds) {
                updates += greOutbound(familiar)
                updates.count { it.hasGameStateMessage() && it.gameStateId == throughGameStateId } shouldBe 1
            }
            assertSoftly {
                updates.map { it.msgId }.distinct() shouldBe updates.map { it.msgId }
                updates.filter { it.hasGameStateMessage() }.map { it.gameStateMessage.type }.toSet() shouldBe setOf(GameStateType.Diff)
            }
        }

        test("web reconnect after keep receives the current action horizon") {
            val registry = MatchRegistry()
            val matchId = "post-keep-reconnect"
            val (local, familiar) = connectPair(registry, matchId, drainInitial = false)

            try {
                greOutbound(local)
                greOutbound(familiar)
                local.writeInbound(
                    greServiceMessage(
                        mulliganDecision(
                            MulliganOption.AcceptHand,
                            registry
                                .getMatch(matchId)!!
                                .bridge
                                .committedSequence()
                                .lastPromptMsgId,
                        ),
                        6,
                    ),
                )
                val priorPrompt = greOutbound(local).last { it.hasActionsAvailableReq() }
                greOutbound(familiar)

                local.writeInbound(auth("local-player", 7))
                greOutbound(local)
                local.writeInbound(connect(matchId, seatId = 1, requestId = 8))
                val reconnect = greOutbound(local)
                val reconnectPrompt = reconnect.last { it.hasActionsAvailableReq() }
                greOutbound(familiar).shouldBeEmpty()

                local.writeInbound(greServiceMessage(passPriority(reconnectPrompt), 9))
                val postReconnect = greOutbound(local)

                assertSoftly {
                    reconnect.map { it.type } shouldBe
                        listOf(
                            GREMessageType.ConnectResp_695e,
                            GREMessageType.GameStateMessage_695e,
                            GREMessageType.ActionsAvailableReq_695e,
                        )
                    reconnectPrompt.gameStateId shouldNotBe priorPrompt.gameStateId
                    reconnectPrompt.actionsAvailableReq shouldBe priorPrompt.actionsAvailableReq
                    postReconnect.map { it.type } shouldContain GREMessageType.GameStateMessage_695e
                }
                assertFamiliarDiffs(familiar, postReconnect.last { it.hasGameStateMessage() }.gameStateId)
            } finally {
                local.close()
                familiar.close()
            }
        }

        for (reconnects in 0..2) {
            test("a slow move delivers its next decision once after $reconnects reconnects") {
                val registry = MatchRegistry()
                val matchId = "slow-move-$reconnects"
                val (local, familiar) = connectPair(registry, matchId, drainInitial = false)
                val enginePaused = CountDownLatch(1)
                val releaseEngine = CountDownLatch(1)

                try {
                    val keep = greOutbound(local).single { it.hasMulliganReq() }
                    local.writeInbound(greServiceMessage(mulliganDecision(MulliganOption.AcceptHand, keep.msgId), 6))
                    var decision = greOutbound(local).last { it.hasActionsAvailableReq() }
                    repeat(reconnects) {
                        local.writeInbound(auth("local-player", 7))
                        local.writeInbound(connect(matchId, seatId = 1, requestId = 8))
                        val resync = greOutbound(local)
                        resync.single { it.hasGameStateMessage() }.gameStateMessage.type shouldBe GameStateType.Full
                        decision = resync.single { it.hasActionsAvailableReq() }
                    }

                    val bridge = registry.getMatch(matchId).shouldNotBeNull().bridge
                    bridge.getGame().shouldNotBeNull().subscribeToEvents(
                        object {
                            @Subscribe
                            fun beforePriority(event: GameEventPlayerPriority) {
                                enginePaused.countDown()
                                check(releaseEngine.await(10, TimeUnit.SECONDS)) { "Timed out waiting to finish the move: $event" }
                            }
                        },
                    )
                    bridge.priorityWaitMs = 25
                    greOutbound(familiar)
                    local.writeInbound(greServiceMessage(passPriority(decision), 9))
                    enginePaused.await(5, TimeUnit.SECONDS) shouldBe true
                    val duringReply = greOutbound(local)
                    duringReply.filter { it.hasActionsAvailableReq() }.shouldBeEmpty()

                    releaseEngine.countDown()
                    val late = mutableListOf<GREToClientMessage>()
                    eventually(3.seconds) {
                        late += greOutbound(local)
                        late.any { it.hasActionsAvailableReq() } shouldBe true
                    }
                    val next = late.single { it.hasActionsAvailableReq() }
                    assertSoftly {
                        next.msgId shouldBeGreaterThan decision.msgId
                        late.last { it.hasGameStateMessage() }.gameStateId shouldBe next.gameStateId
                        late.map { it.msgId }.distinct() shouldBe late.map { it.msgId }
                    }
                    if (reconnects == 0) {
                        assertFamiliarDiffs(familiar, next.gameStateId)
                    }
                } finally {
                    releaseEngine.countDown()
                    local.close()
                    familiar.close()
                }
            }
        }

        test("a superseded attachment cannot rearm while returning from its resync delivery") {
            val registry = MatchRegistry()
            val matchId = "superseded-resync"
            val (first, familiar) = connectPair(registry, matchId, drainInitial = false)
            val replacementHandler = handler(registry)
            val replacement = EmbeddedChannel(replacementHandler)
            try {
                val keep = greOutbound(first).single { it.hasMulliganReq() }
                first.writeInbound(greServiceMessage(mulliganDecision(MulliganOption.AcceptHand, keep.msgId), 6))
                greOutbound(first).any { it.hasActionsAvailableReq() } shouldBe true
                first.pipeline().addFirst(
                    object : ChannelOutboundHandlerAdapter() {
                        override fun write(
                            ctx: ChannelHandlerContext,
                            msg: Any,
                            promise: ChannelPromise,
                        ) {
                            ctx.write(msg, promise)
                            if ((msg as MatchServiceToClientMessage).greToClientEvent.greToClientMessagesList.any { it.hasConnectResp() }) {
                                replacement.writeInbound(auth("local-player", 7))
                                replacement.writeInbound(connect(matchId, seatId = 1, requestId = 8))
                            }
                        }
                    },
                )

                first.writeInbound(auth("local-player", 7))
                first.writeInbound(connect(matchId, seatId = 1, requestId = 8))
                // Both attachments published a resync; only the second owns autonomous delivery.
                // Inspect the live workers: two drainers can race without producing a duplicate message.
                val observer = MatchConnection::class.java.getDeclaredField("runtimeDeliveryObserver").apply { isAccessible = true }
                assertSoftly {
                    greOutbound(first).count { it.hasConnectResp() } shouldBe 1
                    greOutbound(replacement).count { it.hasConnectResp() } shouldBe 1
                    observer.get(first.pipeline().get(MatchHandler::class.java).connection) shouldBe null
                    (observer.get(replacementHandler.connection) as? MatchRuntimeDeliveryObserver)?.isAlive shouldBe true
                }
            } finally {
                replacement.close()
                first.close()
                familiar.close()
            }
        }

        test("reconnecting before Familiar join still delivers the opening hand before the mulligan request") {
            val registry = MatchRegistry()
            val matchId = "reconnect-before-familiar"
            runtimeMatchConfigs.put(
                RuntimeMatchConfig(matchId = matchId, seat1 = DeckSource.ForgeText(DECK), seat2 = DeckSource.ForgeText(DECK)),
            )
            val local = EmbeddedChannel(handler(registry))
            val familiar = EmbeddedChannel(handler(registry))
            try {
                repeat(2) {
                    local.writeInbound(auth("local-player", 1))
                    local.writeInbound(connect(matchId, seatId = 1, requestId = 2))
                    greOutbound(local).filter { it.hasMulliganReq() }.shouldBeEmpty()
                }
                val session = registry.activeHumanSession().shouldNotBeNull()
                val protectedPublications = mutableListOf<Boolean>()
                session.gameBridge.cutCoordinator.setBeforeBatchEnqueue(SeatId(1)) { _, _ ->
                    protectedPublications += Thread.holdsLock(session.connection.sessionLock)
                }

                familiar.writeInbound(auth("local-player_Familiar", 3))
                familiar.writeInbound(connect(matchId, seatId = 2, requestId = 4))

                val startup = greOutbound(local)
                val mulligan = startup.single { it.hasMulliganReq() }
                val states = startup.filter { it.hasGameStateMessage() }
                assertSoftly {
                    protectedPublications shouldBe listOf(true, true)
                    states.size shouldBe 2
                    states.last().gameStateMessage.prevGameStateId shouldBe states.first().gameStateId
                    startup.last() shouldBe mulligan
                }
            } finally {
                local.close()
                familiar.close()
            }
        }

        test("familiar channel ignores mirrored stale gameplay responses") {
            val registry = MatchRegistry()
            val matchId = "familiar-stale-gameplay-response"
            val (local, familiar) = connectPair(registry, matchId)

            try {
                familiar.writeInbound(
                    greServiceMessage(
                        greMessage(2, ClientMessageType.PerformActionResp_097b) {
                            setRespId(1)
                        },
                        5,
                    ),
                )

                greOutbound(familiar).map { it.type } shouldBe emptyList()
            } finally {
                local.close()
                familiar.close()
            }
        }

        test("last legal redraw publishes the forced seven-card tuck horizon") {
            verifyFinalRedrawTuck() shouldBe 7
        }

        test("an opponent's-turn-only spell in the opening hand reaches the mulligan without a cast offer") {
            val registry = MatchRegistry()
            val matchId = "opening-hand-opponent-turn-spell"
            val (local, familiar) =
                connectPair(registry, matchId, deckList = "60 Illusionist's Gambit", drainInitial = false)

            try {
                val messages = greOutbound(local)
                val dealHand =
                    messages.single { message ->
                        message.hasGameStateMessage() &&
                            message.gameStateMessage.playersList.any {
                                it.pendingMessageType == ClientMessageType.MulliganResp_097b
                            }
                    }
                assertSoftly {
                    messages.count { it.hasMulliganReq() } shouldBe 1
                    dealHand.gameStateMessage.actionsList
                        .filter { it.action.actionType == ActionType.Cast }
                        .shouldBeEmpty()
                }
            } finally {
                local.close()
                familiar.close()
            }
        }

        test("the opening deal reveals companions without exposing private sideboards to Familiar") {
            val deck = "[Commander]\n1 Elas il-Kor, Sadistic Pilgrim\n[Deck]\n99 Plains\n[Sideboard]\n1 Lurrus of the Dream-Den\n1 Swamp"
            val (local, familiar) =
                connectPair(MatchRegistry(), "companion-deal", deckList = deck, gameVariant = "commander", drainInitial = false)
            try {
                val player = greOutbound(local)
                player.any { it.hasMulliganReq() } shouldBe true
                val deal =
                    player.takeWhile { !it.hasMulliganReq() }.map { it.gameStateMessage }.single { gsm ->
                        gsm.type == GameStateType.Diff && gsm.zonesList.any { it.type == ZoneType.Sideboard }
                    }
                val observer = greOutbound(familiar).filter { it.hasGameStateMessage() }.map { it.gameStateMessage }
                observer.single { it.type == GameStateType.Full }.zonesList.count { it.type == ZoneType.Sideboard } shouldBe 2
                val lurrus = checkNotNull(TestCardRegistry.repo.findGrpIdByName("Lurrus of the Dream-Den"))
                val swamp = checkNotNull(TestCardRegistry.repo.findGrpIdByName("Swamp"))
                for (seat in 1..2) {
                    val zoneId = ZoneIds.sideboardOf(seat)
                    val objects = deal.gameObjectsList.filter { it.zoneId == zoneId }
                    val companion = objects.single { it.visibility == Visibility.Public }
                    assertSoftly {
                        companion.grpId shouldBe lurrus
                        companion.ownerSeatId shouldBe seat
                        companion.controllerSeatId shouldBe seat
                        companion.instanceId shouldBeGreaterThan 0
                        deal.zonesList.single { it.zoneId == zoneId }.objectInstanceIdsList shouldContain companion.instanceId
                        objects.filter { it.visibility == Visibility.Private }.map { it.grpId } shouldBe
                            if (seat == 1) listOf(swamp) else emptyList()
                        observer
                            .flatMap { it.gameObjectsList }
                            .filter { it.zoneId == zoneId && it.visibility != Visibility.Public }
                            .shouldBeEmpty()
                        observer
                            .flatMap { it.zonesList }
                            .filter { it.zoneId == zoneId }
                            .flatMap { it.objectInstanceIdsList }
                            .filterNot { it == companion.instanceId }
                            .shouldBeEmpty()
                    }
                }
            } finally {
                local.close()
                familiar.close()
            }
        }

        test("Commander redraw requests report total redraws through reconnect and keep") {
            val registry = MatchRegistry()
            val matchId = "commander-mulligan-count"
            val deck = "[Commander]\n1 Isamaru, Hound of Konda\n[Deck]\n99 Plains"
            val (local, familiar) =
                connectPair(registry, matchId, deckList = deck, gameVariant = "commander", drainInitial = false)

            try {
                val initial = greOutbound(local).single { it.hasMulliganReq() }
                greOutbound(familiar)
                assertSoftly {
                    initial.mulliganReq.freeMulliganCount shouldBe 1
                    initial.mulliganReq.mulliganCount shouldBe 0
                }

                local.writeInbound(greServiceMessage(mulliganDecision(MulliganOption.Mulligan, initial.msgId), 6))
                val firstRedraw = greOutbound(local).single { it.hasMulliganReq() }
                assertSoftly {
                    firstRedraw.mulliganReq.freeMulliganCount shouldBe 1
                    firstRedraw.mulliganReq.mulliganCount shouldBe 1
                }

                local.writeInbound(auth("local-player", 7))
                greOutbound(local)
                local.writeInbound(connect(matchId, seatId = 1, requestId = 8))
                val reconnected = greOutbound(local).single { it.hasMulliganReq() }
                assertSoftly {
                    reconnected.mulliganReq.freeMulliganCount shouldBe 1
                    reconnected.mulliganReq.mulliganCount shouldBe 1
                    reconnected.msgId shouldNotBe firstRedraw.msgId
                }

                local.writeInbound(greServiceMessage(mulliganDecision(MulliganOption.Mulligan, reconnected.msgId), 9))
                val secondRedraw = greOutbound(local).single { it.hasMulliganReq() }
                assertSoftly {
                    secondRedraw.mulliganReq.freeMulliganCount shouldBe 1
                    secondRedraw.mulliganReq.mulliganCount shouldBe 2
                }

                local.writeInbound(greServiceMessage(mulliganDecision(MulliganOption.AcceptHand, secondRedraw.msgId), 10))
                val group = greOutbound(local).single { it.hasGroupReq() }
                val ids = group.groupReq.instanceIdsList
                assertSoftly {
                    group.groupReq.groupSpecsList.map { it.lowerBound } shouldBe listOf(6, 1)
                    ids.size shouldBe 7
                }
                local.writeInbound(
                    greServiceMessage(
                        greMessage(1, ClientMessageType.GroupResp_097b) {
                            setRespId(group.msgId)
                            setGroupResp(
                                GroupResp
                                    .newBuilder()
                                    .addGroups(Group.newBuilder().addAllIds(ids.dropLast(1)))
                                    .addGroups(Group.newBuilder().addIds(ids.last())),
                            )
                        },
                        11,
                    ),
                )
                greOutbound(local).any { it.hasActionsAvailableReq() } shouldBe true
                registry
                    .getMatch(matchId)!!
                    .bridge
                    .getHandCards(SeatId(1))
                    .size shouldBe 6
            } finally {
                local.close()
                familiar.close()
            }
        }

        listOf(1, 2).forEach { mulligans ->
            test("$mulligans mulligans then keep preserve the selected hand") {
                val registry = MatchRegistry()
                val matchId = "mulligan-flow-redraw"
                val mixedDeck =
                    """
                    30 Forest
                    30 Mountain
                    """.trimIndent()
                val (local, familiar) = connectPair(registry, matchId, deckList = mixedDeck, drainInitial = false)

                try {
                    greOutbound(local)
                    greOutbound(familiar)
                    val session = registry.getConnection(matchId, leyline.bridge.types.SeatId(1))?.session as MatchSession
                    val firstHand = session.gameBridge.getHandGrpIds(leyline.bridge.types.SeatId(1))

                    local.writeInbound(
                        greServiceMessage(
                            mulliganDecision(
                                MulliganOption.Mulligan,
                                registry
                                    .getMatch(matchId)!!
                                    .bridge
                                    .committedSequence()
                                    .lastPromptMsgId,
                            ),
                            6,
                        ),
                    )
                    val firstRedrawPrompt = greOutbound(local)
                    val firstRedrawTypes = firstRedrawPrompt.map { it.type }
                    val firstRedrawMulligan = firstRedrawPrompt.last { it.type == GREMessageType.MulliganReq_aa0d }
                    val firstRedrawHand = session.gameBridge.getHandGrpIds(leyline.bridge.types.SeatId(1))

                    val secondRedrawPrompt =
                        if (mulligans == 2) {
                            local.writeInbound(
                                greServiceMessage(
                                    mulliganDecision(
                                        MulliganOption.Mulligan,
                                        registry
                                            .getMatch(matchId)!!
                                            .bridge
                                            .committedSequence()
                                            .lastPromptMsgId,
                                    ),
                                    7,
                                ),
                            )
                            val result = greOutbound(local)
                            result
                        } else {
                            firstRedrawPrompt
                        }
                    val secondRedrawMulligan = secondRedrawPrompt.last { it.hasMulliganReq() }
                    val secondRedrawHand = session.gameBridge.getHandGrpIds(SeatId(1))
                    val redrawHandIds = session.gameBridge.getHandCards(SeatId(1)).map { session.gameBridge.instance(it).value }
                    local.writeInbound(
                        greServiceMessage(
                            mulliganDecision(
                                MulliganOption.AcceptHand,
                                registry
                                    .getMatch(matchId)!!
                                    .bridge
                                    .committedSequence()
                                    .lastPromptMsgId,
                            ),
                            8,
                        ),
                    )
                    val postKeep = greOutbound(local)
                    val grouping = postKeep.single { it.hasGroupReq() }
                    val ids = grouping.groupReq.instanceIdsList
                    val keptIds = ids.dropLast(mulligans)
                    val bottomIds = ids.takeLast(mulligans)
                    assertSoftly {
                        session.gameBridge.getHandGrpIds(SeatId(1)).size shouldBe 7
                        grouping.gameStateId shouldBe postKeep.single { it.hasGameStateMessage() }.gameStateMessage.gameStateId
                        grouping.groupReq.context shouldBe GroupingContext.LondonMulligan
                        grouping.groupReq.groupType shouldBe GroupType.Ordered
                        grouping.groupReq.sourceId shouldBe 1
                        ids.sorted() shouldBe redrawHandIds.sorted()
                        ids.size shouldBe 7
                        grouping.groupReq.groupSpecsList.map { it.lowerBound } shouldBe listOf(7 - mulligans, mulligans)
                        grouping.groupReq.groupSpecsList.map { it.upperBound } shouldBe listOf(7 - mulligans, mulligans)
                        grouping.groupReq.groupSpecsList.map { it.zoneType } shouldBe listOf(ZoneType.Hand, ZoneType.Library)
                        grouping.groupReq.groupSpecsList.map { it.subZoneType } shouldBe listOf(SubZoneType.Top, SubZoneType.Bottom)
                    }
                    listOf(
                        keptIds to emptyList(),
                        keptIds to List(mulligans) { ids.last() }.let { if (mulligans == 1) listOf(keptIds.first()) else it },
                        keptIds to (bottomIds.dropLast(1) + Int.MAX_VALUE),
                    ).forEachIndexed { index, (kept, bottom) ->
                        local.writeInbound(
                            greServiceMessage(
                                greMessage(1, ClientMessageType.GroupResp_097b) {
                                    setRespId(grouping.msgId)
                                    setGroupResp(
                                        GroupResp
                                            .newBuilder()
                                            .addGroups(Group.newBuilder().addAllIds(kept))
                                            .addGroups(Group.newBuilder().addAllIds(bottom)),
                                    )
                                },
                                20 + index,
                            ),
                        )
                        assertSoftly {
                            greOutbound(local).shouldBeEmpty()
                            session.gameBridge.getHandCards(SeatId(1)).size shouldBe 7
                            session.gameBridge
                                .mulliganBridge(SeatId(1))
                                .pendingPrompt()
                                ?.cardsToTuck shouldBe mulligans
                        }
                    }
                    local.writeInbound(
                        greServiceMessage(
                            greMessage(1, ClientMessageType.GroupResp_097b) {
                                setRespId(grouping.msgId)
                                setGroupResp(
                                    GroupResp
                                        .newBuilder()
                                        .addGroups(Group.newBuilder().addAllIds(keptIds))
                                        .addGroups(Group.newBuilder().addAllIds(bottomIds)),
                                )
                            },
                            9,
                        ),
                    )
                    val postTuck = greOutbound(local)
                    val annotations = postTuck.filter { it.hasGameStateMessage() }.flatMap { it.gameStateMessage.annotationsList }
                    bottomIds.forEach { oldId ->
                        val changed =
                            annotations.single {
                                AnnotationType.ObjectIdChanged in it.typeList &&
                                    it.detailInt(
                                        "orig_id",
                                    ) == oldId
                            }
                        val newId = changed.detailInt("new_id")
                        val transfer =
                            annotations.single {
                                AnnotationType.ZoneTransfer_af5a in it.typeList &&
                                    it.affectedIdsList == listOf(newId)
                            }
                        assertSoftly {
                            transfer.detailInt("zone_src") shouldBe ZoneIds.P1_HAND
                            transfer.detailInt("zone_dest") shouldBe ZoneIds.P1_LIBRARY
                            transfer.detailsList.single { it.key == "category" }.valueStringList shouldBe listOf("Put")
                            annotations.indexOf(changed) shouldBeLessThan annotations.indexOf(transfer)
                            postTuck
                                .filter { it.hasGameStateMessage() }
                                .flatMap { it.gameStateMessage.zonesList }
                                .last { it.zoneId == ZoneIds.P1_LIBRARY }
                                .objectInstanceIdsList shouldContain newId
                        }
                    }
                    val keptHand = session.gameBridge.getHandGrpIds(SeatId(1))
                    val activeHandIds = session.gameBridge.getHandCards(SeatId(1)).map { session.gameBridge.instance(it).value }

                    assertSoftly {
                        activeHandIds.sorted() shouldBe keptIds.sorted()
                        firstRedrawTypes shouldContain GREMessageType.GameStateMessage_695e
                        firstRedrawTypes shouldContain GREMessageType.PromptReq
                        firstRedrawTypes shouldContain GREMessageType.MulliganReq_aa0d
                        firstRedrawMulligan.mulliganReq.mulliganCount shouldBe 1
                        firstRedrawMulligan.prompt.parametersList.map { it.numberValue } shouldContain 7
                        firstRedrawHand.size shouldBe 7
                        firstRedrawHand shouldNotBe firstHand
                        secondRedrawMulligan.mulliganReq.mulliganCount shouldBe mulligans
                        secondRedrawMulligan.prompt.parametersList.map { it.numberValue } shouldContain 7
                        secondRedrawHand.size shouldBe 7
                        keptHand.size shouldBe 7 - mulligans
                        postTuck.map { it.type } shouldContain GREMessageType.GameStateMessage_695e
                        postTuck.map { it.type } shouldContain GREMessageType.ActionsAvailableReq_695e
                    }
                    if (mulligans == 1) verifyLondonContract(firstRedrawPrompt + postKeep + postTuck)
                } finally {
                    local.close()
                    familiar.close()
                }
            }
        }
    })

/** The normal startup workload owns execution; this contract is not scenario discovery. */
private fun verifyLondonContract(messages: List<GREToClientMessage>) {
    val contract =
        ProtocolContract.parse(
            checkNotNull(ProtocolContract::class.java.getResourceAsStream("/protocol-contracts/london-redraw-keep.yaml"))
                .bufferedReader()
                .use { it.readText() },
        )
    contract.verify(messages)
    val grouping = messages.single { it.hasGroupReq() }
    val partitionIndex = messages.indexOf(grouping)
    val redrawIndex = messages.indexOfFirst { it.hasMulliganReq() }
    val transferIndex =
        messages.indexOfFirst { message ->
            message.hasGameStateMessage() &&
                message.gameStateMessage.annotationsList.any {
                    AnnotationType.ZoneTransfer_af5a in it.typeList &&
                        it.detailsList.any { detail -> detail.valueStringList == listOf("Put") }
                }
        }
    val transferMessage = messages[transferIndex]
    val annotations = transferMessage.gameStateMessage.annotationsList
    val changed =
        annotations.single {
            AnnotationType.ObjectIdChanged in it.typeList &&
                it.detailInt("orig_id") == grouping.groupReq.instanceIdsList.last()
        }
    val put = annotations.single { AnnotationType.ZoneTransfer_af5a in it.typeList && it.detailInt("zone_src") == ZoneIds.P1_HAND }

    fun withAnnotations(replacement: List<wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo>): List<GREToClientMessage> =
        messages.toMutableList().apply {
            this[transferIndex] =
                transferMessage
                    .toBuilder()
                    .setGameStateMessage(
                        transferMessage.gameStateMessage
                            .toBuilder()
                            .clearAnnotations()
                            .addAllAnnotations(replacement),
                    ).build()
        }

    val mutations =
        listOf(
            messages.filterNot { it.hasGroupReq() },
            messages.toMutableList().apply { add(partitionIndex, grouping) },
            messages.toMutableList().apply {
                removeAt(partitionIndex)
                add(redrawIndex, grouping)
            },
            withAnnotations(annotations.filterNot { it === changed }),
            withAnnotations(annotations + put),
            withAnnotations(
                annotations.map {
                    if (it ===
                        put
                    ) {
                        it
                            .toBuilder()
                            .clearAffectedIds()
                            .addAffectedIds(Int.MAX_VALUE)
                            .build()
                    } else {
                        it
                    }
                },
            ),
            withAnnotations(
                annotations.map {
                    if (it === changed) {
                        put
                    } else if (it === put) {
                        changed
                    } else {
                        it
                    }
                },
            ),
            messages.filterNot { it.hasActionsAvailableReq() },
        )
    val obligations =
        listOf(
            "required event partition",
            "exact count for {type=GroupReq",
            "required event partition",
            "required event changed",
            "exact count for {type=ZoneTransfer",
            "put has contradictory fields or identity",
            "required event put",
            "required event playable",
        )
    mutations.zip(obligations).forEach { (altered, obligation) ->
        shouldThrow<AssertionError> { contract.verify(altered) }.message.orEmpty() shouldContain obligation
    }
}

private fun verifyFinalRedrawTuck(): Int {
    val registry = MatchRegistry()
    val matchId = "mulligan-final-redraw"
    val (local, familiar) = connectPair(registry, matchId, drainInitial = false)
    try {
        greOutbound(local)
        greOutbound(familiar)
        val session = registry.getConnection(matchId, SeatId(1))?.session as MatchSession
        var redraw = emptyList<GREToClientMessage>()
        repeat(7) { index ->
            local.writeInbound(
                greServiceMessage(
                    mulliganDecision(MulliganOption.Mulligan, session.gameBridge.committedSequence().lastPromptMsgId),
                    6 + index,
                ),
            )
            redraw = greOutbound(local)
            session.gameBridge.getHandCards(SeatId(1)).size shouldBe 7
            if (index < 6) redraw.last { it.hasMulliganReq() }.mulliganReq.mulliganCount shouldBe index + 1
        }
        val grouping = redraw.single { it.hasGroupReq() }
        val handIds = session.gameBridge.getHandCards(SeatId(1)).map { session.gameBridge.instance(it).value }
        assertSoftly {
            redraw.none { it.hasMulliganReq() } shouldBe true
            grouping.groupReq.instanceIdsList.sorted() shouldBe handIds.sorted()
            grouping.groupReq.groupSpecsList.map { it.lowerBound } shouldBe listOf(0, 7)
            session.gameBridge
                .mulliganBridge(SeatId(1))
                .pendingPrompt()
                ?.cardsToTuck shouldBe 7
        }
        local.writeInbound(
            greServiceMessage(
                greMessage(1, ClientMessageType.GroupResp_097b) {
                    setRespId(grouping.msgId)
                    setGroupResp(
                        GroupResp.newBuilder().addGroups(Group.newBuilder()).addGroups(Group.newBuilder().addAllIds(handIds)),
                    )
                },
                14,
            ),
        )
        val postTuck = greOutbound(local)
        postTuck.map { it.type } shouldContain GREMessageType.ActionsAvailableReq_695e
        val annotations = postTuck.filter { it.hasGameStateMessage() }.flatMap { it.gameStateMessage.annotationsList }
        handIds.forEach { oldId ->
            annotations.any {
                AnnotationType.ObjectIdChanged in it.typeList && it.detailInt("orig_id") == oldId
            } shouldBe true
        }
        session.gameBridge.mulliganBridge(SeatId(1)).pendingPrompt() shouldBe null
        session.gameBridge.getHandCards(SeatId(1)).size shouldBe 1
        return annotations.count { AnnotationType.ObjectIdChanged in it.typeList && it.detailInt("orig_id") in handIds }
    } finally {
        local.close()
        familiar.close()
    }
}

private fun mulliganDecision(
    decision: MulliganOption,
    respId: Int,
): ClientToGREMessage =
    greMessage(1, ClientMessageType.MulliganResp_097b) {
        setRespId(respId)
        setMulliganResp(MulliganResp.newBuilder().setDecision(decision))
    }
