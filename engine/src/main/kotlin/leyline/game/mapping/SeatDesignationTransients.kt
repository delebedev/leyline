package leyline.game.mapping

import leyline.game.annotations.AnnotationBuilder
import leyline.game.snapshot.SeatSnapshot
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo

/** Emits the acquisition edge of each lasting player designation. */
internal fun insertSeatDesignationTransients(
    annotations: MutableList<AnnotationInfo>,
    prev: List<SeatSnapshot>,
    cur: List<SeatSnapshot>,
) {
    for (seat in cur) {
        val held = prev.firstOrNull { it.seatId == seat.seatId }?.designations.orEmpty()
        for (designation in seat.designations - held) {
            annotations.add(
                AnnotationBuilder
                    .gainDesignation(seat.seatId, designation.designationType)
                    .toBuilder()
                    .setAffectorId(seat.seatId.value)
                    .build(),
            )
        }
    }
}
