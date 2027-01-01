package leyline.game.mapping

import forge.game.phase.PhaseType
import leyline.game.snapshot.ForgeCounterSnapshot
import leyline.game.snapshot.GsmSnapshot
import leyline.game.snapshot.SeatSnapshot
import leyline.game.timer.SeatClock
import wotc.mtgo.gre.external.messaging.Messages.*

/**
 * Maps phase info and player seat state to client proto types.
 *
 * Pure functions — no bridge access, no side effects.
 */
object PlayerMapper {
    /**
     * Reads seat state from [GsmSnapshot] and builds the [PlayerInfo] proto.
     *
     * When [seatId] is not present in [snap.seats] (e.g. player disconnected or
     * snapshot taken before seats were populated), returns a bare proto with only
     * the fixed fields (systemSeatNumber, teamId, status, controllerSeatId,
     * controllerType, timerIds) — life/startingLife/maxHandSize default to 0.
     */
    fun buildFromSnapshot(
        snap: GsmSnapshot,
        seatId: Int,
    ): PlayerInfo {
        val builder =
            PlayerInfo
                .newBuilder()
                .setSystemSeatNumber(seatId)
                .setTeamId(seatId)
                .setStatus(PlayerStatus.InGame_a1c6)
                .setControllerSeatId(seatId)
                .setControllerType(ControllerType.Player_abfa)
                .addTimerIds(seatId)
        val seat = snap.seats.firstOrNull { it.seatId.value == seatId }
        if (seat != null) {
            builder
                .setStatus(if (seat.eliminated) PlayerStatus.Removed_a1c6 else PlayerStatus.InGame_a1c6)
                .setTeamId(seat.teamId)
                .setLifeTotal(seat.life)
                .setStartingLifeTotal(seat.startingLife)
                .setMaxHandSize(seat.maxHandSize)
                .addAllForgeCounters(seat.forgeCounters.map(ForgeCounterSnapshot::toProto))
            for (mana in seat.manaPool) {
                val manaBuilder =
                    ManaInfo
                        .newBuilder()
                        .setManaId(mana.manaId)
                        .setColor(mana.color)
                        .setSrcInstanceId(mana.srcInstanceId)
                        .setAbilityGrpId(mana.abilityGrpId)
                        .setCount(mana.count)
                mana.specs.forEach { spec ->
                    manaBuilder.addSpecs(ManaInfo.Spec.newBuilder().setType(spec))
                }
                builder.addManaPool(manaBuilder)
            }
        }
        return builder.build()
    }

    fun buildTeams(seats: List<SeatSnapshot>): List<TeamInfo> =
        seats.groupBy { it.teamId }.map { (id, members) ->
            TeamInfo
                .newBuilder()
                .setId(id)
                .addAllPlayerIds(members.map { it.seatId.value })
                .setStatus(if (members.all { it.eliminated }) TeamStatus.Removed_a458 else TeamStatus.InGame_a458)
                .build()
        }

    /** One inactivity timer per seat, which nothing moves. */
    fun buildTimers(seats: List<Int>): List<TimerInfo> =
        seats.flatMap { seat ->
            SeatClock.inactivityOnly(seat).timers.map {
                it
                    .info(0)
                    .toBuilder()
                    .setRunning(seat == 2)
                    .build()
            }
        }

    fun mapPhase(phase: PhaseType?): Phase =
        when (phase) {
            null -> Phase.None_a549
            PhaseType.UNTAP, PhaseType.UPKEEP, PhaseType.DRAW -> Phase.Beginning_a549
            PhaseType.MAIN1 -> Phase.Main1_a549
            PhaseType.COMBAT_BEGIN, PhaseType.COMBAT_DECLARE_ATTACKERS,
            PhaseType.COMBAT_DECLARE_BLOCKERS, PhaseType.COMBAT_FIRST_STRIKE_DAMAGE,
            PhaseType.COMBAT_DAMAGE, PhaseType.COMBAT_END,
            -> Phase.Combat_a549
            PhaseType.MAIN2 -> Phase.Main2_a549
            PhaseType.END_OF_TURN, PhaseType.CLEANUP -> Phase.Ending_a549
        }

    fun mapStep(phase: PhaseType?): Step =
        when (phase) {
            null -> Step.None_a2cb
            PhaseType.UNTAP -> Step.Untap
            PhaseType.UPKEEP -> Step.Upkeep_a2cb
            PhaseType.DRAW -> Step.Draw_a2cb
            PhaseType.MAIN1, PhaseType.MAIN2 -> Step.None_a2cb
            PhaseType.COMBAT_BEGIN -> Step.BeginCombat_a2cb
            PhaseType.COMBAT_DECLARE_ATTACKERS -> Step.DeclareAttack_a2cb
            PhaseType.COMBAT_DECLARE_BLOCKERS -> Step.DeclareBlock_a2cb
            PhaseType.COMBAT_FIRST_STRIKE_DAMAGE -> Step.FirstStrikeDamage_a2cb
            PhaseType.COMBAT_DAMAGE -> Step.CombatDamage_a2cb
            PhaseType.COMBAT_END -> Step.EndCombat_a2cb
            PhaseType.END_OF_TURN -> Step.End_a2cb
            PhaseType.CLEANUP -> Step.Cleanup_a2cb
        }
}
