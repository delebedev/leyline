package leyline.game.annotations

import leyline.game.event.GameEvent
import leyline.game.mapping.ProjectionCardReferences
import leyline.game.mapping.ZoneIds
import wotc.mtgo.gre.external.messaging.Messages.GameObjectInfo

/** Single projection decision for the selective TriggeringObject annotation. */
internal object TriggeringObjectProjection {
    data class DeathCause(
        val battlefieldId: Int,
        val successor: Int?,
        /** The dead permanent owns the trigger. Its instance at cast can predate the battlefield. */
        val ownsTrigger: Boolean,
    )

    /** A single battlefield death in this frame, with a projected graveyard object. */
    fun deathInFrame(
        cast: GameEvent.SpellCast?,
        transfers: List<AppliedTransfer>,
        objects: List<GameObjectInfo>,
    ): DeathCause? {
        if (cast?.triggeringBattlefieldMove != true) return null
        val card = cast.triggeringObjectCardId ?: return null
        val move =
            transfers.singleOrNull {
                it.forgeCardId == card &&
                    it.srcZoneId == ZoneIds.BATTLEFIELD &&
                    it.destZoneId in ZoneIds.graveyards &&
                    it.origId != it.newId
            } ?: return null
        if (objects.none { it.instanceId == move.newId && it.zoneId == move.destZoneId }) return null
        // protocol: TriggeringObject.same-frame-death, TriggeringObject.self-return
        return DeathCause(move.origId, move.newId.takeIf { cast.returnsSelfOnDeath }, ownsTrigger = cast.cardId == card)
    }

    fun shouldEmit(
        abilityGrpId: Int,
        isActivatedAbility: Boolean,
        voidTrigger: Boolean,
        cardReferences: ProjectionCardReferences?,
    ): Boolean = !isActivatedAbility && !voidTrigger && cardReferences?.isCaseSolveTrigger(abilityGrpId) != true
}
