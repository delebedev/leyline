package leyline.game.bundle

import leyline.game.codes.DetailKeys
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.GameStateType
import wotc.mtgo.gre.external.messaging.Messages.ZoneType

/**
 * Checks each seat's annotations against the state that seat holds, applying every GSM it
 * receives through a per-seat [RuntimeAccumulator].
 *
 * A seat holds the instances its zone listings name in a zone other than Limbo; a listing, not a
 * game object's last `zoneId`, says where an instance is, since a moved card's old id is listed in
 * Limbo without its object being sent again. An instance has ended for a seat once a message
 * deleted it through `diffDeletedInstanceIds` or listed it in Limbo, until a later message lists it
 * live again. Three rules are checked on each Diff a seat receives; a Full restates earlier rows
 * and is only absorbed:
 *
 * - [InvariantCheck.ObjectIdChangedOrigin]: an `ObjectIdChanged` `orig_id` names an instance that
 *   has not ended for the seat (`ObjectIdChanged.orig-not-ended`).
 * - [InvariantCheck.SubmittedTargetsObject]: a `PlayerSubmittedTargets` names an object the seat
 *   still holds once the Diff is applied (`PlayerSubmittedTargets.object-held`).
 * - [InvariantCheck.TappedStateAgrees]: a permanent's last `TappedUntappedPermanent` row in the Diff
 *   agrees with the `isTapped` of its game object when the battlefield the seat holds lists it once
 *   the Diff is applied (`TappedUntappedPermanent.agrees-with-object`).
 *
 * The last two judge what the seat holds, so they start once the seat has received a Full.
 */
internal class SeatStateCheck {
    private class SeatState {
        val accumulator = RuntimeAccumulator()

        /** Ended instance id to how it ended, for the report. */
        val ended = mutableMapOf<Int, String>()
        var hasBaseline = false

        fun listed(zoneType: ZoneType): Set<Int> =
            accumulator.zones.values
                .filter { it.type == zoneType }
                .flatMapTo(mutableSetOf()) { it.objectInstanceIdsList }

        fun live(): Set<Int> =
            accumulator.zones.values
                .filter { it.type != ZoneType.Limbo }
                .flatMapTo(mutableSetOf()) { it.objectInstanceIdsList }

        fun absorb(gsm: GameStateMessage) {
            if (gsm.type == GameStateType.Full) {
                ended.clear()
                hasBaseline = true
                accumulator.seedFull(gsm)
            } else {
                accumulator.process(GREToClientMessage.newBuilder().setGameStateMessage(gsm).build())
            }
            gsm.diffDeletedInstanceIdsList.forEach { ended.putIfAbsent(it, "deleted at gsId ${gsm.gameStateId}") }
            listed(ZoneType.Limbo).forEach { ended.putIfAbsent(it, "listed in Limbo at gsId ${gsm.gameStateId}") }
            ended.keys -= live()
        }
    }

    private val seats = mutableMapOf<Int, SeatState>()

    /** Records the baseline [gsm] delivered to [seatIds]; reports nothing. */
    fun seed(
        gsm: GameStateMessage,
        seatIds: List<Int>,
    ) {
        seatIds.forEach { seats.getOrPut(it, ::SeatState).absorb(gsm) }
    }

    fun check(
        msg: GREToClientMessage,
        report: (InvariantCheck, Int, String) -> Unit,
    ) {
        if (!msg.hasGameStateMessage()) return
        val gsm = msg.gameStateMessage
        for (seat in msg.systemSeatIdsList) {
            val state = seats.getOrPut(seat, ::SeatState)
            val endedBefore = state.ended.toMap()
            val judgeHeld = state.hasBaseline
            state.absorb(gsm)
            if (gsm.type != GameStateType.Diff) continue

            fun fail(
                check: InvariantCheck,
                message: String,
            ) = report(check, gsm.gameStateId, "seat $seat: $message")

            val liveAfter = state.live()
            val lastTap = mutableMapOf<Int, Int>()
            for (annotation in gsm.annotationsList) {
                val types = annotation.typeList
                if (AnnotationType.ObjectIdChanged in types) {
                    val orig = annotation.detailInt(DetailKeys.ORIG_ID)
                    val endedHow = endedBefore[orig]
                    if (endedHow != null) {
                        fail(
                            InvariantCheck.ObjectIdChangedOrigin,
                            "ObjectIdChanged renames $orig -> ${annotation.detailInt(DetailKeys.NEW_ID)}, " +
                                "but $orig ended in an earlier state ($endedHow)",
                        )
                    }
                }
                if (judgeHeld && AnnotationType.PlayerSubmittedTargets in types) {
                    for (id in annotation.affectedIdsList.filterNot { it in liveAfter }) {
                        val why = if (id in gsm.diffDeletedInstanceIdsList) "this state deletes it" else "no live zone lists it"
                        fail(InvariantCheck.SubmittedTargetsObject, "PlayerSubmittedTargets names $id, but $why")
                    }
                }
                if (AnnotationType.TappedUntappedPermanent in types) {
                    annotation.affectedIdsList.forEach { lastTap[it] = annotation.detailInt(DetailKeys.TAPPED) }
                }
            }
            if (!judgeHeld) continue
            val battlefield = state.listed(ZoneType.Battlefield)
            for ((id, tapped) in lastTap) {
                if (id !in battlefield) continue
                val permanent = state.accumulator.objects[id] ?: continue
                if (permanent.isTapped != (tapped == 1)) {
                    fail(
                        InvariantCheck.TappedStateAgrees,
                        "TappedUntappedPermanent sets $id tapped=$tapped, but the permanent is held with isTapped=${permanent.isTapped}",
                    )
                }
            }
        }
    }

    private fun AnnotationInfo.detailInt(key: String): Int = detailsList.firstOrNull { it.key == key }?.valueInt32List?.firstOrNull() ?: 0
}
