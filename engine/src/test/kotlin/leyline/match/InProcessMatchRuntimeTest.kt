package leyline.match

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.delay
import leyline.IntegrationTag
import leyline.bridge.bootstrap.GameBootstrap
import leyline.config.CostChoicePresentation
import leyline.config.EngineSettings
import leyline.config.PuzzleDefinition
import leyline.config.RuntimeMatchConfig
import leyline.copilot.CombatDamageAssignment
import leyline.copilot.CombatDamageRecipient
import leyline.domain.deck.DeckCards
import leyline.domain.deck.DeckSource
import leyline.domain.service.MatchCoordinator
import leyline.game.InMemoryCardRepository
import leyline.game.data.ForgeCardRepository
import leyline.game.mapping.PromptIds
import leyline.game.mapping.ZoneIds
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.AuthenticateRequest
import wotc.mtgo.gre.external.messaging.Messages.ClientMessageType
import wotc.mtgo.gre.external.messaging.Messages.ClientToGREMessage
import wotc.mtgo.gre.external.messaging.Messages.ClientToMatchDoorConnectRequest
import wotc.mtgo.gre.external.messaging.Messages.ClientToMatchServiceMessage
import wotc.mtgo.gre.external.messaging.Messages.ClientToMatchServiceMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.MatchGameRoomInfo
import wotc.mtgo.gre.external.messaging.Messages.MatchGameRoomStateType
import wotc.mtgo.gre.external.messaging.Messages.MatchServiceToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.MulliganOption
import wotc.mtgo.gre.external.messaging.Messages.MulliganResp
import wotc.mtgo.gre.external.messaging.Messages.ParameterType
import wotc.mtgo.gre.external.messaging.Messages.PerformActionResp
import wotc.mtgo.gre.external.messaging.Messages.PlayerStatus
import wotc.mtgo.gre.external.messaging.Messages.ZoneType
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.seconds

