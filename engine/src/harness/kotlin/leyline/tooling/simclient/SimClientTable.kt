package leyline.tooling.simclient

import com.google.common.eventbus.Subscribe
import forge.game.Game
import forge.game.event.GameEvent
import forge.game.player.Player
import leyline.bridge.types.SeatId
import leyline.game.state.GameBridge

/**
 * One seat of a Commander table when the run ended, null [outOnTurn] while it is alive. A deck table reads Forge's players;
 * a people game reads what the players were sent, which gives no [lossReason].
 */
data class TableSeat(
    val seat: Int,
    val deck: String,
    val life: Int,
    val outOnTurn: Int? = null,
    val lossReason: String? = null,
)

/** The last request the synthetic player got: the seats it was addressed to and the answer given, null while unanswered. */
data class TableRequest(
    val type: String,
    val askedSeats: List<Int>,
    val answer: String?,
)

/**
 * How a table of three or four ended. [ending] is `winner` or `draw` only when Forge finished the
 * game, `human-out` when the synthetic player lost while others play on, and otherwise the runner's
 * reason for stopping, such as `max-turns`, `turn-stall` or `exception`. A people game takes these from
 * the result its players got: `human-out` once every person has lost, `table-stalled` or
 * `table-unfinished` when it stopped, and no [lastRequest].
 */
data class TableResult(
    val ending: String,
    val winnerSeat: Int?,
    val turn: Int,
    val phase: String?,
    val activeSeat: Int?,
    val prioritySeat: Int?,
    val seats: List<TableSeat>,
    val lastRequest: TableRequest?,
)

/** Follows one table from the opening hands and reads its result from Forge's players. */
class TableRecorder(
    private val game: Game,
    private val bridge: GameBridge,
    private val decks: List<String>,
) {
    private val outOnTurn = mutableMapOf<Player, Int>()
    private val players =
        decks.indices.map { index ->
            checkNotNull(bridge.getPlayer(SeatId(index + 1))) { "No player in seat ${index + 1}" }
        }

    @Volatile var lastRequest: TableRequest? = null

    init {
        game.subscribeToEvents(this)
    }

    @Subscribe
    fun onGameEvent(
        @Suppress("UNUSED_PARAMETER") event: GameEvent,
    ) = noteLosses()

    private fun noteLosses() =
        synchronized(outOnTurn) {
            players.filter { it.hasLost() }.forEach { outOnTurn.putIfAbsent(it, game.phaseHandler.turn) }
        }

    /** The runner's own concession only ends the match for the client, so Forge's players show no loss from it. */
    fun result(stopReason: String): TableResult {
        noteLosses()
        // Shutting a match down also marks its game as over; only a game Forge finished has an outcome.
        val finished = game.outcome != null
        val winner = players.singleOrNull { it.outcome?.hasWon() == true }?.takeIf { finished }
        return TableResult(
            ending =
                when {
                    winner != null -> "winner"
                    finished -> "draw"
                    players.first().hasLost() -> "human-out"
                    else -> stopReason
                },
            winnerSeat = winner?.let(::seatOf),
            turn = game.phaseHandler.turn,
            phase = game.phaseHandler.phase?.name,
            activeSeat = game.phaseHandler.playerTurn?.let(::seatOf),
            prioritySeat = game.phaseHandler.priorityPlayer?.let(::seatOf),
            seats =
                players.mapIndexed { index, player ->
                    TableSeat(
                        seat = index + 1,
                        deck = decks[index],
                        life = player.life,
                        outOnTurn = synchronized(outOnTurn) { outOnTurn[player] },
                        lossReason = player.outcome?.lossState?.name,
                    )
                },
            lastRequest = lastRequest,
        )
    }

    private fun seatOf(player: Player): Int? = players.indexOf(player).takeIf { it >= 0 }?.plus(1)
}

fun tableToJson(table: TableResult): String =
    buildString {
        append("{\"ending\":${simJsonString(table.ending)},\"winnerSeat\":${table.winnerSeat},\"turn\":${table.turn},")
        append("\"phase\":${table.phase?.let(::simJsonString)},\"activeSeat\":${table.activeSeat},\"prioritySeat\":${table.prioritySeat},")
        append(
            table.seats.joinToString(",", "\"seats\":[", "],") {
                "{\"seat\":${it.seat},\"deck\":${simJsonString(it.deck)},\"life\":${it.life}," +
                    "\"outOnTurn\":${it.outOnTurn},\"lossReason\":${it.lossReason?.let(::simJsonString)}}"
            },
        )
        val request =
            table.lastRequest?.let {
                "{\"type\":${simJsonString(it.type)},\"askedSeats\":${it.askedSeats}," +
                    "\"answer\":${it.answer?.let(::simJsonString)}}"
            }
        append("\"lastRequest\":$request}")
    }
