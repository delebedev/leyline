package leyline.tooling.simclient

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import leyline.UnitTag
import leyline.copilot.CopilotProposal
import leyline.game.InMemoryCardRepository
import leyline.game.mapping.ZoneIds
import leyline.match.staleCopilotProposal
import wotc.mtgo.gre.external.messaging.Messages.*
import wotc.mtgo.gre.external.messaging.Messages.PlayerInfo
import wotc.mtgo.gre.external.messaging.Messages.ResultType

class PeopleGameTest :
    FunSpec({
        tags(UnitTag)

        test("a game line keeps its decks, people, seed and events, and prints as the line that replays it") {
            val line = "seed=3 people=1,2,3 leave=2@12/1 drop=3@8 rejoin=3@9 decks=a; precon:Hail, Caesar [PIP] [2024]; c; d"
            val spec = PeopleGameSpec.parse(line)

            assertSoftly {
                spec.toString() shouldBe line
                spec.decks[1] shouldBe "precon:Hail, Caesar [PIP] [2024]"
                spec.events.first() shouldBe SeatEvent(SeatEventKind.Leave, seat = 2, turn = 12, whileAsked = 1)
                PeopleGameSpec.parse("decks=a; b; c").people shouldBe listOf(1, 2, 3)
            }
        }

        test("a game line that cannot be played is refused") {
            for (line in listOf(
                "decks=a",
                "people=1 decks=a; b",
                "people=1,3 decks=a; b",
                "people=2,3 decks=a; b; c",
                "people=1,2 leave=3@4 decks=a; b; c",
                "leave=2@4/2 decks=a; b",
                "rejoin=2@4 decks=a; b",
                "quit=2@4 decks=a; b",
                "drop=1@4 decks=a; b",
            )) {
                shouldThrow<IllegalArgumentException> { PeopleGameSpec.parse(line) }
            }
        }

        test("every player answers its own question and the game ends when each has the result") {
            val table = ScriptedTable()
            table.onConnect = { seat -> table.deliver(seat, full(1, seat), ask(seat, msgId = 5)) }
            table.onAnswer = { _, _ -> if (table.answered.size == 2) listOf(1, 2).forEach { table.end(it, winner = 2) } }

            val stats = table.game("decks=a; b").play()

            assertSoftly {
                table.answered shouldContainExactly listOf(1 to 5, 2 to 5)
                stats.table?.ending shouldBe "winner"
                stats.winnerSeat shouldBe 2
                stats.validationViolations.shouldBeEmpty()
            }
        }

        test("a stalled game names the waiting seat, its open question and the engine's position") {
            val table = ScriptedTable()
            table.onConnect = { seat -> table.deliver(seat, full(1, seat), ask(seat, msgId = 4 + seat)) }
            table.advise =
                { seat, question -> if (seat == 2) CopilotProposal("unrealizable", "", 2, reason = "no idea") else pass(question) }

            val stats = table.game("decks=a; b").play()

            assertSoftly {
                stats.gameOver shouldBe false
                isStrictFailure(stats) shouldBe true
                val stall = stats.people?.stall.shouldNotBeNull()
                stall shouldContain "seat 2 has open SelectTargetsReq msgId=6"
                stall shouldContain "no idea"
                stall shouldContain "engine waits in the script"
                strictFindings(stats.copy(errorsByType = mapOf("Boom" to 1))) shouldBe
                    listOf("UnfinishedTable | table-stalled", "LogError | Boom")
            }
        }

        test("a question asked again after every answer stalls the game and shows the answer") {
            val table = ScriptedTable()
            table.onConnect = { seat -> if (seat == 1) table.deliver(1, full(1, 1, turn = 3), ask(1, msgId = 5)) }
            table.onAnswer = { _, answer -> table.deliver(1, ask(1, msgId = answer.respId + 1)) }

            val stats = table.game("decks=a; b").play()

            assertSoftly {
                stats.table?.ending shouldBe "table-stalled"
                stats.people?.stall.shouldNotBeNull() shouldContain "answers in turn 3, last: seat 1 answered SelectTargetsReq"
            }
        }

        test("a player leaves while another is asked, and that question is still answered") {
            val table = ScriptedTable()
            table.onConnect = { seat -> if (seat == 3) table.deliver(1, full(1, 1, turn = 4), ask(1, msgId = 7)) }
            table.onAnswer = { _, _ -> (1..3).forEach { table.end(it, winner = 1) } }

            val stats = table.game("leave=2@4/1 decks=a; b; c").play()

            assertSoftly {
                table.calls shouldContainExactly listOf("connect 1", "connect 2", "connect 3", "concede 2", "answer 1")
                stats.people?.eventsDone shouldBe listOf("leave=2@4/1")
            }
        }

        test("a question the engine withdrew gets no answer, and the one that replaces it does") {
            val table = ScriptedTable()
            table.onConnect = { seat -> if (seat == 3) table.deliver(1, full(1, 1, turn = 4), ask(1, msgId = 7)) }
            table.advise = { seat, question ->
                if (question.msgId == 7) {
                    table.deliver(1, full(2, 1, turn = 4), ask(1, msgId = 8))
                    staleCopilotProposal("withdrawn", question, seat)
                } else {
                    pass(question)
                }
            }
            table.onAnswer = { _, _ -> (1..3).forEach { table.end(it, winner = 1) } }

            val stats = table.game("leave=2@4/1 decks=a; b; c").play()

            assertSoftly {
                table.answered shouldBe listOf(1 to 8)
                stats.people?.unadvised shouldBe emptyMap()
            }
        }

        test("a dropped player stays away until its rejoin, its leave, or the table needs it") {
            fun play(
                line: String,
                sentWhileAway: Boolean = false,
            ): Pair<ScriptedTable, GameStats> {
                val table = ScriptedTable()
                table.onConnect = { seat ->
                    if (seat == 3) table.deliver(1, full(1, 1, turn = 4), ask(1, msgId = 7))
                }
                table.onAnswer = { _, answer ->
                    if (answer.respId == 7) {
                        if (sentWhileAway) table.deliver(2, full(2, 2, turn = 4))
                        table.deliver(1, full(2, 1, turn = 5), ask(1, msgId = 8))
                    } else if ("rejoin" in line || "leave" in line) {
                        (1..3).forEach { table.end(it, winner = 1) }
                    }
                }
                val start = table.onConnect
                table.onConnect = { seat ->
                    start(seat)
                    if (seat == 2 && table.answered.size == 2) (1..3).forEach { table.end(it, winner = 1) }
                }
                return table to table.game("$line decks=a; b; c").play()
            }
            val gone = listOf("connect 1", "connect 2", "connect 3", "disconnect 2")

            assertSoftly {
                val (rejoins, rejoined) = play("drop=2@4/1 rejoin=2@5")
                rejoins.calls shouldBe gone + listOf("answer 1", "connect 2", "answer 1")
                rejoined.people?.eventsDone shouldBe listOf("drop=2@4/1", "rejoined=2@5")
                rejoined.validationViolations.shouldBeEmpty()

                val (leaves, _) = play("drop=2@4/1 leave=2@4/1")
                leaves.calls shouldBe gone + listOf("connect 2", "concede 2", "answer 1", "answer 1")

                val (waits, waited) = play("drop=2@4/1")
                waits.calls shouldBe gone + listOf("answer 1", "answer 1", "connect 2")
                waited.validationViolations.shouldBeEmpty()

                val (_, sentTo) = play("drop=2@4/1", sentWhileAway = true)
                sentTo.validationViolationsByCheck.keys shouldBe setOf("silent_while_away")
            }
        }

        test("a replay line is one shell argument, apostrophes included, and keeps where its seed came from") {
            fun row(seedIsListed: Boolean) = PeopleSimClientRow(PeopleGameSpec.parse("seed=5 decks=a; b"), emptyList(), 5, seedIsListed)

            assertSoftly {
                row(seedIsListed = true).replayOptions shouldBe "--people-game 'seed=5 people=1,2 decks=a; b'"
                row(seedIsListed = false).replayOptions shouldBe "--seeds 5 --people-game 'people=1,2 decks=a; b'"
                shellQuoted("decks=a; b") shouldBe "'decks=a; b'"
                shellQuoted("decks=precon:Urza's Iron Alliance; b") shouldBe "\"decks=precon:Urza's Iron Alliance; b\""
            }
        }

        test("a draw is a finding unless everyone still in the game lost at once") {
            fun findings(
                line: String,
                life: Int,
            ): Set<String> {
                val table = ScriptedTable()
                table.onConnect = { seat -> if (seat == 2) table.deliver(1, full(1, 1, turn = 4, life = life), ask(1, msgId = 7)) }
                table.onAnswer = { _, _ -> (1..3).forEach { table.end(it, winner = 0) } }
                return table
                    .game(line)
                    .play()
                    .validationViolationsByCheck.keys
            }

            assertSoftly {
                findings("leave=2@4/1 decks=a; b; c", life = 20) shouldBe setOf("draw_by_rules")
                findings("decks=a; b; c", life = 20) shouldBe setOf("draw_by_rules")
                findings("decks=a; b; c", life = 0) shouldBe emptySet()
            }
        }

        test("a game without a winner that is no draw ends only when every person is out") {
            fun findings(
                line: String,
                reason: ResultReason = ResultReason.Concede,
            ): Set<String> {
                val table = ScriptedTable()
                table.onConnect = { seat ->
                    if (seat == 2) {
                        table.deliver(1, full(1, 1, turn = 4), ask(1, msgId = 7))
                        (1..2).forEach { table.end(it, winner = 0, result = ResultType.WinLoss, reason = reason) }
                    }
                }
                return table
                    .game(line)
                    .play()
                    .validationViolationsByCheck.keys
            }

            assertSoftly {
                findings("people=1,2 leave=2@4/1 leave=1@4 decks=a; b; c") shouldBe emptySet()
                findings("people=1,2 leave=2@4/1 decks=a; b; c") shouldBe setOf("ends_without_winner")
                findings("people=1,2 leave=2@4/1 decks=a; b; c", ResultReason.Game_ae0a) shouldBe emptySet()
                findings("leave=2@4/1 decks=a; b", ResultReason.Game_ae0a) shouldBe setOf("ends_without_winner")
            }
        }

        test("a dropped player reads nothing sent before it was gone and starts again from a full state") {
            val table = ScriptedTable()
            var visits = 0
            table.onConnect = { seat ->
                if (seat == 2) {
                    visits++
                    table.deliver(2, full(visits * 10, 2, turn = 4), ask(2, msgId = visits))
                    if (visits == 1) table.deliver(2, diff(gsId = 99, builtOn = 98))
                }
            }
            table.onAnswer = { _, _ -> listOf(1, 2).forEach { table.end(it, winner = 1) } }

            val stats = table.game("drop=2@4 decks=a; b").play()

            assertSoftly {
                table.calls shouldContainExactly listOf("connect 1", "connect 2", "disconnect 2", "connect 2", "answer 2")
                table.answered shouldContainExactly listOf(2 to 2)
                stats.validationViolations.shouldBeEmpty()
            }
        }

        test("results that differ, come twice, or never include a due event are findings") {
            fun play(seedIsListed: Boolean): GameStats {
                val table = ScriptedTable()
                table.onConnect = { seat ->
                    table.end(seat, winner = seat)
                    if (seat == 2) table.end(1, winner = 1)
                }
                return table.game("leave=2@50 decks=a; b", seedIsListed).play()
            }

            assertSoftly {
                play(seedIsListed = true).validationViolationsByCheck.keys shouldBe
                    setOf("same_result_for_all", "game_ends_once", "event_happened")
                val runSeed = play(seedIsListed = false)
                runSeed.validationViolationsByCheck.keys shouldBe setOf("same_result_for_all", "game_ends_once")
                runSeed.people?.eventsDone shouldBe listOf("leave=2@50 never came due")
            }
        }

        test("each player's stream is judged alone") {
            fun findings(vararg messages: GREToClientMessage) =
                PersonView(1, InMemoryCardRepository()).also { it.receive(messages.toList()) }.findings

            val privateCard =
                GameObjectInfo
                    .newBuilder()
                    .setInstanceId(201)
                    .setGrpId(5000)
                    .setType(GameObjectType.Card)
                    .setZoneId(ZoneIds.P2_HAND)
                    .setOwnerSeatId(2)
                    .setControllerSeatId(2)
                    .setVisibility(Visibility.Private)
                    .addViewers(2)
            val leaked = full(1, 1).toBuilder().apply { gameStateMessageBuilder.addGameObjects(privateCard) }.build()
            val gone =
                full(1, 1)
                    .toBuilder()
                    .apply {
                        gameStateMessageBuilder.addPlayers(
                            PlayerInfo.newBuilder().setSystemSeatNumber(1).setStatus(PlayerStatus.Removed_a1c6),
                        )
                    }.build()

            assertSoftly {
                findings(full(1, 1), diff(2, 1), ask(1, 3)).shouldBeEmpty()
                findings(leaked) shouldContainKey "viewer_identity"
                findings(full(1, 1), diff(3, 2)) shouldContainKey "prev_state_received"
                findings(ask(2, 1)) shouldContainKey "addressed_to_receiver"
                findings(ask(1, 1).toBuilder().addSystemSeatIds(2).build()) shouldContainKey "question_to_one_seat"
                findings(gone, ask(1, 2)) shouldContainKey "no_question_when_out"
            }
        }

        test("people games come from the command line and keep whole-game limits") {
            val config =
                SimClientConfig
                    .parse(
                        listOf("--people-game", "seed=1", "decks=a;", "b", "--max-turns", "90"),
                        emptyMap(),
                    ).shouldNotBeNull()

            assertSoftly {
                config.peopleGames.map { it.toString() } shouldContain "seed=1 people=1,2 decks=a; b"
                config.maxTurns shouldBe 90
                config.gameTimeoutSeconds shouldBe 600
            }
        }
    })

