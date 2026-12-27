package leyline.game.annotations

import leyline.game.event.GameEvent
import leyline.game.mapping.ProjectionCardReferences
import leyline.game.mapping.ZoneIds
import wotc.mtgo.gre.external.messaging.Messages.GameObjectInfo

/** Single projection decision for the selective TriggeringObject annotation. */
internal object TriggeringObjectProjection {
    // protocol: TriggeringObject.self-return
    // Match the actual death in this frame. A subsequent return has another ID.
    data class SelfReturn(
        val battlefieldId: Int,
        val successor: Int,
    )

    fun selfReturn(
        cast: GameEvent.SpellCast?,
        transfers: List<AppliedTransfer>,
        objects: List<GameObjectInfo>,
    ): SelfReturn? {
        if (cast?.returnsSelfOnDeath != true) return null
        val card = cast.triggeringObjectCardId ?: return null
        val move =
            transfers.singleOrNull {
                it.forgeCardId == card && it.srcZoneId == ZoneIds.BATTLEFIELD && it.destZoneId in ZoneIds.graveyards
            } ?: return null
        if (objects.none { it.instanceId == move.newId && it.zoneId == move.destZoneId }) return null
        return SelfReturn(move.origId, move.newId)
    }

    fun shouldEmit(
        abilityGrpId: Int,
        isActivatedAbility: Boolean,
        voidTrigger: Boolean,
        cardReferences: ProjectionCardReferences?,
    ): Boolean = !isActivatedAbility && !voidTrigger && cardReferences?.isCaseSolveTrigger(abilityGrpId) != true
}