class InProcessMatchRuntimeTest :
    FunSpec({
        tags(IntegrationTag)

        beforeSpec { GameBootstrap.initializeCardDatabase(quiet = true) }

        test("a solo Commander table deals four registered decks and requests one human mulligan") {
            val config = commanderPod("pod")
            val frames = CopyOnWriteArrayList<ByteArray>()
            val handle = catalogRuntime().launch(MatchRuntimeLaunch(config, frames::add))
            try {
                handle.receive(auth("pod-player_Familiar"))
                handle.receive(connect("pod"))
                frames.greMessages() shouldBe emptyList()
                handle.receive(auth("pod-player"))
                handle.receive(connect("another-table"))
                for (aiSeat in 2..4) handle.receive(connect("pod", aiSeat))
                frames.greMessages() shouldBe emptyList()
                handle.receive(connect("pod"))
                val messages = frames.toList().greMessages()
                messages.any { it.hasDieRollResultsResp() } shouldBe false
                messages.single { it.hasMulliganReq() }.systemSeatIdsList shouldBe listOf(1)
                val players = messages.map { it.gameStateMessage.playersList }.maxBy { it.size }
                players.map { it.systemSeatNumber }.sorted() shouldBe listOf(1, 2, 3, 4)
                players.map { it.lifeTotal }.distinct() shouldBe listOf(40)
                val deal =
                    messages.map { it.gameStateMessage }.single { state ->
                        state.playersList.any { it.pendingMessageType == ClientMessageType.MulliganResp_097b }
                    }
                val hands = deal.zonesList.filter { it.type == ZoneType.Hand }.associateBy { it.ownerSeatId }
                val handCards = hands.values.flatMap { it.objectInstanceIdsList }
                val initial =
                    messages
                        .first {
                            it.gameStateMessage.zonesList.any { zone ->
                                zone.type == ZoneType.Library
                            }
                        }.gameStateMessage
                val undealt = initial.zonesList.filter { it.type == ZoneType.Library }.associateBy { it.ownerSeatId }
                val libraries = deal.zonesList.filter { it.type == ZoneType.Library }.associateBy { it.ownerSeatId }
                val cards = ForgeCardRepository.open()
                val commanders =
                    messages
                        .flatMap { it.gameStateMessage.gameObjectsList }
                        .filter { it.zoneId == ZoneIds.COMMAND }
                        .associate { it.ownerSeatId to cards.findNameByGrpId(it.grpId) }
                assertSoftly {
                    deal.playersList
                        .filter { it.pendingMessageType == ClientMessageType.MulliganResp_097b }
                        .map { it.systemSeatNumber } shouldBe listOf(1)
                    hands.keys shouldBe setOf(1, 2, 3, 4)
                    hands.values.map { it.objectInstanceIdsCount }.toSet() shouldBe setOf(7)
                    handCards.toSet().size shouldBe 28
                    for ((seat, hand) in hands) {
                        val remaining = libraries.getValue(seat).objectInstanceIdsList
                        remaining.size shouldBe 92
                        (remaining + hand.objectInstanceIdsList).toSet() shouldBe undealt.getValue(seat).objectInstanceIdsList.toSet()
                    }
                    val visible = deal.gameObjectsList.filter { it.instanceId in handCards }
                    visible.map { it.instanceId }.toSet() shouldBe hands.getValue(1).objectInstanceIdsList.toSet()
                    visible.map { cards.findNameByGrpId(it.grpId) }.toSet() shouldBe setOf("Plains")
                    commanders shouldBe podCommanders.toMap()
                }
                handle.receive(concede(3))
                handle.result.toCompletableFuture().isDone shouldBe false
                handle.receive(concede())
                val result = handle.result.toCompletableFuture().get(5, TimeUnit.SECONDS)
                assertSoftly {
                    result.won shouldBe false
                    result.winningTeam shouldBe 0
                    frames
                        .greMessages()
                        .last { it.hasIntermissionReq() }
                        .intermissionReq.result.winningTeamId shouldBe 0
                }
            } finally {
                handle.close()
            }
        }

        test("an AI-first pod announces the active player only after the opening hand") {
            val frames = CopyOnWriteArrayList<ByteArray>()
            val handle = catalogRuntime().launch(MatchRuntimeLaunch(commanderPod("pod-turn"), frames::add))
            try {
                handle.receive(auth("pod-player"))
                handle.receive(connect("pod-turn"))
                val beforeKeep = frames.greMessages()
                val prompt = beforeKeep.single { it.hasMulliganReq() }
                assertSoftly {
                    beforeKeep.any { it.prompt.promptId == PromptIds.STARTING_PLAYER } shouldBe false
                    beforeKeep.any { it.gameStateMessage.turnInfo.activePlayer != 0 } shouldBe false
                    beforeKeep
                        .flatMap { it.gameStateMessage.annotationsList }
                        .any { AnnotationType.NewTurnStarted in it.typeList } shouldBe false
                }
                val keep =
                    ClientToGREMessage
                        .newBuilder()
                        .setType(ClientMessageType.MulliganResp_097b)
                        .setSystemSeatId(1)
                        .setGameStateId(prompt.gameStateId)
                        .setRespId(prompt.msgId)
                        .setMulliganResp(MulliganResp.newBuilder().setDecision(MulliganOption.AcceptHand))
                        .build()
                handle.receive(
                    ClientToMatchServiceMessage
                        .newBuilder()
                        .setClientToMatchServiceMessageType(ClientToMatchServiceMessageType.ClientToGremessage)
                        .setPayload(keep.toByteString())
                        .build()
                        .toByteArray(),
                )
                eventually(10.seconds) {
                    val firstTurn =
                        frames
                            .greMessages()
                            .map { it.gameStateMessage.turnInfo }
                            .firstOrNull { it.turnNumber == 1 && it.activePlayer > 0 }
                    listOf(2, 3, 4) shouldContain (firstTurn?.activePlayer ?: 0)
                }
            } finally {
                handle.close()
            }
        }

        test("host presentation remains match-local across puzzle reconnect and GRE serialization") {
            for (presentation in CostChoicePresentation.entries) {
                val frames = CopyOnWriteArrayList<ByteArray>()
                val matchId = "cost-presentation-${presentation.name}"
                val handle =
                    catalogRuntime(presentation).launch(
                        MatchRuntimeLaunch(
                            RuntimeMatchConfig(matchId, puzzleDefinition = PuzzleDefinition(matchId, alternateCostPuzzle)),
                            frames::add,
                        ),
                    )
                try {
                    handle.receive(auth("cost-player"))
                    handle.receive(connect(matchId))
                    val initialAction =
                        frames
                            .toList()
                            .greMessages()
                            .last { it.hasActionsAvailableReq() }
                            .actionsAvailableReq
                    handle.receive(auth("cost-player"))
                    handle.receive(connect(matchId))
                    val prompt = frames.toList().greMessages().last { it.hasActionsAvailableReq() }
                    prompt.actionsAvailableReq shouldBe initialAction
                    handle.receive(cast(prompt))
                    val option =
                        frames
                            .toList()
                            .greMessages()
                            .last { it.hasCastingTimeOptionsReq() }
                            .castingTimeOptionsReq.castingTimeOptionReqList
                            .single()
                    assertSoftly {
                        option.selectNReq.idsList shouldBe listOf(1, 2)
                        if (presentation == CostChoicePresentation.Native) {
                            option.selectNReq.prompt.parametersList
                                .map { it.promptId } shouldBe
                                listOf(PromptIds.CHOOSE_OR_COST_PAY_BLIGHT, PromptIds.CHOOSE_OR_COST_PAY_MANA)
                        } else {
                            option.selectNReq.prompt.parametersList
                                .map { it.type } shouldBe
                                listOf(ParameterType.NonLocalizedString, ParameterType.NonLocalizedString)
                            option.selectNReq.prompt.parametersList
                                .first()
                                .stringValue shouldContain "Blight 1"
                            option.selectNReq.prompt.parametersList
                                .last()
                                .stringValue shouldContain "Additional cost: {3}"
                        }
                    }
                } finally {
                    handle.close()
                }
            }
        }

        test("receive diagnostics remain readable while output delivery holds the runtime lock") {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val firstOutput = AtomicBoolean(true)
            val handle =
                runtime().launch(
                    MatchRuntimeLaunch(RuntimeMatchConfig("diagnostics"), {
                        if (firstOutput.compareAndSet(true, false)) {
                            entered.countDown()
                            check(release.await(5, TimeUnit.SECONDS))
                        }
                    }),
                )
            val sending = Thread { handle.receive(auth("player")) }
            sending.start()
            try {
                check(entered.await(5, TimeUnit.SECONDS))
                handle.receiveDiagnostic?.phase shouldBe MatchReceivePhase.OutputDelivery
                check(requireNotNull(handle.receiveDiagnostic).elapsedMs >= 0)
            } finally {
                release.countDown()
                sending.join(5_000)
                handle.close()
            }
            handle.receiveDiagnostic?.phase shouldBe MatchReceivePhase.Idle
        }

        test("launches, processes serialized GRE, publishes frames and observes one result") {
            val frames = CopyOnWriteArrayList<ByteArray>()
            val runtime = runtime()
            val handle =
                runtime.launch(
                    MatchRuntimeLaunch(
                        RuntimeMatchConfig("runtime", puzzleDefinition = PuzzleDefinition("runtime", lifecyclePuzzle)),
                        frames::add,
                    ),
                )

            handle.receive(auth("player"))
            handle.receive(connect("runtime"))
            handle.receive(concede())

            val types =
                frames
                    .map(MatchServiceToClientMessage::parseFrom)
                    .flatMap { it.greToClientEvent.greToClientMessagesList }
                    .map { it.type }
            assertSoftly {
                handle.response.matchId shouldBe "runtime"
                types shouldContain GREMessageType.GameStateMessage_695e
                handle.result
                    .toCompletableFuture()
                    .get()
                    .matchId shouldBe "runtime"
                handle.result
                    .toCompletableFuture()
                    .get()
                    .won shouldBe false
                handle.copilotProposal().reason shouldBe "match runtime handle is terminal"
            }
            handle.close()
        }

        test("advises the owned pending prompt without advancing the match") {
            val frames = CopyOnWriteArrayList<ByteArray>()
            val handle =
                runtime().launch(
                    MatchRuntimeLaunch(
                        RuntimeMatchConfig("advice", puzzleDefinition = PuzzleDefinition("advice", advicePuzzle)),
                        frames::add,
                    ),
                )

            handle.receive(auth("player"))
            handle.receive(connect("advice"))
            val before = frames.toList()
            val prompt = before.greMessages().last { it.type == GREMessageType.ActionsAvailableReq_695e }

            val proposal = handle.copilotProposal()

            assertSoftly {
                proposal.intent shouldBe "pass"
                proposal.card shouldBe null
                proposal.promptKey shouldBe "${prompt.gameStateId}:${prompt.msgId}"
                proposal.gameStateId shouldBe prompt.gameStateId
                proposal.respId shouldBe prompt.msgId
                frames.toList() shouldBe before
                handle.result.toCompletableFuture().isDone shouldBe false
            }
            handle.close()
        }

        test("advice leaves the target prompt produced by a later cast unchanged") {
            val runtime = catalogRuntime()
            val baselineFrames = CopyOnWriteArrayList<ByteArray>()
            val advisedFrames = CopyOnWriteArrayList<ByteArray>()
            val baseline =
                runtime.launch(
                    MatchRuntimeLaunch(
                        RuntimeMatchConfig("baseline-bolt", puzzleDefinition = PuzzleDefinition("baseline-bolt", boltPuzzle)),
                        baselineFrames::add,
                    ),
                )
            val advised =
                runtime.launch(
                    MatchRuntimeLaunch(
                        RuntimeMatchConfig("advised-bolt", puzzleDefinition = PuzzleDefinition("advised-bolt", boltPuzzle)),
                        advisedFrames::add,
                    ),
                )
            try {
                baseline.receive(auth("baseline-player"))
                baseline.receive(connect("baseline-bolt"))
                advised.receive(auth("advised-player"))
                advised.receive(connect("advised-bolt"))
                val baselinePrompt = baselineFrames.greMessages().last { it.type == GREMessageType.ActionsAvailableReq_695e }
                val advisedPrompt = advisedFrames.greMessages().last { it.type == GREMessageType.ActionsAvailableReq_695e }
                val baselineCount = baselineFrames.greMessages().size

                advised.copilotProposal().intent shouldBe "cast"
                val advisedCount = advisedFrames.greMessages().size
                baseline.receive(cast(baselinePrompt))
                advised.receive(cast(advisedPrompt))

                val baselineNext = baselineFrames.greMessages().drop(baselineCount).map { it.type }
                val advisedNext = advisedFrames.greMessages().drop(advisedCount).map { it.type }
                assertSoftly {
                    baselineNext shouldContain GREMessageType.SelectTargetsReq_695e
                    advisedNext shouldContain GREMessageType.SelectTargetsReq_695e
                    baseline.result.toCompletableFuture().isDone shouldBe false
                    advised.result.toCompletableFuture().isDone shouldBe false
                }
            } finally {
                baseline.close()
                advised.close()
            }
        }

        test("advice projects the pending combat damage response without submitting it") {
            val frames = CopyOnWriteArrayList<ByteArray>()
            val handle =
                catalogRuntime().launch(
                    MatchRuntimeLaunch(
                        RuntimeMatchConfig(
                            "advice-damage",
                            puzzleDefinition = PuzzleDefinition("advice-damage", damageAssignmentPuzzle),
                        ),
                        frames::add,
                    ),
                )
            try {
                handle.receive(auth("damage-player"))
                handle.receive(connect("advice-damage"))

                var proposal = handle.copilotProposal()
                var attempts = 0
                while (proposal.promptType != GREMessageType.AssignDamageReq_695e.name && attempts++ < 200) {
                    proposal.responses.firstOrNull()?.let { handle.receive(greResponse(it)) } ?: delay(25)
                    proposal = handle.copilotProposal()
                }

                proposal.promptType shouldBe GREMessageType.AssignDamageReq_695e.name
                val before = frames.toList()
                val prompt = before.greMessages().last { it.hasAssignDamageReq() }
                val advised = handle.copilotProposal()
                val expected =
                    prompt.assignDamageReq.damageAssignersList.map { assigner ->
                        CombatDamageAssignment(
                            assignerId = assigner.instanceId,
                            recipients =
                                assigner.assignmentsList.map { assignment ->
                                    CombatDamageRecipient(assignment.instanceId, assignment.assignedDamage)
                                },
                        )
                    }
                assertSoftly {
                    advised.combatDamageAssignments shouldBe expected
                    advised.combatDamageAssignments
                        .single()
                        .recipients
                        .map { it.amount } shouldBe listOf(2, 2, 1)
                    frames.toList() shouldBe before
                    handle.result.toCompletableFuture().isDone shouldBe false
                }
            } finally {
                handle.close()
            }
        }

        test("advice remains confined to each launched handle") {
            val runtime = runtime()
            val connectedHandle =
                runtime.launch(
                    MatchRuntimeLaunch(
                        RuntimeMatchConfig("connected-advice", puzzleDefinition = PuzzleDefinition("connected-advice", advicePuzzle)),
                        onFrame = {},
                    ),
                )
            val disconnectedHandle =
                runtime.launch(
                    MatchRuntimeLaunch(
                        RuntimeMatchConfig(
                            "disconnected-advice",
                            puzzleDefinition = PuzzleDefinition("disconnected-advice", lifecyclePuzzle),
                        ),
                        onFrame = {},
                    ),
                )

            connectedHandle.receive(auth("connected-player"))
            connectedHandle.receive(connect("connected-advice"))

            assertSoftly {
                connectedHandle.copilotProposal().intent shouldBe "pass"
                disconnectedHandle.copilotProposal().intent shouldBe "unrealizable"
                disconnectedHandle.copilotProposal().reason shouldContain "not connected"
            }
            connectedHandle.close()
            disconnectedHandle.close()
        }

        test("advice reports not connected and closed handles explicitly") {
            val handle =
                runtime().launch(
                    MatchRuntimeLaunch(
                        RuntimeMatchConfig("unavailable", puzzleDefinition = PuzzleDefinition("unavailable", advicePuzzle)),
                        onFrame = {},
                    ),
                )

            val notConnected = handle.copilotProposal()
            assertSoftly {
                notConnected.intent shouldBe "unrealizable"
                notConnected.reason shouldContain "not connected"
            }

            handle.close()

            val closed = handle.copilotProposal()
            assertSoftly {
                closed.intent shouldBe "unrealizable"
                closed.reason shouldContain "closed"
            }
        }

        test("a spectator's first bundle comes before the game deals, whenever it connects") {
            val frames = CopyOnWriteArrayList<ByteArray>()
            val deck =
                leyline.domain.deck.DeckSource
                    .ForgeText("60 Forest")
            val handle =
                catalogRuntime().launch(
                    MatchRuntimeLaunch(
                        RuntimeMatchConfig("spectator-start", seat1 = deck, seat2 = deck, seed = 42L, people = emptySet()),
                        frames::add,
                    ),
                )

            handle.receive(auth("spectator"))
            handle.receive(connect("spectator-start"))

            val connectResp = frames.greMessages().first { it.hasConnectResp() }.connectResp
            // The game waits before Forge starts it, so the bundle (and the random
            // values it draws) always comes before the shuffle and the deal.
            connectResp.deckMessage.deckCardsCount shouldBe 0
            handle.close()
        }

        test("a watched table plays the decks it was launched with, whatever AI deck the host has set") {
            val config = watchedTable("watched-decks", 4)
            val resolver = MatchDeckResolver(EngineSettings(aiDeck = "random"), SavedDecks, aiDeckNameOverride = { null })

            resolver.resolve(config, spectating = true) shouldBe listOf(config.seat1, config.seat2) + config.additionalAiDecks
        }

        for (seats in 2..4) {
            test("a Commander table of $seats that only the AI plays is watched to its end") {
                val config = watchedTable("watched-$seats", seats)
                val frames = CopyOnWriteArrayList<ByteArray>()
                val handle = catalogRuntime().launch(MatchRuntimeLaunch(config, frames::add))
                try {
                    handle.receive(auth("watcher"))
                    handle.receive(connect(config.matchId))
                    eventually(60.seconds) { frames.roomSeats(MatchGameRoomStateType.MatchCompleted).size shouldBe seats }
                    val messages = frames.greMessages()
                    val states = messages.map { it.gameStateMessage }
                    val cards = ForgeCardRepository.open()
                    assertSoftly {
                        messages.any { it.hasMulliganReq() || it.hasActionsAvailableReq() } shouldBe false
                        states.flatMap { it.playersList }.map { it.systemSeatNumber }.toSet() shouldBe (1..seats).toSet()
                        // Every seat takes turns, and its commander is face up for the viewer.
                        states.map { it.turnInfo.activePlayer }.filter { it > 0 }.toSet() shouldBe (1..seats).toSet()
                        states
                            .flatMap { it.gameObjectsList }
                            .filter { it.zoneId == ZoneIds.COMMAND }
                            .associate { it.ownerSeatId to cards.findNameByGrpId(it.grpId) } shouldBe podCommanders.take(seats).toMap()
                        frames.roomSeats(MatchGameRoomStateType.Playing) shouldBe (1..seats).toList()
                        frames.roomSeats(MatchGameRoomStateType.MatchCompleted) shouldBe (1..seats).toList()
                        val completed = frames.room(MatchGameRoomStateType.MatchCompleted)
                        val winners =
                            completed.finalMatchResult.resultListList
                                .map { it.winningTeamId }
                                .distinct()
                        (winners.single() in 2..seats) shouldBe true
                        if (seats > 2) {
                            completed.gameRoomConfig.eventId shouldBe frames.room(MatchGameRoomStateType.Playing).gameRoomConfig.eventId
                            // The viewer's own seat goes out first, and the others play on.
                            val out =
                                states.indexOfFirst { state ->
                                    state.playersList.any { it.systemSeatNumber == 1 && it.status == PlayerStatus.Removed_a1c6 }
                                }
                            out shouldBeGreaterThan 0
                            states.last { it.hasTurnInfo() }.turnInfo.turnNumber shouldBeGreaterThan
                                states
                                    .take(out + 1)
                                    .last { it.hasTurnInfo() }
                                    .turnInfo.turnNumber
                        }
                    }
                } finally {
                    handle.close()
                }
            }
        }

        test("reports engine failure and close is idempotent") {
            val closed = AtomicBoolean()
            val handle =
                runtime().launch(
                    MatchRuntimeLaunch(
                        RuntimeMatchConfig("failure", puzzle = "missing"),
                        onFrame = {},
                        onClosed = { closed.set(true) },
                    ),
                )

            handle.receive(auth("player"))
            handle.receive(connect("failure"))
            handle.result.toCompletableFuture().isCompletedExceptionally shouldBe true
            handle.close()
            handle.close()

            closed.get() shouldBe true
        }

        test("public runtime seam has no Ktor types") {
            val types =
                listOf(MatchRuntime::class.java, MatchRuntimeHandle::class.java, MatchRuntimeLaunch::class.java)
                    .flatMap { type ->
                        type.methods.flatMap { method -> listOf(method.returnType) + method.parameterTypes }
                    }

            types.none { it.name.startsWith("io.ktor.") } shouldBe true
        }
    })

