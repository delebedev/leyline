package leyline.bridge.coord

import leyline.bridge.types.SeatId
import leyline.game.PendingPromptCut
import leyline.game.bundle.LogicalSequencePlanner
import leyline.game.bundle.StagedTriggers
import wotc.mtgo.gre.external.messaging.Messages.ZoneType

/**
 * Removes the ability a question staged on [seat]'s stack once Forge has dropped it: a trigger put
 * there without a mode, or an activation cancelled at its mode request. The caller holds the feed lock.
 */
internal fun MatchCutCoordinator.retireStagedAbilityLocked(
    seat: SeatId,
    instanceId: Int,
    pending: PendingPromptCut<*>? = null,
) {
    val prior = bridge.projectionStateSnapshot()
    // The stack this seat holds now, which may have gained objects since the question.
    val stack =
        prior.viewerCursors[seat]
            ?.fullState
            ?.zonesList
            ?.firstOrNull { it.type == ZoneType.Stack }
            ?.objectInstanceIdsList
            .orEmpty()
    val planner = LogicalSequencePlanner(prior.sequence)
    val retired = StagedTriggers.retireUnchosen(seat.value, planner, instanceId, stack)
    try {
        cutInstaller.install(
            feed(seat),
            PreparedCut.prepare(prior, planner, listOf(retired), projection = null, closesPlaybackFrame = false),
            onFailure = { ex -> failPrompt(ex, pending = pending) },
        )
    } catch (ex: Exception) {
        failPrompt(ex, pending = pending)
    }
}
