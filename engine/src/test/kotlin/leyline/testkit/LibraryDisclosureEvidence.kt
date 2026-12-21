package leyline.testkit

import leyline.bridge.types.SeatId
import leyline.game.bundle.ViewerIdentityCheck
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage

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
