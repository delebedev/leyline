package leyline.testkit

import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.SeatId
import leyline.game.bundle.ViewerIdentityCheck
import leyline.game.snapshot.GsmSnapshot
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.Visibility
import wotc.mtgo.gre.external.messaging.Messages.ZoneType

/** Freeze the library's hidden identities before the cut whose output will be checked. */
internal fun GsmSnapshot.hiddenLibraryIdsFor(
    viewer: SeatId,
    instanceId: (ForgeCardId) -> Int,
    grants: Set<ForgeCardId> = emptySet(),
): Set<Int> =
    zones.values
        .filter { it.type == ZoneType.Library && it.visibility != Visibility.Public }
        .flatMap { it.contents }
        .filter { it !in grants && viewer !in objects.getValue(it).mayLookSeatIds }
        .mapTo(mutableSetOf(), instanceId)

internal fun libraryDisclosureViolations(
    messages: List<GREToClientMessage>,
    viewer: SeatId,
    hiddenIds: Set<Int>,
): List<String> {
    val check = ViewerIdentityCheck(cardRepository = null)
    return buildList {
        for (message in messages) {
            check.checkLibraryDisclosure(message, viewer.value, hiddenIds) { gsId, error -> add("gsId=$gsId $error") }
        }
    }
}