private fun runtime() =
    InProcessMatchRuntime(
        EngineSettings(seed = 42L, bridgeTimeoutMs = 2_000L, promptFailsafeMs = 2_000L),
        MatchCoordinator.NOOP,
        InMemoryCardRepository(),
        java.io.File("data/puzzles"),
    )

private val podCommanders =
    listOf(
        1 to "Isamaru, Hound of Konda",
        2 to "Talrand, Sky Summoner",
        3 to "Krenko, Mob Boss",
        4 to "Ghalta, Primal Hunger",
    )

private fun commanderPod(matchId: String): RuntimeMatchConfig {
    val lands = listOf("Plains", "Island", "Mountain", "Forest")
    val decks =
        podCommanders.zip(lands).map { (commander, land) ->
            DeckSource.ForgeText("[Commander]\n1 ${commander.second}\n[Deck]\n99 $land")
        }
    return RuntimeMatchConfig(matchId, decks[0], decks[1], "commander", additionalAiDecks = decks.drop(2))
}

/** Offers a random deck to each seat. */
private object SavedDecks : MatchCoordinator by MatchCoordinator.NOOP {
    override fun resolveRandomDeckCardsPair() = DeckCards(emptyList(), emptyList()) to DeckCards(emptyList(), emptyList())
}

/** Seat 1 soon runs out of cards, and small attackers end the game: [commanderPod] would play for as long as its libraries last. */
private fun watchedTable(
    matchId: String,
    seats: Int,
): RuntimeMatchConfig {
    val attackers = listOf("Suntail Hawk" to "Plains", "Flying Men" to "Island", "Raging Goblin" to "Mountain", "Scryb Sprites" to "Forest")
    val decks =
        podCommanders.zip(attackers).take(seats).map { (commander, deck) ->
            val cards = if (commander.first == 1) "10 ${deck.second}" else "40 ${deck.second}\n59 ${deck.first}"
            DeckSource.ForgeText("[Commander]\n1 ${commander.second}\n[Deck]\n$cards")
        }
    return RuntimeMatchConfig(matchId, decks[0], decks[1], "commander", additionalAiDecks = decks.drop(2), people = emptySet())
}

