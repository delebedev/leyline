package leyline.tooling.simclient

import leyline.game.bundle.InvariantChecker
import leyline.game.bundle.InvariantSelection
import leyline.game.data.CardRepository
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameStateType
import wotc.mtgo.gre.external.messaging.Messages.PlayerStatus
import wotc.mtgo.gre.external.messaging.Messages.TurnInfo

/**
 * What one person at the table has received, and the checks on it. It sees only the messages
 * delivered to [seat], so a finding here is something that player's client would have met.
 */
internal class PersonView(
    val seat: Int,
    private val cardRepository: CardRepository,
) {
    private var checker = newChecker()
    private val receivedStates = mutableSetOf<Int>()
    private val counts = sortedMapOf<String, Int>()
    private val samples = mutableListOf<String>()
    private val knownDetailKeys = sortedSetOf<String>()
    private var results = 0

    /** The latest question to this player, null once answered. */
    var openQuestion: GREToClientMessage? = null
        private set

    var turnInfo: TurnInfo = TurnInfo.getDefaultInstance()
        private set

    /** Life by seat, as last shown to this player. */
    val life = sortedMapOf<Int, Int>()

    /** Seats this player was shown as out of the game, with the turn it was shown. */
    val outOnTurn = sortedMapOf<Int, Int>()

    /** Winning team of the match result this player got; 0 is a draw, null while the game runs. */
    var result: Int? = null
        private set

    val findings: Map<String, Int> get() = counts
    val findingSamples: List<String> get() = samples
    val knownAnnotationDetailKeys: Set<String> get() = knownDetailKeys + checker.knownAnnotationDetailKeys

    /** Takes one delivered batch and returns the questions in it. */
    fun receive(batch: List<GREToClientMessage>): List<GREToClientMessage> {
        val reported = checker.violations.size
        batch.forEach(::observe)
        checker.processAll(batch)
        checker.violations.drop(reported).forEach { report(it.check, "gsId=${it.gsId} ${it.message}") }
        return batch.filter(::isQuestion).onEach { openQuestion = it }
    }

    fun answered() {
        openQuestion = null
    }

    fun receiveResult(winningTeam: Int) {
        results++
        if (results > 1) report("game_ends_once", "result $results names team $winningTeam after team $result")
        result = winningTeam
    }

    /** A client that connects again starts from nothing, so its next update must be a full state. */
    fun reconnect() {
        knownDetailKeys += checker.knownAnnotationDetailKeys
        checker = newChecker()
        receivedStates.clear()
        openQuestion = null
    }

    fun report(
        check: String,
        detail: String,
    ) {
        counts.merge(check, 1, Int::plus)
        if (samples.size < MAX_SAMPLES) samples += "seat $seat turn ${turnInfo.turnNumber} $check: $detail"
    }

    private fun observe(message: GREToClientMessage) {
        val seats = message.systemSeatIdsList
        if (seats.isNotEmpty() && seat !in seats) report("addressed_to_receiver", "${message.type} is for $seats")
        if (isQuestion(message) && seats != listOf(seat)) report("question_to_one_seat", "${message.type} asks $seats")
        if (isQuestion(message) &&
            seat in outOnTurn &&
            result == null
        ) {
            report("no_question_when_out", "${message.type} after it left the game")
        }
        if (!message.hasGameStateMessage()) return
        val state = message.gameStateMessage
        if (state.type == GameStateType.Diff && state.prevGameStateId !in receivedStates) {
            report(
                "builds_on_received_state",
                "state ${state.gameStateId} (${state.update}) builds on ${state.prevGameStateId}, never sent to it",
            )
        }
        receivedStates += state.gameStateId
        if (state.hasTurnInfo()) turnInfo = state.turnInfo
        for (player in state.playersList) {
            life[player.systemSeatNumber] = player.lifeTotal
            if (player.status == PlayerStatus.Removed_a1c6) outOnTurn.putIfAbsent(player.systemSeatNumber, turnInfo.turnNumber)
        }
    }

    private fun newChecker() = InvariantChecker(InvariantSelection.protocolFacts(), cardRepository)

    private companion object {
        const val MAX_SAMPLES = 12

        fun isQuestion(message: GREToClientMessage): Boolean = isSimPrompt(message) && !message.hasIntermissionReq()
    }
}
