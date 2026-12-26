package leyline.game.annotations

import leyline.game.event.GameEvent
import leyline.game.mapping.ProjectionCardReferences
import leyline.game.mapping.ZoneIds

/** Single projection decision for the selective TriggeringObject annotation. */
internal object TriggeringObjectProjection {
    // protocol: TriggeringObject.self-return
    // Match the actual death in this frame. A subsequent return has another ID.
    data class Death(
        val battlefieldId: Int,
        val successor: Int?,
    )

    fun death(
        cast: GameEvent.SpellCast?,
        transfers: List<AppliedTransfer>,
    ): Death? {
        val kind = cast?.deathTrigger ?: return null
        val card = cast.triggeringObjectCardId ?: return null
        val move =
            transfers.singleOrNull {
                it.forgeCardId == card && it.srcZoneId == ZoneIds.BATTLEFIELD && it.destZoneId in ZoneIds.graveyards
            } ?: return null
        return Death(move.origId, move.newId.takeIf { kind == GameEvent.DeathTrigger.ReturnSelf })
    }

    fun shouldEmit(
        abilityGrpId: Int,
        isActivatedAbility: Boolean,
        voidTrigger: Boolean,
        cardReferences: ProjectionCardReferences?,
    ): Boolean = !isActivatedAbility && !voidTrigger && cardReferences?.isCaseSolveTrigger(abilityGrpId) != true
}
