package leyline.game.bundle

import leyline.bridge.handoff.BlockingInteraction
import leyline.game.mapping.PromptIds
import wotc.mtgo.gre.external.messaging.Messages.NumericInputReq
import wotc.mtgo.gre.external.messaging.Messages.NumericInputType
import wotc.mtgo.gre.external.messaging.Messages.ParameterType
import wotc.mtgo.gre.external.messaging.Messages.Prompt
import wotc.mtgo.gre.external.messaging.Messages.PromptParameter

/** A life bid or an assist payment (the interactions with an instruction) is `ChooseAnyAmount`; every other number is `ChooseX`. */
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

/** Prompt `51` with the source card, plus the instruction text when the interaction has one. */
internal fun numericInputPrompt(
    interaction: BlockingInteraction.Numeric,
    cardId: Int,
): Prompt =
    Prompt
        .newBuilder()
        .setPromptId(PromptIds.NUMERIC_INPUT)
        .addParameters(cardIdPromptParameter(cardId))
        .apply {
            interaction.instruction?.let { text ->
                addParameters(
                    PromptParameter
                        .newBuilder()
                        .setParameterName("instruction")
                        .setType(ParameterType.NonLocalizedString)
                        .setStringValue(text),
                )
            }
        }.build()