/** A match that says exactly what a test tells it to. */
private class ScriptedTable : PeopleTable {
    val calls = mutableListOf<String>()
    val answered = mutableListOf<Pair<Int, Int>>()
    var onConnect: (Int) -> Unit = {}
    var onAnswer: (Int, ClientToGREMessage) -> Unit = { _, _ -> }
    var advise: (Int, GREToClientMessage) -> CopilotProposal = { _, question -> pass(question) }
    private val frames = ArrayDeque<DeliveredFrame>()
    private val connections = mutableMapOf<Int, Int>()
    private val questions = mutableMapOf<Int, GREToClientMessage>()

    fun game(
        line: String,
        seedIsListed: Boolean = true,
    ): PeopleGame {
        val spec = PeopleGameSpec.parse(line)
        val views = spec.people.associateWith { PersonView(it, InMemoryCardRepository()) }
        return PeopleGame(spec, spec.decks, this, views, emptyMap(), maxTurns = 100, seedIsListed, silenceMs = 0)
    }

    fun deliver(
        seat: Int,
        vararg messages: GREToClientMessage,
    ) {
        messages.lastOrNull(::isSimPrompt)?.let { questions[seat] = it }
        val event = GreToClientEvent.newBuilder().addAllGreToClientMessages(messages.toList())
        send(seat, MatchServiceToClientMessage.newBuilder().setGreToClientEvent(event).build())
    }

