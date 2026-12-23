package leyline.game.bundle

import leyline.bridge.handoff.GatherCounterType
import leyline.bridge.handoff.GatherCountersWindowValue
import leyline.game.mapping.PromptIds
import wotc.mtgo.gre.external.messaging.Messages.*

/** Value-only GRE preparation for a GatherCounters payment. */
internal class GatherCountersWindowMaterializer {
    fun prepare(
        context: SettledPromptMaterializationContext,
        window: GatherCountersWindowValue,
    ): SettledPromptMaterialization {
        val destinationId = context.payCostsSourceId(window.promptSource)
        val payCosts =
            PayCostsReq
                .newBuilder()
                .setPaymentActions(ActionsAvailableReq.getDefaultInstance())
                .setEffectCostReq(
                    EffectCostReq
                        .newBuilder()
                        .setEffectCostType(EffectCostType.GatherCounters)
                        .setGatherReq(
                            GatherReq
                                .newBuilder()
                                .setDestinationId(destinationId)
                                .setAmountToGather(window.amountToGather)
                                .also { gather ->
                                    window.sources.forEach { source ->
                                        gather.addSources(
                                            GatherSource
                                                .newBuilder()
                                                .setSourceId(context.requiredInstanceId(source.forgeCardId, "PayCosts card"))
                                                .setMaxAmount(source.maxAmount),
                                        )
                                    }
                                },
                        ),
                ).build()
        val messages =
            listOf(
                context.message(GREMessageType.GameStateMessage_695e) {
                    it.gameStateMessage = context.gameState
                },
                context.message(GREMessageType.PayCostsReq_695e) {
                    it.payCostsReq = payCosts
                    it.prompt = prompt(window, destinationId)
                    it.allowCancel = AllowCancel.Abort
                    it.allowUndo = true
                },
            )
        return context.prepared(messages, awaitedRequest = messages.last())
    }

    private fun prompt(
        window: GatherCountersWindowValue,
        destinationId: Int,
    ): Prompt {
        if (window.counterType == GatherCounterType.P1P1 && window.amountToGather == 2) {
            return promptWithCardId(PromptIds.GATHER_TWO_P1P1_COUNTERS, destinationId)
        }
        val promptId =
            when (window.counterType) {
                GatherCounterType.P1P1 -> PromptIds.GATHER_P1P1_COUNTERS
                GatherCounterType.LOYALTY -> PromptIds.GATHER_LOYALTY_COUNTERS
                GatherCounterType.OTHER -> PromptIds.GATHER_COUNTERS
            }
        return promptWithCardId(promptId, destinationId)
            .toBuilder()
            .addParameters(
                PromptParameter
                    .newBuilder()
                    .setParameterName("Number")
                    .setType(ParameterType.Number)
                    .setNumberValue(window.amountToGather),
            ).build()
    }
}
