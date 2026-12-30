package leyline.game.bundle

import leyline.bridge.handoff.BlockingInteraction
import leyline.game.mapping.PromptIds
import wotc.mtgo.gre.external.messaging.Messages.NumericInputReq
import wotc.mtgo.gre.external.messaging.Messages.NumericInputType
import wotc.mtgo.gre.external.messaging.Messages.ParameterType
import wotc.mtgo.gre.external.messaging.Messages.Prompt
import wotc.mtgo.gre.external.messaging.Messages.PromptParameter

/** The semantic label of a named amount selects `ChooseAnyAmount`; X can have separate display text. */
internal fun numericInputReq(
    interaction: BlockingInteraction.Numeric,
    sourceId: Int,
): NumericInputReq =
    NumericInputReq
        .newBuilder()
        .setMaxValue(interaction.max)
        .setStepSize(1)
        .setSourceId(sourceId)
        .setNumericInputType(
            if (interaction.instruction != null) NumericInputType.ChooseAnyAmount else NumericInputType.ChooseX_ad80,
        ).also { if (interaction.min > 0) it.minValue = interaction.min }
        .build()

/** Prompt `51` with the source card and any opt-in instruction text. */
internal fun numericInputPrompt(
    cardId: Int,
    instruction: String?,
): Prompt =
    Prompt
        .newBuilder()
        .setPromptId(PromptIds.NUMERIC_INPUT)
        .addParameters(cardIdPromptParameter(cardId))
        .apply {
            instruction?.let { text ->
                addParameters(
                    PromptParameter
                        .newBuilder()
                        .setParameterName("instruction")
                        .setType(ParameterType.NonLocalizedString)
                        .setStringValue(text),
                )
            }
        }.build()