    fun end(
        seat: Int,
        winner: Int,
        result: ResultType = if (winner == 0) ResultType.Draw_a544 else ResultType.WinLoss,
        reason: ResultReason = ResultReason.Game_ae0a,
    ) {
        val room =
            MatchGameRoomInfo
                .newBuilder()
                .setStateType(MatchGameRoomStateType.MatchCompleted)
                .setFinalMatchResult(
                    FinalMatchResult.newBuilder().addResultList(
                        ResultSpec
                            .newBuilder()
                            .setWinningTeamId(winner)
                            .setResult(result)
                            .setReason(reason),
                    ),
                )
        val event = MatchGameRoomStateChangedEvent.newBuilder().setGameRoomInfo(room)
        send(seat, MatchServiceToClientMessage.newBuilder().setMatchGameRoomStateChangedEvent(event).build())
    }

    private fun send(
        seat: Int,
        message: MatchServiceToClientMessage,
    ) {
        frames += DeliveredFrame(seat, connections[seat] ?: 0, message)
    }

    override fun nextFrame(waitMs: Long) = frames.removeFirstOrNull()

    override fun isCurrent(frame: DeliveredFrame) = frame.connection == (connections[frame.seat] ?: 0)

    override fun advice(seat: Int) = advise(seat, questions.getValue(seat))

