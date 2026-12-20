package leyline.game.snapshot

import forge.game.phase.PhaseType
import leyline.bridge.types.SeatId

/**
 * Phase/step + active player + priority player. `PhaseType` is a Forge enum
 * (value class, safe to hold in immutable data); it never references the live game.
 */
data class PhaseSnapshot(
    val turn: Int,
    val activePlayer: SeatId,
    val priorityPlayer: SeatId?,
    val phase: PhaseType?,
    val combatNumber: Int = 0,
) {
    /** Whether [earlier] is this same step of this turn, whose step row the viewer already has. */
    fun continuesStepOf(earlier: PhaseSnapshot?): Boolean =
        earlier != null &&
            earlier.turn == turn &&
            earlier.activePlayer == activePlayer &&
            earlier.phase == phase &&
            earlier.combatNumber == combatNumber
}
