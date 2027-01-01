package leyline.bridge.coord

import leyline.bridge.types.SeatId
import leyline.config.MatchTimers
import leyline.game.bundle.LogicalSequencePlanner
import leyline.game.bundle.PROMPT_GRE_TYPES
import leyline.game.timer.SeatClock
import leyline.game.timer.SeatTimer
import leyline.game.timer.TurnTime
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.ClientToGREMessage
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.ResultReason
import wotc.mtgo.gre.external.messaging.Messages.TimerStateMessage
import wotc.mtgo.gre.external.messaging.Messages.TimerType
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Every seat's timers as they stood when one cut was committed. */
internal data class ClockReading(
    val atMs: Long,
    val timers: List<SeatTimer>,
    /** The timers at each state of the cut but the last, by state ID. */
    val atStates: Map<Int, List<SeatTimer>> = emptyMap(),
    val turnClocks: Boolean = false,
    /** Requests that started a clock between states need a separate reading once the request is committed. */
    val restate: List<SeatId> = emptyList(),
)

/**
 * Runs the seats' clocks. A person's clock runs while a request to that seat is open, so the time the
 * engine takes is nobody's. In inactivity-only games a computer's clock runs while no person has a
 * request. With turn clocks no computer clock runs.
 *
 * Every state is read and changed under the coordinator feed lock, in the order the output is committed.
 */
