package leyline.tooling.simclient

import leyline.match.isStale
import leyline.tooling.artifact.SyntheticArtifactSink
import leyline.tooling.headless.clientMessage
import leyline.tooling.headless.performAction
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.ClientMessageType
import wotc.mtgo.gre.external.messaging.Messages.ClientToGREMessage
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.MatchGameRoomStateType
import wotc.mtgo.gre.external.messaging.Messages.MulliganOption
import wotc.mtgo.gre.external.messaging.Messages.MulliganResp
import wotc.mtgo.gre.external.messaging.Messages.ResultReason
import java.util.HexFormat

/** What the run of one [PeopleGameSpec] showed. [stall] names each waiting person, the open question and the engine's position. */
data class PeopleResult(
    val spec: PeopleGameSpec,
    /** Same decks, seed and events give the same digest when every seat is a person. */
    val digest: String,
    val answersBySeat: Map<Int, Int>,
    val eventsDone: List<String>,
    /** Questions with no usable advice, by question type and reason. */
    val unadvised: Map<String, Int>,
    val stall: String?,
)

/**
 * Plays one game with an independent synthetic player in every human seat. A player answers from the
 * advice for its own seat and is judged on its own messages ([PersonView]); nobody reads the game itself.
 */
internal class PeopleGame(
    private val spec: PeopleGameSpec,
    private val decks: List<String>,
    private val table: PeopleTable,
    private val views: Map<Int, PersonView>,
    private val logs: Map<Int, SyntheticArtifactSink>,
    private val maxTurns: Int,
    /** With a seed chosen by the run, a listed event may never come due and is no finding. */
    private val seedIsListed: Boolean = true,
    /** Silence that means nothing more is coming. It passes only in a failed game or while the table waits for a dropped player. */
    private val silenceMs: Long = 30_000,
) {
    private val ledgers = spec.people.associateWith { seat -> ActionAttemptLedger { views.getValue(seat).turnInfo.turnNumber } }
    private val pendingEvents = spec.events.toMutableList()
    private val eventsDone = mutableListOf<String>()
    private val away = mutableSetOf<Int>()
    private val left = mutableMapOf<Int, Int>()
    private val answers = sortedMapOf<Int, Int>()
    private val prompts = sortedMapOf<GREMessageType, Int>()
    private val unadvised = sortedMapOf<String, Int>()
    private val lastAdvice = mutableMapOf<Int, String>()
    private var digest = 1L
    private var messages = 0
    private var answeredTurn = 0
    private var answersThisTurn = 0
    private var lastAnswer = "no answer yet"

    @Volatile private var ending = RUNNING
    private var stall: String? = null

    private val turn: Int get() = views.values.maxOf { it.turnInfo.turnNumber }

    fun play(): GameStats {
        spec.people.forEach(table::connect)
        while (views.values.any { it.result == null }) {
            val frame = table.nextFrame(if (tableWaitsForDropped()) DROPPED_SILENCE_MS else silenceMs)
            when {
                frame != null -> take(frame)
                away.isNotEmpty() -> away.toList().forEach(::rejoin)
                else -> return stopped("table-stalled")
            }
            if (turn > maxTurns) return stopped("table-unfinished")
            if (answersThisTurn > ANSWERS_PER_TURN) return stopped("table-stalled")
        }
        val first = views.values.first()
        ending =
            when {
                first.drawn -> "draw"
                first.result == 0 -> "human-out"
                else -> "winner"
            }
        return finish()
    }

    /** Everyone still connected has answered, so the engine can only be asking a dropped player. */
    private fun tableWaitsForDropped() = away.isNotEmpty() && views.none { (seat, view) -> seat !in away && view.openQuestion != null }

    private fun take(frame: DeliveredFrame) {
        if (!table.isCurrent(frame)) return
        val view = views.getValue(frame.seat)
        if (frame.seat in away) view.report("silent_while_away", "a frame reached a dropped player")
        val message = frame.message
        if (message.hasMatchGameRoomStateChangedEvent()) {
            val room = message.matchGameRoomStateChangedEvent.gameRoomInfo
            if (room.stateType == MatchGameRoomStateType.MatchCompleted) {
                room.finalMatchResult.resultListList
                    .first()
                    .let { view.receiveResult(it) }
            }
            return
        }
        val batch = message.greToClientEvent.greToClientMessagesList
        messages += batch.size
        logs[frame.seat]?.writeBundle(batch)
        val questions = view.receive(batch)
        if (ending != RUNNING) return
        for (question in questions) {
            prompts.merge(question.type, 1, Int::plus)
            if (runEvents(frame.seat)) return
            if (frame.seat !in left) answerQuestion(frame.seat, question)
        }
    }

    /** Runs the events due at this question to [asked]; true when it cost [asked] its question. */
    private fun runEvents(asked: Int): Boolean {
        val due =
            pendingEvents.filter { event ->
                val moment =
                    event.whileAsked ?: event.seat.takeUnless { event.kind == SeatEventKind.Rejoin } ?: asked
                turn >= event.turn &&
                    moment == asked &&
                    (event.kind != SeatEventKind.Rejoin || event.seat in away)
            }
        for (event in due) {
            pendingEvents -= event
            when (event.kind) {
                SeatEventKind.Leave -> {
                    left[event.seat] = turn
                    views.getValue(event.seat).answered()
                    done(event.toString())
                    // Only a connected player can concede.
                    if (event.seat in away) rejoin(event.seat)
                    table.concede(event.seat)
                }
                SeatEventKind.Drop -> {
                    // A player who drops on its own question holds the table up at once; there is nothing to wait for.
                    val holdsTable = views.getValue(event.seat).openQuestion != null
                    table.disconnect(event.seat)
                    away += event.seat
                    views.getValue(event.seat).reconnect()
                    done(event.toString())
                    val rejoinsLater = pendingEvents.any { it.kind == SeatEventKind.Rejoin && it.seat == event.seat }
                    if (holdsTable && !rejoinsLater) rejoin(event.seat)
                }
                SeatEventKind.Rejoin -> rejoin(event.seat)
            }
        }
        return due.any { it.seat == asked && it.kind != SeatEventKind.Rejoin }
    }

    private fun rejoin(seat: Int) {
        away -= seat
        pendingEvents.removeAll { it.kind == SeatEventKind.Rejoin && it.seat == seat }
        done("rejoined=$seat@$turn")
        table.connect(seat)
    }

    private fun done(event: String) {
        eventsDone += event
        digest = digest * DIGEST_PRIME + event.hashCode()
    }

    private fun answerQuestion(
        seat: Int,
        question: GREToClientMessage,
    ) {
        val responses = if (question.hasMulliganReq()) listOf(keepHand().inReplyTo(question)) else advised(seat, question)
        if (responses.isEmpty()) return
        views.getValue(seat).answered()
        answers.merge(seat, 1, Int::plus)
        answersThisTurn = if (turn == answeredTurn) answersThisTurn + 1 else 1
        answeredTurn = turn
        lastAnswer =
            "seat $seat answered ${question.shortType} msgId=${question.msgId} (${lastAdvice[seat]}) with " +
            responses.joinToString { it.toString().replace(Regex("\\s+"), " ").trim() }
        for (response in responses) {
            digest = digest * DIGEST_PRIME + seat
            digest = digest * DIGEST_PRIME + response.toByteString().hashCode()
            table.answer(seat, response)
        }
    }

    private fun keepHand(): ClientToGREMessage =
        clientMessage(ClientMessageType.MulliganResp_097b) {
            mulliganResp = MulliganResp.newBuilder().setDecision(MulliganOption.AcceptHand).build()
        }

    private fun ClientToGREMessage.inReplyTo(question: GREToClientMessage): ClientToGREMessage =
        toBuilder().setGameStateId(question.gameStateId).setRespId(question.msgId).build()

    /** The advised answer. At priority, a play already tried this turn or no advice at all becomes a pass. */
    private fun advised(
        seat: Int,
        question: GREToClientMessage,
    ): List<ClientToGREMessage> {
        val proposal = table.advice(seat)
        if (proposal.respId != null && proposal.respId != question.msgId) {
            lastAdvice[seat] = "advice is for question ${proposal.respId}"
            return emptyList()
        }
        // Somebody left just now, so the engine withdrew this question and asks again.
        if (proposal.isStale) {
            lastAdvice[seat] = proposal.reason.orEmpty()
            return emptyList()
        }
        lastAdvice[seat] = "${proposal.intent} ${proposal.reason.orEmpty()}".trim()
        val responses = proposal.responses.map { ClientToGREMessage.parseFrom(HexFormat.of().parseHex(it)) }
        if (responses.isEmpty()) unadvised.merge("${question.shortType}: ${proposal.reason}", 1, Int::plus)
        if (!question.hasActionsAvailableReq()) return responses
        val action =
            responses
                .firstOrNull()
                ?.performActionResp
                ?.actionsList
                ?.firstOrNull()
        return if (action == null || isRepeat(seat, action)) listOf(PASS.inReplyTo(question)) else responses
    }

    /** The advisor has no memory: a play that changes nothing would otherwise be advised for ever. */
    private fun isRepeat(
        seat: Int,
        action: Action,
    ): Boolean {
        if (action.actionType == ActionType.Pass) return false
        val ledger = ledgers.getValue(seat)
        if (action.isSkippedBy(ledger.skipFingerprints())) {
            ledger.noteSkippedAlreadyTried()
            return true
        }
        ledger.markSubmitted(action.retryFingerprints(), action.actionType.name)
        return false
    }

    private fun stopped(reason: String): GameStats {
        ending = reason
        stall = position()
        return finish()
    }

    /** Who the game is waiting for, by seat, and what the engine is doing. */
    fun position(): String {
        val waiting =
            views.mapNotNull { (seat, view) ->
                view.openQuestion?.let {
                    "seat $seat has open ${it.shortType} msgId=${it.msgId} gsId=${it.gameStateId} (${lastAdvice[seat]})"
                }
            }
        val latest = views.values.maxBy { it.turnInfo.turnNumber }.turnInfo
        return listOf(
            "turn ${latest.turnNumber} ${latest.phase}/${latest.step} active=${latest.activePlayer} priority=${latest.priorityPlayer}",
            "$answersThisTurn answers in turn $answeredTurn, last: $lastAnswer",
            waiting.joinToString().ifEmpty { "no open question" },
            "dropped=$away left=${left.keys}",
            "engine ${table.enginePosition()}",
        ).joinToString("; ")
    }

    private val GREToClientMessage.shortType: String get() = type.name.substringBefore('_')

    private fun finish(): GameStats {
        table.close()
        // Whatever was still on its way belongs to the game too: a second result, or a question after the end.
        while (true) take(table.nextFrame(0) ?: break)
        if (ending in FINISHED) checkEnding()
        return stats(ending)
    }

    private fun checkEnding() {
        val expected = views.values.first().result
        views.values.filter { it.result != expected }.forEach {
            it.report("same_result_for_all", "got team ${it.result}, seat ${views.keys.first()} got $expected")
        }
        if (ending == "draw") checkDraw()
        if (ending == "human-out") checkNoWinner()
        for (event in pendingEvents) {
            if (seedIsListed) {
                views.getValue(event.seat).report("event_happened", "$event never came due in $turn turns")
            } else {
                eventsDone += "$event never came due"
            }
        }
    }

    /**
     * Without a person left the table ends though AI seats could play on, and no seat has won. The last
     * person to lose in play is often never shown as out, so with an AI seat only an ending by concession
     * is judged.
     */
    private fun checkNoWinner() {
        val hasAiSeat = spec.people.size < decks.size
        if (hasAiSeat && views.values.none { it.resultReason == ResultReason.Concede }) return
        val out = views.values.flatMap { it.outOnTurn.keys } + left.keys
        views.filterKeys { it !in out }.forEach { (seat, view) ->
            view.report("ends_without_winner", "the game named no winner in turn $turn while seat $seat was still in it")
        }
    }

    /** The rules draw a game when everyone still in it loses at once. Any other draw is a game cut short. */
    private fun checkDraw() {
        val latest = views.values.maxBy { it.turnInfo.turnNumber }
        val out = views.values.flatMap { it.outOnTurn.keys } + left.keys
        val stillIn = (1..decks.size).filter { it !in out && (latest.life[it] ?: 0) > 0 }
        if (stillIn.size > 1) {
            val leavers = left.filterValues { it == turn }.keys
            views.values.first().report(
                "draw_by_rules",
                "a draw in turn $turn with seats $stillIn still alive" +
                    if (leavers.isEmpty()) "" else ", when seat ${leavers.joinToString()} left",
            )
        }
    }

    fun stats(reason: String): GameStats {
        val all = views.values
        val finished = reason in FINISHED
        val winner = all.first().result?.takeIf { finished && it > 0 }
        val latest = all.maxBy { it.turnInfo.turnNumber }
        return GameStats(
            turn = turn,
            gameOver = finished,
            winnerSeat = winner,
            table =
                TableResult(
                    ending = reason,
                    winnerSeat = winner,
                    turn = turn,
                    phase = latest.turnInfo.phase.name,
                    activeSeat = latest.turnInfo.activePlayer,
                    prioritySeat = latest.turnInfo.priorityPlayer,
                    seats =
                        decks.mapIndexed { index, deck ->
                            TableSeat(index + 1, deck, latest.life[index + 1] ?: 0, latest.outOnTurn[index + 1])
                        },
                    lastRequest = null,
                ),
            finalLifeBySeat = latest.life.mapKeys { it.key.toString() },
            iterations = answers.values.sum(),
            totalMessages = messages,
            promptHistogram = prompts.toMap(),
            hitIterCap = false,
            completionReason = if (finished) "natural" else reason,
            validationViolationsByCheck = all.flatMap { it.findings.entries }.groupingBy { it.key }.fold(0) { n, e -> n + e.value },
            validationViolations = all.flatMap { it.findingSamples },
            knownAnnotationDetailKeys = all.flatMapTo(sortedSetOf()) { it.knownAnnotationDetailKeys },
            stalledPrompt = stall,
            skippedAlreadyTried = ledgers.values.sumOf { it.stats().skippedAlreadyTried },
            people = PeopleResult(spec, "%016x".format(digest), answers.toMap(), eventsDone.toList(), unadvised.toMap(), stall),
        )
    }

    private companion object {
        val PASS = performAction { actionType = ActionType.Pass }
        const val DIGEST_PRIME = 1_099_511_628_211L
        const val RUNNING = "running"
        val FINISHED = setOf("winner", "draw", "human-out")

        /** A real turn stays far below this, so more is one question asked again and again. */
        const val ANSWERS_PER_TURN = 1_000
        const val DROPPED_SILENCE_MS = 1_000L
    }
}

internal fun peopleToJson(people: PeopleResult): String =
    "{\"game\":${simJsonString(people.spec.toString())},\"digest\":${simJsonString(people.digest)}," +
        "\"answersBySeat\":${mapToJson(people.answersBySeat.mapKeys { it.key.toString() })}," +
        "\"eventsDone\":${stringsToJson(people.eventsDone)},\"unadvised\":${mapToJson(people.unadvised)}," +
        "\"stall\":${people.stall?.let(::simJsonString)}}"