    override fun connect(seat: Int) {
        calls += "connect $seat"
        onConnect(seat)
    }

    override fun disconnect(seat: Int) {
        calls += "disconnect $seat"
        connections.merge(seat, 1, Int::plus)
    }

    override fun concede(seat: Int) {
        calls += "concede $seat"
    }

    override fun answer(
        seat: Int,
        message: ClientToGREMessage,
    ) {
        calls += "answer $seat"
        answered += seat to message.respId
        onAnswer(seat, message)
    }

    override fun engineThread(): Thread? = null

    override fun enginePosition() = "engine waits in the script"

    override fun close() = Unit
}

private fun pass(question: GREToClientMessage): CopilotProposal {
    val response =
        ClientToGREMessage
            .newBuilder()
            .setType(ClientMessageType.CancelActionReq_097b)
            .setRespId(question.msgId)
            .build()
    return CopilotProposal(
        "pass",
        "",
        question.systemSeatIdsList.first(),
        respId = question.msgId,
        responses =
            listOf(
                java.util.HexFormat
                    .of()
                    .formatHex(response.toByteArray()),
            ),
    )
}

private fun ask(
    seat: Int,
    msgId: Int,
): GREToClientMessage =
    GREToClientMessage
        .newBuilder()
        .setType(GREMessageType.SelectTargetsReq_695e)
        .setMsgId(msgId)
        .addSystemSeatIds(seat)
        .setSelectTargetsReq(SelectTargetsReq.getDefaultInstance())
        .build()

