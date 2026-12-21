package leyline.tooling.headless

import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.SeatId
import leyline.game.snapshot.GsmSnapshot
import leyline.game.state.GameBridge
import leyline.game.state.InstanceIdRegistry
import leyline.game.state.ProjectionState
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.Visibility
import wotc.mtgo.gre.external.messaging.Messages.ZoneType
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * What one seat may know of its own library, recorded from the engine side for each committed
 * batch: the cut's snapshot (cards Forge lets the seat look at) and every reveal Forge records to
 * the seat. An instance the seat was shown stays known until it is reallocated (a shuffle).
 * Test equipment only: it reads the coordinator's and bridge's observers, which stay null in a match.
 */
class OwnLibraryKnowledge(
    val seat: SeatId,
) {
    private val revealed = ConcurrentLinkedQueue<ForgeCardId>()
    private val known = mutableSetOf<Int>()
    private val hiddenByMsgId = ConcurrentHashMap<Int, Set<Int>>()
    private var shownIdentities: InstanceIdRegistry.State? = null

    fun install(bridge: GameBridge) {
        bridge.revealObserver = { record ->
            if (record.viewerSeatId == seat) revealed += record.forgeCardIds
        }
        bridge.cutCoordinator.setCommittedStateObserver(seat, ::record)
    }

    /** The seat's own library instances it may not know at [message]'s cut; null when none was recorded. */
    fun hiddenFor(message: GREToClientMessage): Set<Int>? = hiddenByMsgId[message.msgId]

    private fun record(
        messages: List<GREToClientMessage>,
        state: ProjectionState,
    ) {
        val snapshot = state.viewerCursors[seat]?.previousSnapshot ?: return
        val ids = state.identities
        synchronized(known) {
            // A reveal names the instance the card had when it was shown, the id of the last recorded
            // cut. A shuffle in this cut reallocates it, and a reshuffled card is not known again.
            val shownIds = shownIdentities ?: ids
            while (true) {
                val id = revealed.poll() ?: break
                val shown = shownIds.keyToInstanceId[id] ?: continue
                if (ids.instanceIdToKey[shown] == id) known += shown.value
            }
            shownIdentities = ids
            val hidden =
                snapshot
                    .hiddenLibraryIdsFor(seat, { ids.keyToInstanceId[it]?.value }, owner = seat)
                    .filterNotTo(mutableSetOf()) { it in known }
            messages.forEach { hiddenByMsgId[it.msgId] = hidden }
        }
    }
}

/**
 * The instance ids of library cards [viewer] may not look at in this snapshot: every library that is
 * not public, or only [owner]'s, less the cards in [grants] and those `mayLookSeatIds` lets it see.
 */
fun GsmSnapshot.hiddenLibraryIdsFor(
    viewer: SeatId,
    instanceId: (ForgeCardId) -> Int?,
    grants: Set<ForgeCardId> = emptySet(),
    owner: SeatId? = null,
): Set<Int> =
    zones.values
        .filter { it.type == ZoneType.Library && it.visibility != Visibility.Public && (owner == null || it.owner == owner) }
        .flatMap { it.contents }
        .filter { it !in grants && viewer !in objects[it]?.mayLookSeatIds.orEmpty() }
        .mapNotNullTo(mutableSetOf(), instanceId)
