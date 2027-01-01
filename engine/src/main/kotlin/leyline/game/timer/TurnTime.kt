package leyline.game.timer

import leyline.bridge.types.SeatId
import leyline.bridge.types.Seating
import leyline.game.annotations.detailInt
import leyline.game.codes.DetailKeys
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.AttackState
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.GameStateType
import wotc.mtgo.gre.external.messaging.Messages.Phase
import wotc.mtgo.gre.external.messaging.Messages.Step
import wotc.mtgo.gre.external.messaging.Messages.TimerType
import wotc.mtgo.gre.external.messaging.Messages.ZoneType

/**
 * What the committed states say about the turn, and the time each moment of it adds to the turn clocks
 * (protocol: stream/Timers, "Added time").
 */
internal class TurnTime {
    private var lastState = 0
    private var turn = 0
    private var activeSeats = emptySet<Int>()
    private var step: Pair<Int, Int>? = null
    private val combatCounted = mutableSetOf<Int>()
    private val attackers = mutableSetOf<Int>()

    /** The clock that measures a request to [seat] now. */
    fun clockOf(seat: Int): TimerType =
        when {
            activeSeats.isEmpty() -> TimerType.Prologue
            seat in activeSeats -> TimerType.ActivePlayer
            else -> TimerType.NonActivePlayer
        }

    /** The clocks after the state whose copies for each viewer are [copies]. States come in order; an older one changes nothing. */
    fun after(
        copies: List<GameStateMessage>,
        clocks: List<SeatClock>,
        nowMs: Long,
        seating: Seating? = null,
    ): List<SeatClock> {
        val id = copies.first().gameStateId
        if (id <= lastState) return clocks
        lastState = id
        val info = copies.map { it.turnInfo }.firstOrNull { it.phase != Phase.None_a549 }
        val annotations = copies.flatMap { it.annotationsList }
        var result = clocks
        if (info != null && info.turnNumber > turn) {
            turn = info.turnNumber
            activeSeats =
                if (info.activePlayer == 0) {
                    emptySet()
                } else {
                    val activeTeam = seating?.teamIdOf(SeatId(info.activePlayer)) ?: info.activePlayer
                    clocks.map { it.seat }.filterTo(mutableSetOf(info.activePlayer)) { seat ->
                        (seating?.teamIdOf(SeatId(seat)) ?: seat) == activeTeam
                    }
                }
            step = null
            attackers.clear()
            combatCounted.clear()
            result = result.map { it.turnBegan() }
        }
        if (activeSeats.isEmpty()) return result
        updateAttackers(copies)
        val damageStep = info?.step?.takeIf { annotations.any { AnnotationType.DamageDealt_af5a in it.typeList } }
        val steps =
            annotations.filter { AnnotationType.PhaseOrStepModified in it.typeList }.map {
                it.detailInt(DetailKeys.PHASE) to it.detailInt(DetailKeys.STEP)
            } +
                listOfNotNull(info?.let { it.phase.number to it.step.number })
        steps.distinct().forEach { next ->
            if (next != step) {
                step = next
                combatCounted.clear()
                if (happens(next, damageStep)) result = result.map { entered(next, it, nowMs) }
                if (next == END_COMBAT) attackers.clear()
            }
        }
        annotations
            .filter { AnnotationType.UserActionTaken in it.typeList && it.detailInt(DetailKeys.ACTION_TYPE) in COMPLETED_ACTIONS }
            .distinctBy { it.affectorId to it.affectedIdsList }
            .forEach { action ->
                result =
                    result.map { clock ->
                        when {
                            clock.seat != action.affectorId -> clock
                            clock.seat in activeSeats -> clock.extended(TimerType.ActivePlayer, ACTION_SEC)
                            else -> clock.refilled(TimerType.NonActivePlayer, ACTION_SEC, nowMs)
                        }
                    }
            }
        val priority = info?.priorityPlayer ?: 0
        return if (priority == 0) result else result.map { if (it.seat == priority) it else it.priorityLeft() }
    }

