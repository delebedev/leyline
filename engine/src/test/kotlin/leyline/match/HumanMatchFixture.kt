package leyline.match

import com.google.protobuf.ByteString
import io.kotest.matchers.shouldBe
import leyline.bridge.types.SeatId
import leyline.config.EngineSettings
import leyline.config.MatchTimers
import leyline.config.PuzzleDefinition
import leyline.config.RuntimeMatchConfig
import leyline.domain.deck.DeckSource
import leyline.domain.service.MatchCoordinator
import leyline.game.bundle.InvariantCheck
import leyline.game.bundle.InvariantChecker
import leyline.game.bundle.InvariantSelection
import leyline.testkit.TestCardRegistry
import leyline.testkit.clientMessage
import leyline.testkit.performAction
import leyline.testkit.selectNResp
import leyline.tooling.headless.ClientAccumulator
import wotc.mtgo.gre.external.messaging.Messages.*
import java.io.File
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** A Commander deck whose basic land tells its owner's private cards from everybody else's. */
internal fun landDeck(
    commander: String,
    land: String,
    lands: Int = 99,
) = "[Commander]\n1 $commander\n[Deck]\n$lands $land"

/** The questions these scripted games meet after the opening hands. */
internal fun isQuestion(gre: GREToClientMessage) =
    gre.hasActionsAvailableReq() || gre.hasSelectTargetsReq() || gre.hasDeclareAttackersReq() || gre.hasSelectNReq()

/** Every question a person at a table meets in the scripted positions. */
internal fun isTableQuestion(gre: GREToClientMessage) =
    isQuestion(gre) || gre.hasDeclareBlockersReq() || gre.hasCastingTimeOptionsReq() || gre.hasNumericInputReq() || gre.hasPayCostsReq()

internal val TABLE_LANDS = listOf("Forest", "Mountain", "Swamp", "Plains")

internal fun commanderTable(
    people: Set<Int>,
    dieRollWinner: Int,
    firstDeck: String = landDeck("Ghalta, Primal Hunger", TABLE_LANDS[0]),
) = HumanMatchFixture(
    firstDeck,
    landDeck("Etali, Primal Storm", TABLE_LANDS[1]),
    variant = "commander",
    dieRollWinner = dieRollWinner,
    moreDecks = listOf(landDeck("Sheoldred, Whispering One", TABLE_LANDS[2]), landDeck("Isamaru, Hound of Konda", TABLE_LANDS[3])),
    people = people,
)

internal fun nameCard(name: String) =
    clientMessage(ClientMessageType.StringInputResp_097b) {
        stringInputResp = StringInputResp.newBuilder().setInputValue(name).build()
    }

internal fun redrawHand() =
    clientMessage(ClientMessageType.MulliganResp_097b) {
        mulliganResp = MulliganResp.newBuilder().setDecision(MulliganOption.Mulligan).build()
    }

internal fun keepHand() =
    clientMessage(ClientMessageType.MulliganResp_097b) {
        mulliganResp = MulliganResp.newBuilder().setDecision(MulliganOption.AcceptHand).build()
    }

