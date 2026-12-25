package leyline.game.bundle

import leyline.bridge.handoff.ModalChoiceWindowValue
import leyline.bridge.types.StackAbilityKey
import leyline.game.mapping.PromptIds
import wotc.mtgo.gre.external.messaging.Messages.AllowCancel
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.ParameterType
import wotc.mtgo.gre.external.messaging.Messages.Prompt
import wotc.mtgo.gre.external.messaging.Messages.PromptParameter

/** Value-only GRE preparation for coordinator-owned modal CastingTimeOptionsReq windows. */
internal class ModalChoiceWindowMaterializer {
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
                    StackAbilityKey.FromAbility(window.sourceForgeAbilityId),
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
                    if (window.triggered) {
                        StagedTriggers.stage(
                            builder,
                            context,
                            sourceInstanceId,
                            sourceCardInstanceId,
                            abilityGrpId = window.ctoGrpId,
                            sourceCardGrpId = window.sourceCardGrpId,
                        )
                    }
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
}