    /** A Diff can omit unchanged attackers or retire one through a zone change. */
    private fun updateAttackers(copies: List<GameStateMessage>) {
        if (copies.any { it.type == GameStateType.Full }) attackers.clear()
        for (state in copies) {
            for (obj in state.gameObjectsList) {
                if (obj.attackState == AttackState.Attacking) attackers.add(obj.instanceId) else attackers.remove(obj.instanceId)
            }
            attackers.removeAll(state.diffDeletedInstanceIdsList.toSet())
            state.zonesList.firstOrNull { it.type == ZoneType.Battlefield }?.let { attackers.retainAll(it.objectInstanceIdsList.toSet()) }
        }
    }

    /**
     * The states also name the steps that Forge passes over: all after an attack without attackers, and one for
     * first strike in every combat. Damage can arrive with the deletion of the last attacker after
     * state-based actions. Only the state's own step owns that damage, even with several phase rows.
     */
    private fun happens(
        step: Pair<Int, Int>,
        damageStep: Step?,
    ) = when (step) {
        DECLARE_BLOCK -> attackers.isNotEmpty()
        COMBAT_DAMAGE -> damageStep == Step.CombatDamage_a2cb || attackers.isNotEmpty()
        FIRST_STRIKE_DAMAGE -> damageStep == Step.FirstStrikeDamage_a2cb
        else -> true
    }

    private fun entered(
        step: Pair<Int, Int>,
        clock: SeatClock,
        nowMs: Long,
    ): SeatClock {
        val ownTurn = clock.seat in activeSeats
        return when (step) {
            BEGIN_COMBAT ->
                if (ownTurn) clock else clock.refilled(TimerType.NonActivePlayer, 15, nowMs)
            DECLARE_BLOCK ->
                if (ownTurn) clock.extended(TimerType.ActivePlayer, 15) else clock.extended(TimerType.NonActivePlayer, 10)
            FIRST_STRIKE_DAMAGE, COMBAT_DAMAGE ->
                if (ownTurn) clock.extended(TimerType.ActivePlayer, 7) else clock.refilled(TimerType.NonActivePlayer, 7, nowMs)
            SECOND_MAIN ->
                if (ownTurn) clock else clock.extended(TimerType.NonActivePlayer, 15)
            else -> clock
        }
    }

    /** The active player chooses attackers for the first time this step, out of [able]. */
    fun attack(
        clock: SeatClock,
        able: Int,
        opposing: Int,
    ): SeatClock =
        firstCount(clock, able) {
            it.extended(TimerType.ActivePlayer, 20 + 2 * minOf(able, opposing))
        }

    /** A defending player chooses blockers for the first time this step, out of [able]. */
    fun block(
        clock: SeatClock,
        able: Int,
        attackers: Int,
    ): SeatClock =
        firstCount(clock, able) {
            it.extended(TimerType.NonActivePlayer, 3 * minOf(able, attackers))
        }

    private fun firstCount(
        clock: SeatClock,
        able: Int,
        add: (SeatClock) -> SeatClock,
    ): SeatClock {
        if (able == 0 || !combatCounted.add(clock.seat)) return clock
        return add(clock)
    }

    internal companion object {
        /** What one completed action adds. */
        const val ACTION_SEC = 7

        private val BEGIN_COMBAT = Phase.Combat_a549.number to Step.BeginCombat_a2cb.number
        private val DECLARE_BLOCK = Phase.Combat_a549.number to Step.DeclareBlock_a2cb.number
        private val FIRST_STRIKE_DAMAGE = Phase.Combat_a549.number to Step.FirstStrikeDamage_a2cb.number
        private val COMBAT_DAMAGE = Phase.Combat_a549.number to Step.CombatDamage_a2cb.number
        private val END_COMBAT = Phase.Combat_a549.number to Step.EndCombat_a2cb.number
        private val SECOND_MAIN = Phase.Main2_a549.number to Step.None_a2cb.number
        private val COMPLETED_ACTIONS =
            setOf(
                ActionType.Play_add3,
                ActionType.PlayMdfc,
                ActionType.Activate_add3,
                ActionType.Cast,
                ActionType.CastMdfc,
                ActionType.CastAdventure,
                ActionType.CastOmen,
                ActionType.CastLeft,
                ActionType.CastRight,
                ActionType.CastPrototype,
                ActionType.CastLeftRoom,
                ActionType.CastRightRoom,
            ).mapTo(mutableSetOf()) { it.number }
    }
}
