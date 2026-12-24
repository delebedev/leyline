package leyline.tooling.simclient

import leyline.bridge.types.SeatId
import leyline.copilot.SnapshotConsult
import leyline.copilot.SnapshotDecisionConsult
import leyline.copilot.SnapshotHydration
import leyline.game.event.FrameEventLog
import leyline.game.projectSnapshotForTest
import leyline.game.snapshot.GsmSnapshot
import leyline.tooling.headless.MatchFlowHarness
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.ZoneType

/**
 * Rebuild the current game from its projected state and consult that isolated copy.
 *
 * A triggered or activated ability choosing its targets is on the client's stack but not yet
 * on Forge's, so a fresh projection omits it. The client's stack abilities are overlaid so the
 * consulted state matches what the seat sees when the prompt arrives.
 */
internal class SnapshotProposalSource(
    private val harness: MatchFlowHarness,
    private val seat: Int = 1,
) {
    fun decide(prompt: GREToClientMessage): SnapshotDecisionConsult {
        val gsm = currentGsm()
        return SnapshotConsult.decide(gsm, prompt, seat, harness.bridge.cardRepository, deckCards = deckCards())
    }

    /** What the live game and one rebuilt from its state disagree about, by [boardFacts] part. */
    fun boardDifferences(): Map<String, List<String>> {
        val rebuilt =
            SnapshotHydration.hydrateWithReport(currentGsm(), seat, harness.bridge.cardRepository, deckCards = deckCards()).bridge
        try {
            val live = boardFacts(harness.bridge)
            val snapshot = boardFacts(rebuilt)
            return (live.keys + snapshot.keys)
                .associateWith { part ->
                    val ours = live[part].orEmpty()
                    val theirs = snapshot[part].orEmpty()
                    (ours - theirs).map { "-$it" } + (theirs - ours).map { "+$it" }
                }.filterValues { it.isNotEmpty() }
        } finally {
            rebuilt.teardownResources()
        }
    }

    /** The seat's registered main deck, one grpId per copy, so the consult rebuilds its library. */
    private fun deckCards(): List<Int>? {
        val player = harness.bridge.getPlayer(SeatId(seat)) ?: return null
        val repository = harness.bridge.cardRepository
        return player.registeredPlayer
            ?.deck
            ?.main
            ?.flatMap { (card, count) -> List(count) { repository.findGrpIdByName(card.name) } }
            ?.filterNotNull()
    }

    private fun currentGsm(): GameStateMessage {
        val game = harness.bridge.getGame() ?: error("no active game")
        val bridge = harness.bridge
        val prior = bridge.projectionStateSnapshot()
        val (snapshot, capturedProjection) =
            bridge.editProjection(prior) {
                GsmSnapshot.capture(game, bridge, "simclient-consult", 0)
            }
        val gsm =
            bridge
                .projectSnapshotForTest(
                    snap = snapshot,
                    viewingSeatId = seat,
                    events = FrameEventLog.EMPTY,
                    projectionState = capturedProjection.copy(revision = prior.revision),
                ).gsm
        return withClientStackAbilities(gsm)
    }

    private fun withClientStackAbilities(gsm: GameStateMessage): GameStateMessage {
        val clientStack =
            harness.accumulator.zones.values
                .firstOrNull { it.type == ZoneType.Stack } ?: return gsm
        val stackIndex = gsm.zonesList.indexOfFirst { it.type == ZoneType.Stack }
        if (stackIndex < 0) return gsm
        val projectedIds = gsm.gameObjectsList.mapTo(mutableSetOf()) { it.instanceId }
        val missing =
            clientStack.objectInstanceIdsList
                .mapNotNull { harness.accumulator.objects[it] }
                .filter { it.type == GameObjectType.Ability && it.instanceId !in projectedIds }
        if (missing.isEmpty()) return gsm
        val projectedStack = gsm.getZones(stackIndex)
        val missingIds = missing.mapTo(mutableSetOf()) { it.instanceId }
        val stackIds =
            clientStack.objectInstanceIdsList.filter { it in missingIds || it in projectedStack.objectInstanceIdsList } +
                projectedStack.objectInstanceIdsList.filter { it !in clientStack.objectInstanceIdsList }
        return gsm
            .toBuilder()
            .addAllGameObjects(missing)
            .setZones(stackIndex, projectedStack.toBuilder().clearObjectInstanceIds().addAllObjectInstanceIds(stackIds))
            .build()
    }
}
