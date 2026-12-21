package leyline.tooling.headless

import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.SeatId
import leyline.game.state.GameBridge
import leyline.game.state.ProjectionState
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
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
        val ids = state.identities.keyToInstanceId
        synchronized(known) {
            while (true) {
                val id = revealed.poll() ?: break
                ids[id]?.let { known += it.value }
            }
            val hidden =
                snapshot.zones.values
                    .filter { it.type == ZoneType.Library && it.owner == seat }
                    .flatMap { it.contents }
                    .filter { seat !in snapshot.objects[it]?.mayLookSeatIds.orEmpty() }
                    .mapNotNull { ids[it]?.value }
                    .filterNotTo(mutableSetOf()) { it in known }
            messages.forEach { hiddenByMsgId[it.msgId] = hidden }
        }
    }
}
