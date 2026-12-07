package leyline.game.bundle

import leyline.bridge.handoff.ModalChoiceWindowValue
import leyline.game.mapping.FrameIdResolver
import leyline.game.mapping.PromptIds
import leyline.game.mapping.ZoneIds
import wotc.mtgo.gre.external.messaging.Messages.AllowCancel
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameObjectInfo
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.GameStateUpdate
import wotc.mtgo.gre.external.messaging.Messages.ParameterType
import wotc.mtgo.gre.external.messaging.Messages.Prompt
import wotc.mtgo.gre.external.messaging.Messages.PromptParameter
import wotc.mtgo.gre.external.messaging.Messages.Visibility
import wotc.mtgo.gre.external.messaging.Messages.ZoneInfo
import wotc.mtgo.gre.external.messaging.Messages.ZoneType

/** Value-only GRE preparation for coordinator-owned modal CastingTimeOptionsReq windows. */
internal class ModalChoiceWindowMaterializer(
    private val seatId: Int,
) {
    data class Prepared(
        val materialization: SettledPromptMaterialization,
        val sourceInstanceId: Int,
    )

    fun prepare(
        context: SettledPromptMaterializationContext,
        window: ModalChoiceWindowValue,
    ): Prepared {
        val sourceCardInstanceId = context.requiredInstanceId(window.sourceForgeCardId, "ModalChoice source")
        val staged = window.triggered || window.activationModeChoice
        val sourceInstanceId =
            if (staged) {
                context.requiredInstanceId(
                    FrameIdResolver.triggerStackAbilityForgeId(window.sourceForgeAbilityId),
                    "ModalChoice source",
                )
            } else {
                sourceCardInstanceId
            }
        val req =
            CastingTimeOptionsBuilder.buildModalCastingTimeOptionsReq(
                parentGrpId = window.parentGrpId,
                modalOptions =
                    window.possible.map { option ->
                        CastingTimeOptionsBuilder.ModalOptionSpec(option.grpId, option.cost, option.weight)
                    },
                excludedOptions =
                    window.excluded.map { option ->
                        CastingTimeOptionsBuilder.ModalOptionSpec(option.grpId, option.cost, option.weight)
                    },
                minSel = window.min,
                // A weighted choice states its budget as the maximum: the chosen modes' weights sum to at most it.
                maxSel = window.budget ?: window.max,
                allowRepeat = window.allowRepeat,
                weighted = window.budget != null,
                sourceInstanceId = sourceInstanceId,
                grpId = window.ctoGrpId,
                ctoId = window.ctoId,
                playerIdToPrompt = context.seatId,
            )
        val state =
            context.gameState
                .toBuilder()
                .setPendingMessageCount(1)
                .also { builder ->
                    if (window.triggered) stageOnStack(builder, window, sourceInstanceId, sourceCardInstanceId, context)
                }.build()
        val messages =
            listOf(
                context.message(GREMessageType.GameStateMessage_695e) { it.gameStateMessage = state },
                context.message(GREMessageType.CastingTimeOptionsReq_695e) {
                    it.castingTimeOptionsReq = req
                    it.prompt =
                        Prompt
                            .newBuilder()
                            .setPromptId(PromptIds.CASTING_TIME_OPTIONS)
                            .apply {
                                if (window.isVote) {
                                    addParameters(
                                        PromptParameter
                                            .newBuilder()
                                            .setParameterName("choiceKind")
                                            .setType(ParameterType.NonLocalizedString)
                                            .setStringValue("vote"),
                                    )
                                }
                            }.build()
                    // A triggered ability's mode request carries no cancellation policy; votes and
                    // effect choices keep an explicit No.
                    when {
                        window.allowCancel -> it.allowCancel = AllowCancel.Abort
                        !window.triggerModeChoice -> it.allowCancel = AllowCancel.No_a526
                    }
                    it.allowUndo = window.allowCancel
                },
            )
        return Prepared(context.prepared(messages, awaitedRequest = messages.last()), sourceInstanceId)
    }

    /**
     * Retires the ability a mode prompt staged when no mode was chosen (an
     * unchosen trigger, or an activation cancelled at its mode request), so it
     * never goes on the stack: deletes it and lists [stack], the seat's
     * current stack, without it. An ability with a chosen mode keeps its
     * instance.
     */
    fun retireUnchosen(
        counter: LogicalSequencePlanner,
        abilityInstanceId: Int,
        stack: List<Int>,
    ): GREToClientMessage {
        val link = counter.nextGameStateLink()
        return GREToClientMessage
            .newBuilder()
            .setType(GREMessageType.GameStateMessage_695e)
            .setGameStateId(link.gsId)
            .setMsgId(counter.nextMsgId())
            .addSystemSeatIds(seatId)
            .setGameStateMessage(
                GameStateMessage
                    .newBuilder()
                    .setType(wotc.mtgo.gre.external.messaging.Messages.GameStateType.Diff)
                    .setGameStateId(link.gsId)
                    .setPrevGameStateId(link.prevGsId)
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
     * Shows the trigger whose modes are being chosen on top of the stack, as it is being put
     * there. A trigger the viewer does not hold yet is added; one still waiting in Pending,
     * as an ordered trigger is, moves to the stack under the same instance ID.
     */
    private fun stageOnStack(
        builder: GameStateMessage.Builder,
        window: ModalChoiceWindowValue,
        instanceId: Int,
        sourceCardInstanceId: Int,
        context: SettledPromptMaterializationContext,
    ) {
        val index = builder.gameObjectsList.indexOfFirst { it.instanceId == instanceId }
        val held = if (index >= 0) builder.getGameObjects(index) else context.projectedObject(instanceId)
        val staged =
            when {
                held == null ->
                    GameObjectInfo
                        .newBuilder()
                        .setInstanceId(instanceId)
                        .setGrpId(window.ctoGrpId)
                        .setType(GameObjectType.Ability)
                        .setZoneId(ZoneIds.STACK)
                        .setVisibility(Visibility.Public)
                        .setOwnerSeatId(context.seatId)
                        .setControllerSeatId(context.seatId)
                        .setObjectSourceGrpId(window.sourceCardGrpId)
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
