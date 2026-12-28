package leyline.copilot

import forge.StaticData
import leyline.game.annotations.AnnotationConstants
import leyline.game.annotations.detailInt
import leyline.game.codes.DetailKeys
import leyline.game.data.CardRepository
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GameObjectInfo
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.SubType

/** Rebuild visible copy characteristics without replacing the printed identity in the source GSM. */
internal class SnapshotCopies private constructor(
    private val definitions: Map<Int, Int>,
    private val unlockedRooms: Map<Int, List<String>>,
) {
    fun grpId(obj: GameObjectInfo): Int = definitions[obj.instanceId] ?: obj.grpId

    fun definitionName(
        obj: GameObjectInfo,
        cards: CardRepository,
    ): String? {
        val name = cards.findNameByGrpId(grpId(obj)) ?: return null
        // A copied token definition may not have a card that can be placed as a nontoken permanent.
        return name.takeIf { obj.instanceId !in definitions || StaticData.instance().commonCards.getRules(it, true) != null }
    }

    fun unlockedDoors(iid: Int): List<String> = unlockedRooms[iid].orEmpty()

    companion object {
        private val EMPTY = SnapshotCopies(emptyMap(), emptyMap())

        fun from(
            gsm: GameStateMessage,
            battlefieldIds: Set<Int>,
        ): SnapshotCopies {
            val rows =
                gsm.persistentAnnotationsList.filter {
                    AnnotationType.CopiedObject in it.typeList &&
                        AnnotationType.LayeredEffect in it.typeList
                }
            if (rows.isEmpty()) return EMPTY
            val overlays =
                gsm.gameObjectsList
                    .filter { it.instanceId in battlefieldIds && it.type == GameObjectType.Card && !it.isFacedown }
                    .associate { it.instanceId to it.overlayGrpId }
            // An overlay alone may be a face-down marker; a live copy row must agree with the visible overlay.
            val definitions =
                rows
                    .mapNotNull { row ->
                        val iid = row.affectedIdsList.singleOrNull() ?: return@mapNotNull null
                        val definition = row.detailInt(DetailKeys.COPY_FROM_GRPID)
                        (iid to definition).takeIf { definition > 0 && overlays[iid] == definition }
                    }.toMap()
            val copiedRooms =
                gsm.gameObjectsList
                    .filter { it.instanceId in definitions && SubType.Room in it.subtypesList }
                    .mapTo(mutableSetOf()) { it.instanceId }
            return SnapshotCopies(definitions, roomUnlocks(gsm, copiedRooms))
        }

        private fun roomUnlocks(
            gsm: GameStateMessage,
            copiedRooms: Set<Int>,
        ): Map<Int, List<String>> {
            if (copiedRooms.isEmpty()) return emptyMap()
            return gsm.persistentAnnotationsList
                .mapNotNull { row ->
                    if (AnnotationType.Designation !in row.typeList) return@mapNotNull null
                    val iid = row.affectedIdsList.singleOrNull()?.takeIf { it in copiedRooms } ?: return@mapNotNull null
                    when (row.detailInt(DetailKeys.DESIGNATION_TYPE)) {
                        AnnotationConstants.DESIGNATION_TYPE_LEFT_UNLOCKED -> iid to "LeftSplit"
                        AnnotationConstants.DESIGNATION_TYPE_RIGHT_UNLOCKED -> iid to "RightSplit"
                        else -> null
                    }
                }.groupBy({ it.first }, { it.second })
        }
    }
}