/** Independent players connected through the production byte runtime. */
internal class HumanMatchFixture(
    deck1: String,
    deck2: String,
    variant: String? = null,
    seed: Long = 42,
    dieRollWinner: Int = 1,
    moreDecks: List<String> = emptyList(),
    private val people: Set<Int> = setOf(1, 2),
    /** Launches through the options of a host that seats at most two people. */
    twoPersonHost: Boolean = false,
    timer: MatchTimers = MatchTimers.Off,
    /** A position to start from instead of the two decks. */
    puzzle: PuzzleDefinition? = null,
) : AutoCloseable {
    private val matchId = UUID.randomUUID().toString()
    private val requestId = AtomicInteger()
    private val output = LinkedBlockingQueue<Pair<Int, MatchServiceToClientMessage>>()
    private val history = CopyOnWriteArrayList<Pair<Int, MatchServiceToClientMessage>>()
    private val config =
        RuntimeMatchConfig(
            matchId,
            DeckSource.ForgeText(deck1).takeIf { puzzle == null },
            DeckSource.ForgeText(deck2).takeIf { puzzle == null },
            variant,
            seed,
            humanVsHuman = twoPersonHost,
            additionalAiDecks = moreDecks.map { DeckSource.ForgeText(it) },
            puzzleDefinition = puzzle,
            people = people,
        )

    /** Who has a connection: whoever plays, and seat 1 when nobody does and somebody watches. */
    private val connected = people.ifEmpty { setOf(1) }
    private val stateLinks =
        connected.associateWith {
            InvariantChecker(InvariantSelection.only("previous-state links per recipient", InvariantCheck.PrevStateReceived))
        }
    private val views = connected.associateWith { ClientAccumulator() }

    /** The question the last [playUntil] stopped at, until somebody answers it. */
    private var open: Pair<Int, GREToClientMessage>? = null
    private val registry = MatchRegistry()

    /** The running game itself, for what no player's messages can cause or show. */
    val bridge get() = checkNotNull(registry.getMatch(matchId)).bridge
    private val handle =
        InProcessMatchRuntime(
            EngineSettings(dieRollWinner = dieRollWinner, aiSpeed = 0.0, aiTurnWaitMs = 2_000, timer = timer),
            MatchCoordinator.NOOP,
            TestCardRegistry.repo,
            File("data/puzzles"),
            newRegistry = { registry },
        ).launch(
            if (twoPersonHost) {
                MatchRuntimeLaunch(config, onFrame = { record(1, it) }, onSeat2Frame = { record(2, it) })
            } else {
                MatchRuntimeLaunch(config, onFrame = { record(1, it) }, onGuestFrame = ::record.takeIf { people.size > 1 })
            },
        )

    /** What the host learns about the end of the match. */
    val result: CompletableFuture<MatchResultObservation> = handle.result.toCompletableFuture()

    init {
        (listOf(deck1, deck2) + moreDecks).forEach(TestCardRegistry::ensureDeckRegistered)
        try {
            connected.forEach(::connect)
        } catch (failure: Throwable) {
            close()
            throw failure
        }
    }

    /** Runs while a message is on its way to a seat, before that seat's next message is handled. */
    @Volatile var onDelivery: ((Int, MatchServiceToClientMessage) -> Unit)? = null

    private fun record(
        seat: Int,
        bytes: ByteArray,
    ) {
        val message = MatchServiceToClientMessage.parseFrom(bytes)
        message.greToClientEvent.greToClientMessagesList.forEach {
            check(it.systemSeatIdsList.isEmpty() || seat in it.systemSeatIdsList) { "Seat $seat received a message for others: $it" }
        }
        stateLinks.getValue(seat).let { links ->
            synchronized(links) { links.processAll(message.greToClientEvent.greToClientMessagesList) }
        }
        val item = seat to message
        history += item
        output.add(item)
        onDelivery?.invoke(seat, message)
    }

    fun connect(seat: Int) {
        handle.receive(
            seat,
            service(
                ClientToMatchServiceMessageType.AuthenticateRequest_f487,
                AuthenticateRequest
                    .newBuilder()
                    .setClientId("local-$seat")
                    .build()
                    .toByteString(),
            ).toByteArray(),
        )
        val connect =
            clientMessage(ClientMessageType.ConnectReq_097b) {
                systemSeatId = seat
                connectReq = ConnectReq.getDefaultInstance()
            }
        handle.receive(
            seat,
            service(
                ClientToMatchServiceMessageType.ClientToMatchDoorConnectRequest_f487,
                ClientToMatchDoorConnectRequest
                    .newBuilder()
                    .setMatchId(matchId)
                    .setClientToGreMessageBytes(connect.toByteString())
                    .build()
                    .toByteString(),
            ).toByteArray(),
        )
    }

    fun sendMalformedGuestMessages() {
        val truncatedField = ByteString.copyFrom(byteArrayOf(0x0a))
        for (type in listOf(
            ClientToMatchServiceMessageType.AuthenticateRequest_f487,
            ClientToMatchServiceMessageType.ClientToMatchDoorConnectRequest_f487,
            ClientToMatchServiceMessageType.ClientToGremessage,
        )) {
            handle.receive(2, service(type, truncatedField).toByteArray())
        }
        val connect =
            ClientToMatchDoorConnectRequest
                .newBuilder()
                .setMatchId(matchId)
                .setClientToGreMessageBytes(truncatedField)
                .build()
        handle.receive(
            2,
            service(ClientToMatchServiceMessageType.ClientToMatchDoorConnectRequest_f487, connect.toByteString()).toByteArray(),
        )
    }

    fun detachGuest(seat: Int = 2) = handle.detachSeat(seat)

    fun copilotProposal(seat: Int) = handle.copilotProposal(seat)

    fun guestCopilotProposal() = handle.guestCopilotProposal()

    /** Answers the open prompt of [seat] with its own advice. */
    fun takeAdvice(seat: Int) = copilotProposal(seat).responses.forEach { sendGre(seat, ClientToGREMessage.parseFrom(it.hexToByteArray())) }

    /** Instances of [grpId] in the public zone [zoneId], as [seat] now sees it. */
    fun inZone(
        seat: Int,
        grpId: Int,
        zoneId: Int,
    ): List<Int> =
        view(seat).let { view ->
            view.zones[zoneId]
                ?.objectInstanceIdsList
                .orEmpty()
                .filter { view.objects[it]?.grpId == grpId }
        }

    fun greHistory(seat: Int): List<GREToClientMessage> =
        history
            .filter { it.first == seat }
            .flatMap { it.second.greToClientEvent.greToClientMessagesList }

    fun roomHistory(seat: Int): List<MatchGameRoomInfo> =
        history
            .filter { (receiver, message) -> receiver == seat && message.hasMatchGameRoomStateChangedEvent() }
            .map { (_, message) -> message.matchGameRoomStateChangedEvent.gameRoomInfo }

    fun revealedTo(seat: Int): List<GameObjectInfo> =
        greHistory(seat).flatMap { it.gameStateMessage.gameObjectsList }.filter { it.type == GameObjectType.RevealedCard }

    fun keepAll(): Set<Int> {
        val kept = mutableSetOf<Int>()
        repeat(people.size) {
            val (seat, prompt) = awaitGre { it.hasMulliganReq() }
            reply(
                seat,
                prompt,
                clientMessage(ClientMessageType.MulliganResp_097b) {
                    mulliganResp = MulliganResp.newBuilder().setDecision(MulliganOption.AcceptHand).build()
                },
            )
            kept += seat
        }
        return kept
    }

    fun reply(
        seat: Int,
        prompt: GREToClientMessage,
        message: ClientToGREMessage,
        includeSeat: Boolean = true,
    ) {
        open = null
        sendGre(
            seat,
            message
                .toBuilder()
                .setRespId(prompt.msgId)
                .setGameStateId(prompt.gameStateId)
                .build(),
            includeSeat,
        )
    }

    fun sendGre(
        seat: Int,
        message: ClientToGREMessage,
        includeSeat: Boolean = true,
    ) = handle.receive(
        seat,
        service(
            ClientToMatchServiceMessageType.ClientToGremessage,
            message
                .toBuilder()
                .setSystemSeatId(if (includeSeat) seat else 0)
                .build()
                .toByteString(),
        ).toByteArray(),
    )

    fun awaitGre(
        seat: Int? = null,
        predicate: (GREToClientMessage) -> Boolean,
    ): Pair<Int, GREToClientMessage> {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (true) {
            val left = deadline - System.nanoTime()
            check(left > 0) {
                "No requested GRE message for seat $seat; types=${history.takeLast(8).map {
                    it.second.greToClientEvent.greToClientMessagesList.map { gre ->
                        gre.type
                    }
                }}"
            }
            val item =
                output.poll(left, TimeUnit.NANOSECONDS) ?: error(
                    "Timed out waiting for GRE for seat $seat; " +
                        "recent=${history.takeLast(10).map { entry ->
                            entry.first to
                                entry.second.greToClientEvent.greToClientMessagesList
                                    .map { it.type to it.msgId }
                        }}; workers=${Thread.getAllStackTraces().filterKeys { it.name.startsWith("match-runtime-delivery-") }
                            .map { (thread, stack) -> thread.name to stack.take(10).toList() }}",
                )
            if (seat != null && item.first != seat) continue
            item.second.greToClientEvent.greToClientMessagesList
                .firstOrNull(predicate)
                ?.let { return item.first to it }
        }
    }

    fun castSpell(
        caster: Int,
        grpId: Int,
        decision: (GREToClientMessage) -> Boolean,
    ): GREToClientMessage {
        var cast = false
        repeat(30) {
            val (seat, prompt) = awaitGre { it.hasActionsAvailableReq() || decision(it) }
            if (decision(prompt)) {
                cast shouldBe true
                seat shouldBe caster
                return prompt
            }
            val actions = prompt.actionsAvailableReq.actionsList
            val spell = actions.firstOrNull { it.grpId == grpId && it.actionType == ActionType.Cast }
            val play = actions.firstOrNull { it.actionType == ActionType.Play_add3 }
            when {
                spell != null && !cast -> {
                    seat shouldBe caster
                    reply(seat, prompt, performAction(spell))
                    cast = true
                }
                play != null -> reply(seat, prompt, performAction(play))
                else -> reply(seat, prompt, performAction { actionType = ActionType.Pass })
            }
        }
        error("Seat $caster never received the decision for grpId $grpId")
    }

    /** What [seat] now knows of the game. */
    fun view(seat: Int): ClientAccumulator = views.getValue(seat).also { view -> view.processAll(greHistory(seat).drop(view.messageCount)) }

    /**
     * Plays until somebody is asked the question [stop] accepts, which stays open. With priority a person takes the
     * offered action [play] picks or passes; attacks and blocks are declined, and the first cards offered are chosen.
     */
    fun playUntil(
        play: (Int, List<Action>) -> Action?,
        stop: (Int, GREToClientMessage) -> Boolean,
    ): Pair<Int, GREToClientMessage> {
        repeat(200) {
            val (seat, prompt) = open ?: awaitGre(predicate = ::isTableQuestion)
            if (stop(seat, prompt)) return (seat to prompt).also { open = it }
            val answer =
                when {
                    prompt.hasDeclareAttackersReq() -> clientMessage(ClientMessageType.SubmitAttackersReq)
                    prompt.hasDeclareBlockersReq() -> clientMessage(ClientMessageType.SubmitBlockersReq)
                    prompt.hasActionsAvailableReq() ->
                        play(seat, prompt.actionsAvailableReq.actionsList)?.let(::performAction)
                            ?: performAction { actionType = ActionType.Pass }
                    prompt.hasSelectNReq() ->
                        prompt.selectNReq.let { selectNResp(it.idsList.take(it.minSel)) }
                    else -> error("Seat $seat was asked ${prompt.type}")
                }
            reply(seat, prompt, answer)
        }
        error("The question never came: ${recent()}")
    }

    /**
     * Plays until a turn starts or the game ends: the guest follows its Copilot, the host plays lands and
     * creatures and declares no combat.
     */
    fun playOn(untilTurn: Int) {
        while (turn() < untilTurn) {
            val (seat, message) = output.poll(10, TimeUnit.SECONDS) ?: error("The game stopped on turn ${turn()}: ${recent()}")
            val room = message.matchGameRoomStateChangedEvent.gameRoomInfo
            if (room.stateType == MatchGameRoomStateType.MatchCompleted) return
            message.greToClientEvent.greToClientMessagesList.forEach { gre -> if (seat == 1) answerAsHost(gre) else answerAsGuest(gre) }
        }
    }

    fun turn() = (1..2).maxOf { seat -> greHistory(seat).maxOfOrNull { it.gameStateMessage.turnInfo.turnNumber } ?: 0 }

    private fun recent() =
        history.takeLast(8).map { (seat, sent) -> seat to sent.greToClientEvent.greToClientMessagesList.map { "${it.type}#${it.msgId}" } }

    private fun answerAsHost(gre: GREToClientMessage) {
        val answer =
            when {
                gre.hasMulliganReq() -> keepHand()
                gre.hasDeclareAttackersReq() -> clientMessage(ClientMessageType.SubmitAttackersReq)
                gre.hasDeclareBlockersReq() -> clientMessage(ClientMessageType.SubmitBlockersReq)
                gre.hasActionsAvailableReq() -> {
                    val actions = gre.actionsAvailableReq.actionsList
                    val action =
                        actions.firstOrNull { it.actionType == ActionType.Play_add3 }
                            ?: actions.firstOrNull { it.actionType == ActionType.Cast && it.hasAutoTapSolution() }
                    action?.let(::performAction) ?: performAction { actionType = ActionType.Pass }
                }
                else -> return
            }
        reply(1, gre, answer)
    }

    private fun answerAsGuest(gre: GREToClientMessage) {
        if (gre.hasMulliganReq()) return reply(2, gre, keepHand())
        val proposal = handle.guestCopilotProposal()
        if (proposal.respId != gre.msgId) return
        when {
            proposal.responses.isNotEmpty() ->
                proposal.responses.forEach { hex -> sendGre(2, ClientToGREMessage.parseFrom(hex.hexToByteArray())) }
            gre.hasActionsAvailableReq() -> reply(2, gre, performAction { actionType = ActionType.Pass })
        }
    }

    /** Every final result [seat] received, in order. */
    fun results(seat: Int): List<ResultSpec> =
        history
            .filter { (receiver, message) ->
                receiver == seat &&
                    message.matchGameRoomStateChangedEvent.gameRoomInfo.stateType == MatchGameRoomStateType.MatchCompleted
            }.map { (_, message) ->
                message.matchGameRoomStateChangedEvent.gameRoomInfo.finalMatchResult.resultListList
                    .first { it.scope == MatchScope.Game_a146 }
            }

    /**
     * Runs [action] while nothing new is committed. Takes the locks in the order a message from [seat] does,
     * so that [action] can send one.
     */
    fun <T> whileNothingIsCommitted(
        seat: Int,
        action: () -> T,
    ): T {
        val session = checkNotNull(registry.getConnection(matchId, SeatId(seat))).session as MatchSession
        return synchronized(session.connection.sessionLock) {
            synchronized(bridge.cutCoordinator.feedLock) { action() }
        }
    }

    /** [seat] leaves; whoever was asked something is asked again or no longer has to answer. */
    fun concede(seat: Int) {
        open = null
        sendGre(seat, clientMessage(ClientMessageType.ConcedeReq_097b))
    }

    fun completedOutcomes(): Map<Int, Int> =
        history
            .filter { (_, message) ->
                message.matchGameRoomStateChangedEvent.gameRoomInfo.stateType == MatchGameRoomStateType.MatchCompleted
            }.associate { (seat, message) ->
                seat to
                    message.matchGameRoomStateChangedEvent.gameRoomInfo.finalMatchResult.resultListList
                        .first()
                        .winningTeamId
            }

    fun awaitAllCompleted(expectedWinner: Int? = null) {
        val completed = mutableSetOf<Int>()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (completed.size < people.size) {
            val left = deadline - System.nanoTime()
            check(left > 0) { "Only seats $completed received match completion" }
            val item = output.poll(left, TimeUnit.NANOSECONDS) ?: error("Missing terminal room output")
            if (item.second.hasMatchGameRoomStateChangedEvent() &&
                item.second.matchGameRoomStateChangedEvent.gameRoomInfo.stateType == MatchGameRoomStateType.MatchCompleted
            ) {
                if (expectedWinner != null) {
                    val results = item.second.matchGameRoomStateChangedEvent.gameRoomInfo.finalMatchResult.resultListList
                    results.map { it.winningTeamId }.toSet() shouldBe setOf(expectedWinner)
                }
                completed += item.first
            }
        }
        completed shouldBe people
    }

    private fun service(
        type: ClientToMatchServiceMessageType,
        payload: ByteString,
    ): ClientToMatchServiceMessage =
        ClientToMatchServiceMessage
            .newBuilder()
            .setRequestId(requestId.incrementAndGet())
            .setClientToMatchServiceMessageType(type)
            .setPayload(payload)
            .build()

    /** Closes the match, then requires that every `Diff` state names the last state its seat received. */
    override fun close() {
        handle.close()
        val broken = brokenStateLinks()
        check(broken.isEmpty()) { "Broken state links: $broken" }
    }

    fun brokenStateLinks() =
        stateLinks.flatMap { (seat, links) -> synchronized(links) { links.violations.map { "seat $seat gsId=${it.gsId} ${it.message}" } } }
}