internal class MatchClocks(
    private val owner: MatchCutCoordinator,
) {
    /** Milliseconds from any fixed start. */
    internal var now: () -> Long = { System.nanoTime() / 1_000_000 }

    private var clocks = emptyMap<SeatId, SeatClock>()
    private val asked = mutableSetOf<SeatId>()

    /** What to go back to if the answer being handled settles nothing. */
    private data class BeforeAnswer(
        /** Stopped at the moment the answer arrived. */
        val clock: SeatClock,
        /** The mulligan question answered, because Forge can ask the next one while this answer is handled. */
        val mulliganPrompt: Int?,
    )

    private val beforeAnswer = mutableMapOf<SeatId, BeforeAnswer>()

    private var turnTime = TurnTime()
    private val declaringAttackers = mutableSetOf<SeatId>()

    private var deadline: CompletableFuture<Unit>? = null

    val enabled: Boolean
        get() = owner.bridge.engineSettings.timer != MatchTimers.Off

    private val turnClocks: Boolean
        get() = owner.bridge.engineSettings.timer == MatchTimers.TurnClocks

    fun reading(): ClockReading? {
        if (!ready()) return null
        return ClockReading(now(), timers(), turnClocks = turnClocks)
    }

    private fun timers() = clocks.values.flatMap { it.timers }

    /**
     * Moves the clocks through the states of a new cut, starts the clock of each viewer that the cut asks
     * something, and reads them.
     */
    fun outputCommitted(outputs: List<PreparedViewerOutput>): ClockReading? {
        if (!ready()) return null
        if (owner.gameOver.committed() != null) return reading()
        val atStates = if (turnClocks) followStates(outputs) else emptyMap()
        val restate = mutableListOf<SeatId>()
        outputs.forEach { output ->
            val seatId = output.seatId
            val questions = output.batches.flatten().filter { it.asks(seatId) }
            if (owner.bridge.isInteractiveSeat(seatId) && questions.isNotEmpty()) {
                beforeAnswer -= seatId
                if (turnClocks) {
                    if (questions.any { it.hasDeclareAttackersReq() }) declaringAttackers += seatId
                    questions.forEach { question -> update(seatId) { countCombat(question, it) } }
                    if (atStates.isEmpty() && seatId !in asked) restate += seatId
                }
                requested(seatId)
            }
        }
        // The last state shows the clocks after the question that comes with it.
        return reading()?.copy(atStates = atStates - setOfNotNull(atStates.keys.maxOrNull()), restate = restate)
    }

    /** Forge can reject a submission and ask again before reaching its declaration completion hook. */
    fun attackersDeclared() {
        declaringAttackers.forEach { seat -> update(seat) { it.extended(TimerType.ActivePlayer, TurnTime.ACTION_SEC) } }
        declaringAttackers.clear()
    }

    private fun followStates(outputs: List<PreparedViewerOutput>): Map<Int, List<SeatTimer>> =
        outputs
            .flatMap { it.batches.flatten() }
            .filter { it.hasGameStateMessage() }
            .map { it.gameStateMessage }
            .groupBy { it.gameStateId }
            .toSortedMap()
            .mapValues { (_, copies) ->
                clocks = turnTime.after(copies, clocks.values.toList(), now(), owner.bridge.seating).associateBy { SeatId(it.seat) }
                timers()
            }

    private fun countCombat(
        question: GREToClientMessage,
        clock: SeatClock,
    ): SeatClock {
        val seating = owner.bridge.seating
        val teamId = seating.teamIdOf(SeatId(clock.seat))
        val opponents = owner.bridge.seatIds.filter { seating.teamIdOf(it) != teamId }
        return when {
            question.hasDeclareAttackersReq() ->
                turnTime.attack(
                    clock,
                    able =
                        question.declareAttackersReq.qualifiedAttackersList
                            .distinctBy { it.attackerInstanceId }
                            .size,
                    opposing =
                        opponents.sumOf {
                            owner.bridge
                                .getPlayer(it)
                                ?.creaturesInPlay
                                ?.size ?: 0
                        },
                )
            question.hasDeclareBlockersReq() ->
                turnTime.block(
                    clock,
                    able = question.declareBlockersReq.blockersCount,
                    attackers =
                        owner.bridge
                            .getGame()
                            ?.combat
                            ?.attackers
                            ?.size ?: 0,
                )
            else -> clock
        }
    }

    /**
     * Runs [handle] on an [answer] from [seatId]. The clock stops when the answer arrives. An answer that
     * leaves the request open is no answer, and the clock goes on as if it had not come. An answer that
     * arrives after a loss on time, or from a player who has left the table, is dropped.
     */
    fun answering(
        seatId: SeatId,
        answer: ClientToGREMessage,
        handle: () -> Unit,
    ) {
        synchronized(owner.feedLock) {
            if (owner.gameOver.committed()?.reason == ResultReason.Timeout_ae0a) return
            if (enabled && owner.bridge.departure(seatId).left) return
            if (ready() && seatId in asked) {
                val clock = clocks.getValue(seatId)
                beforeAnswer[seatId] = BeforeAnswer(clock.withdrawn(now()), openMulliganPrompt(seatId))
                settled(seatId, clock.after(answer))
            }
        }
        try {
            handle()
        } finally {
            synchronized(owner.feedLock) {
                goOnIfStillAsked(seatId)
            }
        }
    }

    private fun SeatClock.after(answer: ClientToGREMessage): SeatClock {
        val answered = answered(now())
        return when {
            // Done in a mana-source payment is also Pass. The player is still casting.
            turnClocks &&
                answer.performActionResp.actionsList.any { it.actionType == ActionType.Pass } &&
                owner.promptRuntimes(SeatId(seat)).manaSourcePayments.current() == null -> answered.priorityLeft()
            else -> answered
        }
    }

    /**
     * What the player sent was refused, so the clock goes on as if it had not come.
     * Asking again, now or in a moment, does not give new time.
     */
    fun notAnswered(seatId: SeatId) {
        check(Thread.holdsLock(owner.feedLock)) { "Clock change requires coordinator feed ownership" }
        val before = beforeAnswer[seatId] ?: return
        goOnIfStillAsked(seatId)
        if (seatId !in asked) update(seatId) { before.clock }
    }

    /** What the player sent was a concession: their clock runs until the game's last states stop it. */
    fun conceded(seatId: SeatId) {
        synchronized(owner.feedLock) {
            val before = beforeAnswer.remove(seatId) ?: return
            update(seatId) { before.clock }
            requested(seatId)
        }
    }

    /** The player is out while the others play on. Their clock keeps the time it shows. */
    fun left(seatId: SeatId) {
        synchronized(owner.feedLock) {
            notAnswered(seatId)
            withdrawn(seatId)
        }
    }

    /** The open request to [seatId] is gone without an answer. */
    fun withdrawn(seatId: SeatId) {
        synchronized(owner.feedLock) {
            clocks[seatId]?.takeIf { seatId in asked }?.let { settled(seatId, it.withdrawn(now())) }
        }
    }

    /**
     * Does what is due by now: starts the turn clock of a seat whose delay ran out, and ends the game for a
     * player whose time is used up. The computer never loses on time: its thinking
     * has its own limit, and Forge cannot be stopped in the middle of it.
     */
    fun checkDeadline() {
        val playsOn = owner.bridge.playsOnAfterForfeit
        val loser =
            synchronized(owner.feedLock) {
                if (owner.failure() != null || owner.gameOver.committed() != null) return
                asked.filter { seat -> clocks.getValue(seat).delayEndsAtMs().let { it != null && it <= now() } }.forEach(::delayOver)
                val late =
                    asked.firstOrNull { seat ->
                        losesAt(seat).let { it != null && it <= now() } &&
                            isAsked(seat, openMulliganPrompt(seat))
                    }
                if (late == null) {
                    watchDeadline()
                    return
                }
                // Decided under the lock, so an answer that comes now is too late.
                if (playsOn) owner.bridge.departure(late).leaveOutOfTime() else owner.gameOver.publishTimeout(late)
                late
            }
        if (playsOn) owner.bridge.leaveTable(loser) else owner.bridge.stopAfterForfeit()
    }

    private fun delayOver(seatId: SeatId) {
        update(seatId) { it.at(now()) }
        restate(seatId)
    }

    /** Publish after the request so its response ID remains the prompt horizon. */
    fun restate(seatId: SeatId) {
        check(Thread.holdsLock(owner.feedLock))
        val prior = owner.bridge.projectionStateSnapshot()
        val planner = LogicalSequencePlanner(prior.sequence)
        val viewers = owner.viewerRoutes().map { it.viewer.seatId }
        val message =
            GREToClientMessage
                .newBuilder()
                .setType(GREMessageType.TimerStateMessage_695e)
                .setMsgId(planner.nextMsgId())
                .setGameStateId(planner.currentGsId())
                .addAllSystemSeatIds(viewers.map { it.value })
                .setTimerStateMessage(
                    TimerStateMessage
                        .newBuilder()
                        .setSeatId(seatId.value)
                        .addAllTimers(clocks.getValue(seatId).timers.map { it.info(now()) }),
                ).build()
        val outputs = viewers.map { PreparedViewerOutput(it, listOf(listOf(message))) }
        owner.cutInstaller.install(
            PreparedCut.prepareForViewers(prior, planner, outputs, projection = null, closesPlaybackFrame = false),
        ) { owner.fail(it) }
    }

    /** Nobody waits for the result of the wake-up, so a failure must end the match itself. */
    private fun checkDeadlineOrFail() {
        try {
            checkDeadline()
        } catch (ex: Exception) {
            log.error("A player's time ran out and the game could not go on", ex)
            owner.fail(ex)
        }
    }

    private fun losesAt(seatId: SeatId) = clocks.getValue(seatId).losesAtMs()

    private fun watchDeadline() {
        deadline?.cancel(false)
        val next = asked.mapNotNull { clocks.getValue(it).delayEndsAtMs() ?: losesAt(it) }.minOrNull()
        deadline =
            next?.let { at ->
                CompletableFuture<Unit>()
                    .completeOnTimeout(Unit, (at - now()).coerceAtLeast(MIN_WAIT_MS), TimeUnit.MILLISECONDS)
                    .also { it.thenRunAsync(::checkDeadlineOrFail) }
            }
    }

    fun reset() {
        check(Thread.holdsLock(owner.feedLock)) { "Clock reset requires coordinator feed ownership" }
        clocks = emptyMap()
        turnTime = TurnTime()
        stop()
    }

    /** Nothing runs out any more. */
    fun stop() {
        asked.clear()
        declaringAttackers.clear()
        beforeAnswer.clear()
        watchDeadline()
    }

    /**
     * The game is about to end for [reason]. A decided game ends with the computer's move, if its clock
     * was running. On concession the first final state leaves a running `Inactivity` running,
     * and returns the turn clocks and delay to their starting values.
     */
    fun ending(reason: ResultReason) {
        stop()
        if (reason == ResultReason.Concede) {
            clocks = clocks.mapValues { (_, clock) -> clock.turnBegan() }
            return
        }
        if (reason == ResultReason.Game_ae0a) computers().forEach { seat -> update(seat) { it.answered(now()) } }
        ended()
    }

    /** The last states are committed: every clock stands still. */
    fun ended() {
        val end = now()
        clocks = clocks.mapValues { (_, clock) -> clock.ended(end) }
    }

    private fun goOnIfStillAsked(seatId: SeatId) {
        val before = beforeAnswer.remove(seatId) ?: return
        if (!isAsked(seatId, before.mulliganPrompt)) return
        update(seatId) { before.clock }
        requested(seatId)
    }

    private fun requested(seatId: SeatId) {
        asked += seatId
        update(seatId) { it.requested(now(), turnTime.clockOf(seatId.value)) }
        computers().forEach { seat -> update(seat) { it.answered(now()) } }
        watchDeadline()
    }

    private fun settled(
        seatId: SeatId,
        clock: SeatClock,
    ) {
        asked -= seatId
        update(seatId) { clock }
        if (asked.isEmpty()) computers().forEach { seat -> update(seat) { it.requested(now()) } }
        watchDeadline()
    }

    /** The seats whose thinking an inactivity clock shows. No format has a turn clock for a computer. */
    private fun computers() = if (turnClocks) emptyList() else clocks.keys.filterNot(owner.bridge::isInteractiveSeat)

    private fun update(
        seatId: SeatId,
        change: (SeatClock) -> SeatClock,
    ) {
        clocks = clocks + (seatId to change(clocks.getValue(seatId)))
    }

    private fun ready(): Boolean {
        if (!enabled) return false
        if (clocks.isEmpty()) {
            clocks =
                owner.bridge.seatIds.associateWith {
                    if (turnClocks) SeatClock.turnClocks(it.value) else SeatClock.inactivityOnly(it.value)
                }
        }
        return clocks.isNotEmpty()
    }

    private fun isAsked(
        seatId: SeatId,
        mulliganPrompt: Int?,
    ): Boolean =
        owner.gameOver.committed() == null &&
            !owner.bridge.departure(seatId).left &&
            (
                owner.actions.reconnectHorizon(seatId) != null ||
                    owner.lifecycle.pendingPrompt(seatId) != null ||
                    (mulliganPrompt != null && mulliganPrompt == openMulliganPrompt(seatId))
            )

    private fun openMulliganPrompt(seatId: SeatId) = owner.bridge.mulliganBridge(seatId).unansweredPrompt()

    /**
     * The server chooses the starting player itself, so that request waits for nobody. A `PromptReq` only
     * tells something, such as the result of a coin flip.
     */
    private fun GREToClientMessage.asks(seatId: SeatId) =
        type in PROMPT_GRE_TYPES && type !in ASKS_NOTHING && seatId.value in systemSeatIdsList

    private companion object {
        val log: Logger = LoggerFactory.getLogger(MatchClocks::class.java)
        val ASKS_NOTHING = setOf(GREMessageType.ChooseStartingPlayerReq_695e, GREMessageType.PromptReq)
        const val MIN_WAIT_MS = 10L
    }
}
