package leyline.copilot

import forge.game.card.Card
import leyline.game.annotations.AnnotationConstants
import leyline.game.annotations.detailInt
import leyline.game.codes.DetailKeys
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GameObjectInfo
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.ZoneType

/**
 * The commanders a state names, wherever they are: each carries a commander `Designation`
 * with the generic mana its next cast costs more.
 */
internal class SnapshotCommanders private constructor(
    private val taxByIid: Map<Int, Int>,
    val inCommandZone: Set<Int>,
) {
    /** Puzzle options that make [obj] a commander for Forge, with the casts its tax stands for. */
    fun puzzleOptions(obj: GameObjectInfo): String {
        val tax = taxByIid[obj.instanceId] ?: return ""
        // Forge has no commander under another player's control on a line of that player.
        if (obj.controllerSeatId != obj.ownerSeatId) return ""
        // A face-down card is rebuilt as a token without the card rules a commander needs.
        if (obj.isFacedown) return ""
        return "|IsCommander" + if (tax > 0) "|CommanderCast:${tax / TAX_PER_CAST}" else ""
    }

    /**
     * A commander absent from its command zone is `missing`. One that stands elsewhere in the
     * rebuilt game without being a commander there is `approximated`.
     */
    fun fidelity(
        projectedIds: Set<Int>,
        cards: Map<Int, Card>,
    ): SnapshotFidelityFeature {
        val expected = taxByIid.keys.filter { it in projectedIds || it in inCommandZone }
        val lost = expected.filter { cards[it]?.isCommander != true }
        val status =
            when {
                lost.isEmpty() -> "carried"
                lost.any { it in inCommandZone } -> "missing"
                else -> "approximated"
            }
        return SnapshotFidelityFeature(
            feature = "commanders",
            status = status,
            count = expected.size,
            detail = lost.takeIf { it.isNotEmpty() }?.let { "${it.size} not a commander in the rebuilt game" },
            instanceIds = lost,
        )
    }

    companion object {
        private const val TAX_PER_CAST = 2

        fun of(gsm: GameStateMessage): SnapshotCommanders {
            val objectIds = gsm.gameObjectsList.mapTo(mutableSetOf()) { it.instanceId }
            val taxByIid =
                gsm.persistentAnnotationsList
                    .filter {
                        AnnotationType.Designation in it.typeList &&
                            it.detailInt(DetailKeys.DESIGNATION_TYPE) == AnnotationConstants.DESIGNATION_TYPE_COMMANDER
                    }.flatMap { ann -> ann.affectedIdsList.map { it to ann.detailInt(DetailKeys.COST_INCREASE) } }
                    // The same designation also names the commander's player.
                    .filter { (id, _) -> id in objectIds }
                    .toMap()
            val commandZones = gsm.zonesList.filter { it.type == ZoneType.Command }.mapTo(mutableSetOf()) { it.zoneId }
            val inCommandZone =
                gsm.gameObjectsList
                    .filter { it.instanceId in taxByIid && it.zoneId in commandZones }
                    .mapTo(mutableSetOf()) { it.instanceId }
            return SnapshotCommanders(taxByIid, inCommandZone)
        }
    }
}