private fun List<ByteArray>.room(state: MatchGameRoomStateType): MatchGameRoomInfo =
    map { MatchServiceToClientMessage.parseFrom(it).matchGameRoomStateChangedEvent.gameRoomInfo }.single { it.stateType == state }

private fun List<ByteArray>.roomSeats(state: MatchGameRoomStateType): List<Int> =
    room(state).gameRoomConfig.reservedPlayersList.map { it.systemSeatId }

private fun catalogRuntime(presentation: CostChoicePresentation = CostChoicePresentation.Native) =
    InProcessMatchRuntime(
        EngineSettings(
            seed = 42L,
            bridgeTimeoutMs = 2_000L,
            promptFailsafeMs = 2_000L,
            aiSpeed = 0.0,
            costChoicePresentation = presentation,
        ),
        MatchCoordinator.NOOP,
        ForgeCardRepository.open(),
        java.io.File("data/puzzles"),
    )

private fun auth(clientId: String): ByteArray =
    ClientToMatchServiceMessage
        .newBuilder()
        .setClientToMatchServiceMessageType(ClientToMatchServiceMessageType.AuthenticateRequest_f487)
        .setPayload(
            AuthenticateRequest
                .newBuilder()
                .setClientId(clientId)
                .build()
                .toByteString(),
        ).build()
        .toByteArray()

