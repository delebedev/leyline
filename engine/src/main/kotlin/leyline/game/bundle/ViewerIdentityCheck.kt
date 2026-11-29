package leyline.game.bundle

import com.google.protobuf.Descriptors.FieldDescriptor.JavaType
import com.google.protobuf.Message
import leyline.game.codes.DetailKeys
import leyline.game.mapping.ZoneIds
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameObjectInfo
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.Visibility

/**
 * Checks the messages one seat receives for card identities that seat may not know.
 *
 * - A private object lists the receiving seat among its viewers.
 * - An object shown face-down to a seat that is not its viewer keeps that face-down
 *   identity in every annotation `grpid` until the seat receives it face up.
 * - A card identity in another seat's library, hand or sideboard needs that zone to list the
 *   receiving seat as a viewer (a revealed hand), or a request sent to the seat that names the
 *   object by the end of the batch it arrives in.
 */
internal class ViewerIdentityCheck {
    private class Unexplained(
        val gsId: Int,
        val message: String,
    )

    /** Instance id to the face-down grpId the receiving seat was last shown. */
    private val concealed = mutableMapOf<Int, Int>()

    /** Zone id to the viewers it was last delivered with. */
    private val zoneViewers = mutableMapOf<Int, List<Int>>()

    /** Ids a request sent to the receiving seat named; the request shows the seat those objects. */
    private val named = mutableSetOf<Int>()
    private val unexplained = linkedMapOf<Int, Unexplained>()

    fun check(
        msg: GREToClientMessage,
        report: (Int, String) -> Unit,
    ) {
        val seat = msg.systemSeatIdsList.singleOrNull() ?: return
        if (!msg.hasGameStateMessage()) {
            collectIds(msg, named)
            unexplained.keys.removeAll(named)
            return
        }
        val gsm = msg.gameStateMessage
        gsm.diffDeletedInstanceIdsList.forEach(concealed::remove)
        gsm.zonesList.forEach { zoneViewers[it.zoneId] = it.viewersList }
        for (obj in gsm.gameObjectsList) {
            if (obj.visibility == Visibility.Private && seat !in obj.viewersList) {
                report(
                    gsm.gameStateId,
                    "seat $seat received private object ${obj.instanceId} (grpId ${obj.grpId}) for viewers ${obj.viewersList}",
                )
            }
            if (obj.isFacedown && seat !in obj.viewersList) {
                concealed[obj.instanceId] = obj.grpId
            } else {
                concealed.remove(obj.instanceId)
            }
            if (revealsHiddenCard(obj, seat)) {
                unexplained[obj.instanceId] =
                    Unexplained(
                        gsm.gameStateId,
                        "seat $seat received grpId ${obj.grpId} for object ${obj.instanceId} in hidden zone ${obj.zoneId} " +
                            "of seat ${HIDDEN_ZONE_OWNERS[obj.zoneId]} that no request to it names",
                    )
            }
        }
        for (annotation in gsm.annotationsList + gsm.persistentAnnotationsList) {
            val shown =
                annotation.detailsList
                    .firstOrNull { it.key == DetailKeys.GRPID }
                    ?.valueInt32List
                    ?.singleOrNull() ?: continue
            val id = (annotation.affectedIdsList + annotation.affectorId).firstOrNull { it in concealed } ?: continue
            val faceDown = concealed.getValue(id)
            if (shown != 0 && shown != faceDown) {
                report(
                    gsm.gameStateId,
                    "seat $seat received grpid $shown in ${annotation.typeList} for face-down object $id shown as $faceDown",
                )
            }
        }
    }

    /** A card identity in another seat's hidden zone that neither the zone's viewers nor a request explain yet. */
    private fun revealsHiddenCard(
        obj: GameObjectInfo,
        seat: Int,
    ): Boolean {
        val owner = HIDDEN_ZONE_OWNERS[obj.zoneId] ?: return false
        if (owner == seat || seat in zoneViewers[obj.zoneId].orEmpty()) return false
        return obj.type != GameObjectType.RevealedCard && obj.grpId != 0 && obj.instanceId !in named
    }

    /** Reports identities that no request in their batch explained. */
    fun endBatch(report: (Int, String) -> Unit) {
        unexplained.values.forEach { report(it.gsId, it.message) }
        unexplained.clear()
    }

    private fun collectIds(
        message: Message,
        into: MutableSet<Int>,
    ) {
        for ((field, value) in message.allFields) {
            val values = if (field.isRepeated) value as List<*> else listOf(value)
            when {
                field.javaType == JavaType.MESSAGE -> values.forEach { collectIds(it as Message, into) }
                field.javaType == JavaType.INT && field.name !in SEQUENCE_FIELDS -> values.forEach { into += it as Int }
            }
        }
    }

    private companion object {
        val SEQUENCE_FIELDS = setOf("msgId", "gameStateId", "respId", "prevGameStateId")

        /** Library, hand and sideboard zone ids, to their owning seat. */
        val HIDDEN_ZONE_OWNERS =
            listOf(1, 2)
                .flatMap { seat -> listOf(ZoneIds.libraryOf(seat), ZoneIds.handOf(seat), ZoneIds.sideboardOf(seat)).map { it to seat } }
                .toMap()
    }
}
