package leyline.game.bundle

import leyline.game.mapping.ZoneIds
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameObjectInfo
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.GameStateType
import wotc.mtgo.gre.external.messaging.Messages.GameStateUpdate
import wotc.mtgo.gre.external.messaging.Messages.Visibility
import wotc.mtgo.gre.external.messaging.Messages.ZoneInfo
import wotc.mtgo.gre.external.messaging.Messages.ZoneType

/** An ability shown on the stack for the question asked while Forge is still putting it there. */
internal object StagedTriggers {
    /**
     * Shows the trigger that asks on top of the stack, as it is being put
     * there. A trigger the viewer does not hold yet is added; one still waiting in Pending,
     * as an ordered trigger is, moves to the stack under the same instance ID.
     */
    fun stage(
        builder: GameStateMessage.Builder,
        context: SettledPromptMaterializationContext,
        instanceId: Int,
        sourceCardInstanceId: Int,
        abilityGrpId: Int,
        sourceCardGrpId: Int,
    ) {
        val index = builder.gameObjectsList.indexOfFirst { it.instanceId == instanceId }
        val held = if (index >= 0) builder.getGameObjects(index) else context.projectedObject(instanceId)
        val staged =
            when {
                held == null ->
                    GameObjectInfo
                        .newBuilder()
                        .setInstanceId(instanceId)
                        .setGrpId(abilityGrpId)
                        .setType(GameObjectType.Ability)
                        .setZoneId(ZoneIds.STACK)
                        .setVisibility(Visibility.Public)
                        .setOwnerSeatId(context.seatId)
                        .setControllerSeatId(context.seatId)
                        .setObjectSourceGrpId(sourceCardGrpId)
                        .setParentId(sourceCardInstanceId)
                        .build()
                held.zoneId == ZoneIds.PENDING -> held.toBuilder().setZoneId(ZoneIds.STACK).build()
                else -> return
            }
        if (index >= 0) builder.setGameObjects(index, staged) else builder.addGameObjects(staged)
        relist(builder, context, ZoneIds.PENDING) { it - instanceId }
        relist(builder, context, ZoneIds.STACK) { listOf(instanceId) + (it - instanceId) }
    }

    /**
     * Retires the ability a mode choice staged when no mode was chosen (an
     * unchosen trigger, or an activation cancelled at its mode request), so it
     * never goes on the stack: deletes it and lists [stack], the seat's
     * current stack, without it. An ability with a chosen mode keeps its
     * instance.
     */
    fun retireUnchosen(
        seatId: Int,
        counter: LogicalSequencePlanner,
        abilityInstanceId: Int,
        stack: List<Int>,
    ): GREToClientMessage {
        val gameStateId = counter.nextGsId()
        return GREToClientMessage
            .newBuilder()
            .setType(GREMessageType.GameStateMessage_695e)
            .setGameStateId(gameStateId)
            .setMsgId(counter.nextMsgId())
            .addSystemSeatIds(seatId)
            .setGameStateMessage(
                GameStateMessage
                    .newBuilder()
                    .setType(GameStateType.Diff)
                    .setGameStateId(gameStateId)
                    .setUpdate(GameStateUpdate.Send)
                    .addDiffDeletedInstanceIds(abilityInstanceId)
                    .addZones(
                        ZoneInfo
                            .newBuilder()
                            .setZoneId(ZoneIds.STACK)
                            .setType(ZoneType.Stack)
                            .setVisibility(Visibility.Public)
                            .addAllObjectInstanceIds(stack.filter { it != abilityInstanceId })
                            .build(),
                    ),
            ).build()
    }

    /**
     * Writes [zoneId]'s listing as [edit] changes it into the state. A zone this state does
     * not carry starts from the viewer's full state, so the listing stays whole.
     */
    private fun relist(
        builder: GameStateMessage.Builder,
        context: SettledPromptMaterializationContext,
        zoneId: Int,
        edit: (List<Int>) -> List<Int>,
    ) {
        val index = builder.zonesList.indexOfFirst { it.zoneId == zoneId }
        val zone =
            if (index >= 0) {
                builder.getZones(index)
            } else {
                context.projectedZone(zoneId) ?: emptyZone(zoneId)
            }
        val listing = edit(zone.objectInstanceIdsList)
        if (listing == zone.objectInstanceIdsList && index < 0) return
        val relisted =
            zone
                .toBuilder()
                .clearObjectInstanceIds()
                .addAllObjectInstanceIds(listing)
                .build()
        if (index >= 0) builder.setZones(index, relisted) else builder.addZones(relisted)
    }

    private fun emptyZone(zoneId: Int): ZoneInfo =
        ZoneInfo
            .newBuilder()
            .setZoneId(zoneId)
            .setType(if (zoneId == ZoneIds.STACK) ZoneType.Stack else ZoneType.Pending)
            .setVisibility(Visibility.Public)
            .build()
}