private fun full(
    gsId: Int,
    seat: Int,
    turn: Int = 1,
    life: Int = 20,
): GREToClientMessage =
    state(
        GameStateMessage
            .newBuilder()
            .setType(GameStateType.Full)
            .setGameStateId(gsId)
            .addAllPlayers(
                (1..3).map {
                    PlayerInfo
                        .newBuilder()
                        .setSystemSeatNumber(it)
                        .setLifeTotal(life)
                        .build()
                },
            ),
        turn,
        seat,
    )

private fun diff(
    gsId: Int,
    builtOn: Int,
): GREToClientMessage =
    state(
        GameStateMessage
            .newBuilder()
            .setType(GameStateType.Diff)
            .setGameStateId(gsId)
            .setPrevGameStateId(builtOn),
        1,
        1,
    )

private fun state(
    state: GameStateMessage.Builder,
    turn: Int,
    seat: Int,
): GREToClientMessage =
    GREToClientMessage
        .newBuilder()
        .setType(GREMessageType.GameStateMessage_695e)
        .setMsgId(1_000 + state.gameStateId)
        .addSystemSeatIds(seat)
        .setGameStateId(state.gameStateId)
        .setGameStateMessage(state.setTurnInfo(TurnInfo.newBuilder().setTurnNumber(turn)))
        .build()
