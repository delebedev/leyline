package leyline.tooling.simclient

import leyline.bridge.types.SeatId
import leyline.copilot.SnapshotConsult
import leyline.copilot.SnapshotDecisionConsult
import leyline.game.event.FrameEventLog
import leyline.game.projectSnapshotForTest
import leyline.game.snapshot.GsmSnapshot
import leyline.game.state.GameBridge
import leyline.tooling.headless.MatchFlowHarness
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.ZoneType

/**
 * Rebuild the current game from its projected state and consult that isolated copy.
 *
 * A triggered or activated ability choosing its targets is on the client's stack but not yet
 * on Forge's, so a fresh projection omits it or has it in the Pending zone. The client's stack
 * abilities are overlaid so the consulted state matches what the seat sees when the prompt arrives.
 */
internal class SnapshotProposalSource(
    private val harness: MatchFlowHarness,
    private val seat: Int = 1,
) {
    /** [onBoard] sees the rebuilt game as it stands when Forge AI is about to be asked. */
    fun decide(
        prompt: GREToClientMessage,
        onBoard: (GameBridge) -> Unit = {},
    ): SnapshotDecisionConsult =
        SnapshotConsult.decide(
            withCardBeforeCast(currentGsm(), prompt),
            prompt,
            seat,
            harness.bridge.cardRepository,
            deckCards = deckCards(),
            onBoard = onBoard,
        )

    /**
     * X is asked while the client still sees the card in the zone it is cast from. Forge already holds
     * it on the stack, where a fresh projection lists it under a new id. The client's object replaces it.
     */
    private fun withCardBeforeCast(
        gsm: GameStateMessage,
        prompt: GREToClientMessage,
    ): GameStateMessage {
        if (!prompt.hasNumericInputReq()) return gsm
        val client = harness.accumulator.objects
        val held = client[prompt.numericInputReq.sourceId] ?: return gsm
        val stackId = gsm.zonesList.firstOrNull { it.type == ZoneType.Stack }?.zoneId
        val spell =
            gsm.gameObjectsList.singleOrNull {
                it.zoneId == stackId && it.type == GameObjectType.Card && it.instanceId !in client
            } ?: return gsm
        val zones =
            gsm.zonesList.map { zone ->
                val ids = zone.objectInstanceIdsList.filter { it != spell.instanceId && it != held.instanceId }
                zone
                    .toBuilder()
                    .clearObjectInstanceIds()
                    .addAllObjectInstanceIds(if (zone.zoneId == held.zoneId) ids + held.instanceId else ids)
                    .build()
            }
        return gsm
            .toBuilder()
            .clearGameObjects()
            .addAllGameObjects(gsm.gameObjectsList.filter { it.instanceId != spell.instanceId } + held)
            .clearZones()
            .addAllZones(zones)
            .build()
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
        val projectedStack = gsm.getZones(stackIndex)
        val missing =
            clientStack.objectInstanceIdsList
                .mapNotNull { harness.accumulator.objects[it] }
                .filter { it.type == GameObjectType.Ability && it.instanceId !in projectedStack.objectInstanceIdsList }
        if (missing.isEmpty()) return gsm
        val missingIds = missing.mapTo(mutableSetOf()) { it.instanceId }
        val stackIds =
            clientStack.objectInstanceIdsList.filter { it in missingIds || it in projectedStack.objectInstanceIdsList } +
                projectedStack.objectInstanceIdsList.filter { it !in clientStack.objectInstanceIdsList }
        val zones =
            gsm.zonesList.mapIndexed { index, zone ->
                val ids = if (index == stackIndex) stackIds else zone.objectInstanceIdsList.filter { it !in missingIds }
                zone
                    .toBuilder()
                    .clearObjectInstanceIds()
                    .addAllObjectInstanceIds(ids)
                    .build()
            }
        return gsm
            .toBuilder()
            .clearGameObjects()
            .addAllGameObjects(gsm.gameObjectsList.filter { it.instanceId !in missingIds } + missing)
            .clearZones()
            .addAllZones(zones)
            .build()
    }
}
