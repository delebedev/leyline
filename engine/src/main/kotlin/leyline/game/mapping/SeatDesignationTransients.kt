package leyline.game.mapping

import leyline.bridge.types.SeatId
import leyline.game.annotations.AnnotationBuilder
import leyline.game.annotations.AnnotationConstants
import leyline.game.snapshot.SeatSnapshot
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

/** Emits the acquisition edge of each player designation. The monarch moving has no matching loss row. */
internal fun insertSeatDesignationTransients(
    annotations: MutableList<AnnotationInfo>,
    prev: List<SeatSnapshot>,
    cur: List<SeatSnapshot>,
) {
    for (seat in cur) {
        val held = prev.firstOrNull { it.seatId == seat.seatId }?.designations.orEmpty()
        for (designation in seat.designations - held) {
            annotations.add(playerGain(seat.seatId, designation.designationType))
        }
    }
    val monarch = cur.firstOrNull { it.isMonarch }?.seatId ?: return
    if (prev.any { it.isMonarch && it.seatId == monarch }) return
    // The gain belongs inside the resolution that made the player the monarch.
    val complete = annotations.indexOfLast { AnnotationType.ResolutionComplete in it.typeList }
    annotations.add(
        if (complete >= 0) complete else annotations.size,
        playerGain(monarch, AnnotationConstants.DESIGNATION_TYPE_MONARCH),
    )
}

private fun playerGain(
    seatId: SeatId,
    designationType: Int,
): AnnotationInfo =
    AnnotationBuilder
        .gainDesignation(seatId, designationType)
        .toBuilder()
        .setAffectorId(seatId.value)
        .build()