private fun connect(
    matchId: String,
    seat: Int = 1,
): ByteArray =
    ClientToMatchServiceMessage
        .newBuilder()
        .setClientToMatchServiceMessageType(ClientToMatchServiceMessageType.ClientToMatchDoorConnectRequest_f487)
        .setPayload(
            ClientToMatchDoorConnectRequest
                .newBuilder()
                .setMatchId(matchId)
                .setClientToGreMessageBytes(
                    ClientToGREMessage
                        .newBuilder()
                        .setSystemSeatId(seat)
                        .setType(ClientMessageType.ConnectReq_097b)
                        .build()
                        .toByteString(),
                ).build()
                .toByteString(),
        ).build()
        .toByteArray()

private fun concede(seat: Int = 1): ByteArray =
    ClientToMatchServiceMessage
        .newBuilder()
        .setClientToMatchServiceMessageType(ClientToMatchServiceMessageType.ClientToGremessage)
        .setPayload(
            ClientToGREMessage
                .newBuilder()
                .setSystemSeatId(seat)
                .setType(ClientMessageType.ConcedeReq_097b)
                .build()
                .toByteString(),
        ).build()
        .toByteArray()

private fun cast(prompt: wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage): ByteArray {
    val action = prompt.actionsAvailableReq.actionsList.single { it.actionType == ActionType.Cast }
    return ClientToMatchServiceMessage
        .newBuilder()
        .setClientToMatchServiceMessageType(ClientToMatchServiceMessageType.ClientToGremessage)
        .setPayload(
            ClientToGREMessage
                .newBuilder()
                .setSystemSeatId(1)
                .setType(ClientMessageType.PerformActionResp_097b)
                .setGameStateId(prompt.gameStateId)
                .setRespId(prompt.msgId)
                .setPerformActionResp(PerformActionResp.newBuilder().addActions(action))
                .build()
                .toByteString(),
        ).build()
        .toByteArray()
}

