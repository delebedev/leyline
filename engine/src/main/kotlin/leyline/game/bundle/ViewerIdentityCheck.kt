package leyline.game.bundle

import com.google.protobuf.Descriptors.FieldDescriptor.JavaType
import com.google.protobuf.Message
import leyline.game.codes.DetailKeys
import leyline.game.mapping.ZoneIds
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameObjectInfo
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.Visibility

/**
 * Checks the messages each seat receives for card identities that seat may not know.
 *
 * - A private object lists the receiving seat among its viewers.
 * - An object shown face-down to a seat that is not its viewer keeps that face-down
 *   identity in the `grpid` of its resolution annotations until the seat receives it face up.
 * - A card identity in another seat's library, hand or sideboard needs one of: the zone lists
 *   the receiving seat as a viewer (a revealed hand); the object's own viewers list the seat
 *   and the zone's owner (a granted look); or a request to the seat names the object, the latest
 *   one before the GSM or the next one after it. A request settles what it leaves unexplained, and
 *   so does the end of the batch.
 */
internal class ViewerIdentityCheck {
    private class Unexplained(
        val gsId: Int,
        val message: String,
    )

    private class SeatState {
        /** Instance id to the face-down grpId the seat was last shown. */
        val concealed = mutableMapOf<Int, Int>()

        /** Zone id to the viewers it was last delivered with. */
        val zoneViewers = mutableMapOf<Int, List<Int>>()

        /** Card ids the seat's latest request offers; a new request replaces them and settles what it leaves unexplained. */
        val named = mutableSetOf<Int>()
        val unexplained = linkedMapOf<Int, Unexplained>()
    }

    private val seats = mutableMapOf<Int, SeatState>()

    /** Records the baseline [gsm] delivered to [seatIds]; reports nothing. */
    fun seed(
        gsm: GameStateMessage,
        seatIds: List<Int>,
    ) {
        seatIds.forEach { seat -> absorb(seats.getOrPut(seat, ::SeatState), gsm, seat) }
    }

    fun check(
        msg: GREToClientMessage,
        report: (Int, String) -> Unit,
    ) {
        msg.systemSeatIdsList.forEach { seat -> check(msg, seat, report) }
    }

    /** A message addressed to several seats reaches each of them. */
    private fun check(
        msg: GREToClientMessage,
        seat: Int,
        report: (Int, String) -> Unit,
    ) {
        val state = seats.getOrPut(seat, ::SeatState)
        if (!msg.hasGameStateMessage()) {
            // A notice sent to both seats, such as the starting-player prompt, is no seat's own request.
            if (msg.type in PROMPT_GRE_TYPES && msg.systemSeatIdsCount == 1) {
                state.named.clear()
                collectCandidateIds(msg, state.named)
                state.unexplained.keys.removeAll(state.named)
                flush(state, report)
            }
            return
        }
        val gsm = msg.gameStateMessage
        absorb(state, gsm, seat)
        for (obj in gsm.gameObjectsList) {
            if (obj.visibility == Visibility.Private && seat !in obj.viewersList) {
                report(
                    gsm.gameStateId,
                    "seat $seat received private object ${obj.instanceId} (grpId ${obj.grpId}) for viewers ${obj.viewersList}",
                )
            }
            if (revealsHiddenCard(state, obj, seat)) {
                state.unexplained[obj.instanceId] =
                    Unexplained(
                        gsm.gameStateId,
                        "seat $seat received grpId ${obj.grpId} for object ${obj.instanceId} in hidden zone ${obj.zoneId} " +
                            "of seat ${HIDDEN_ZONE_OWNERS[obj.zoneId]} that no request to it names",
                    )
            }
        }
        for (annotation in gsm.annotationsList + gsm.persistentAnnotationsList) {
            if (annotation.typeList.none { it in IDENTITY_ANNOTATIONS }) continue
            val shown =
                annotation.detailsList
                    .firstOrNull { it.key == DetailKeys.GRPID }
                    ?.valueInt32List
                    ?.singleOrNull() ?: continue
            val faceDown = state.concealed[annotation.affectorId] ?: continue
            if (shown != 0 && shown != faceDown) {
                report(
                    gsm.gameStateId,
                    "seat $seat received grpid $shown in ${annotation.typeList} for face-down object ${annotation.affectorId} " +
                        "shown as $faceDown",
                )
            }
        }
    }

    /** Reports identities that no request explained by the end of their batch. */
    fun endBatch(report: (Int, String) -> Unit) {
        seats.values.forEach { flush(it, report) }
    }

    private fun flush(
        state: SeatState,
        report: (Int, String) -> Unit,
    ) {
        state.unexplained.values.forEach { report(it.gsId, it.message) }
        state.unexplained.clear()
    }

    private fun absorb(
        state: SeatState,
        gsm: GameStateMessage,
        seat: Int,
    ) {
        gsm.diffDeletedInstanceIdsList.forEach(state.concealed::remove)
        gsm.zonesList.forEach { state.zoneViewers[it.zoneId] = it.viewersList }
        for (obj in gsm.gameObjectsList) {
            if (obj.isFacedown && seat !in obj.viewersList) {
                state.concealed[obj.instanceId] = obj.grpId
            } else {
                state.concealed.remove(obj.instanceId)
            }
        }
    }

    /**
     * A card identity in another seat's hidden zone that nothing explains yet. A look granted by
     * Forge lists the zone's owner with every seat that may look; a prompt candidate projected
     * for one viewer lists that viewer alone and needs the seat's latest request to name it.
     */
    private fun revealsHiddenCard(
        state: SeatState,
        obj: GameObjectInfo,
        seat: Int,
    ): Boolean {
        val owner = HIDDEN_ZONE_OWNERS[obj.zoneId] ?: return false
        if (owner == seat || seat in state.zoneViewers[obj.zoneId].orEmpty()) return false
        if (seat in obj.viewersList && owner in obj.viewersList) return false
        return obj.type != GameObjectType.RevealedCard && obj.grpId != 0 && obj.instanceId !in state.named
    }

    /** Collects the object ids a request offers as candidates or targets. */
    private fun collectCandidateIds(
        message: Message,
        into: MutableSet<Int>,
    ) {
        for ((field, value) in message.allFields) {
            val values = if (field.isRepeated) value as List<*> else listOf(value)
            when {
                field.javaType == JavaType.MESSAGE -> values.forEach { collectCandidateIds(it as Message, into) }
                field.javaType == JavaType.INT && field.name in CANDIDATE_FIELDS -> values.forEach { into += it as Int }
            }
        }
    }

    private companion object {
        /** Request fields that carry offered object ids (groups, selections, searches, orders, targets, actions). */
        val CANDIDATE_FIELDS =
            setOf("instanceId", "instanceIds", "ids", "unfilteredIds", "itemsToSearch", "itemsSought", "targetInstanceId", "targetIds")

        /** Annotations whose `grpid` names the card itself rather than an ability. */
        val IDENTITY_ANNOTATIONS = setOf(AnnotationType.ResolutionStart, AnnotationType.ResolutionComplete)

        /** Library, hand and sideboard zone ids, to their owning seat. */
        val HIDDEN_ZONE_OWNERS =
            listOf(1, 2)
                .flatMap { seat -> listOf(ZoneIds.libraryOf(seat), ZoneIds.handOf(seat), ZoneIds.sideboardOf(seat)).map { it to seat } }
                .toMap()
    }
}
