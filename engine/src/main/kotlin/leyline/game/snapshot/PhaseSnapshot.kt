package leyline.game.snapshot

import forge.game.combat.Combat
import forge.game.phase.PhaseHandler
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
    /** The step that follows when nobody acts, or null when the turn ends after this one. */
    val next: PhaseType? = null,
    val activePlayers: Set<SeatId> = setOf(activePlayer),
) {
    /** Whether [earlier] is this same step of this turn, whose step row the viewer already has. */
    fun continuesStepOf(earlier: PhaseSnapshot?): Boolean =
        earlier != null &&
            earlier.turn == turn &&
            earlier.activePlayer == activePlayer &&
            earlier.phase == phase &&
            earlier.combatNumber == combatNumber
}

/**
 * The phase this turn goes to next, in Forge's order: an added phase first, then the turn's
 * own sequence. Steps Forge will pass over are left out: the first draw when the format
 * skips it, the rest of a combat without attackers, and first-strike damage when no creature
 * in combat has first or double strike.
 * An effect that skips a phase is not known until that phase begins.
 */
internal fun PhaseHandler.nextPhase(): PhaseType? {
    val current = phase ?: return null
    if (current == PhaseType.CLEANUP) return null
    val next =
        PhaseType.entries.firstOrNull { hasExtraPhaseAfter(current, it) }
            ?: PhaseType.getNext(current, playerTurn.isPhasesReversed)
    val game = playerTurn.game
    val skipsFirstDraw = !game.rules.isArchenemyCommander && (game.players.size == 2 || game.rules.hasSharedTeamTurns())
    val noAttackers = combat?.attackers.isNullOrEmpty()
    return when {
        next == PhaseType.DRAW && turn == 1 && skipsFirstDraw -> PhaseType.MAIN1
        next == PhaseType.COMBAT_DECLARE_BLOCKERS && noAttackers -> PhaseType.COMBAT_END
        next == PhaseType.COMBAT_FIRST_STRIKE_DAMAGE && combat?.hasFirstStriker() != true -> PhaseType.COMBAT_DAMAGE
        else -> next
    }
}

private fun Combat.hasFirstStriker(): Boolean = (attackers + allBlockers).any { it.hasFirstStrike() || it.hasDoubleStrike() }