private fun greResponse(hex: String): ByteArray {
    val bytes = ByteArray(hex.length / 2) { index -> hex.substring(index * 2, index * 2 + 2).toInt(16).toByte() }
    return ClientToMatchServiceMessage
        .newBuilder()
        .setClientToMatchServiceMessageType(ClientToMatchServiceMessageType.ClientToGremessage)
        .setPayload(ClientToGREMessage.parseFrom(bytes).toByteString())
        .build()
        .toByteArray()
}

private fun List<ByteArray>.greMessages() =
    map(MatchServiceToClientMessage::parseFrom)
        .flatMap { it.greToClientEvent.greToClientMessagesList }

private val advicePuzzle =
    """
    [metadata]
    Name:Runtime advice
    Goal:Win
    Turns:2
    Difficulty:Easy
    Description:Play a land.

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanhand=Forest
    humanlibrary=Forest
    ailibrary=Forest
    """.trimIndent()

private val lifecyclePuzzle =
    """
    [metadata]
    Name:Runtime lifecycle
    Goal:Win
    Turns:1
    Difficulty:Easy
    Description:Concede after initial publication.

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanbattlefield=Mountain
    humanlibrary=Mountain
    ailibrary=Mountain
    """.trimIndent()

private val boltPuzzle =
    """
    [metadata]
    Name:Runtime Bolt
    Goal:Win
    Turns:1
    Difficulty:Easy
    Description:Cast Lightning Bolt at the opponent.

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=3

    humanhand=Lightning Bolt
    humanbattlefield=Mountain
    humanlibrary=Mountain
    ailibrary=Mountain
    """.trimIndent()

private val damageAssignmentPuzzle =
    """
    [metadata]
    Name:Runtime damage assignment
    Goal:Win
    Turns:10
    Difficulty:Tutorial
    Description:Assign lethal damage and trample overflow.

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=1

    humanbattlefield=Mountain;Mountain;Mountain;Mountain;Mountain;Charging Monstrosaur
    humanlibrary=Mountain;Mountain;Mountain;Mountain;Mountain
    aibattlefield=Forest;Forest;Grizzly Bears;Runeclaw Bear
    ailibrary=Forest;Forest;Forest;Forest;Forest
    """.trimIndent()

private val alternateCostPuzzle =
    """
    [metadata]
    Name:Alternate cost presentation
    Goal:Win
    Turns:1

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20
    humanhand=Bogslither's Embrace
    humanbattlefield=Swamp;Swamp;Swamp;Swamp;Swamp;Grizzly Bears
    humanlibrary=Swamp;Swamp
    aibattlefield=Centaur Courser
    ailibrary=Forest;Forest
    """.trimIndent()
