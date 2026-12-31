package leyline.game.bundle

import leyline.game.mapping.PromptIds
import wotc.mtgo.gre.external.messaging.Messages.AllowCancel
import wotc.mtgo.gre.external.messaging.Messages.ParameterType
import wotc.mtgo.gre.external.messaging.Messages.Prompt
import wotc.mtgo.gre.external.messaging.Messages.PromptParameter
import wotc.mtgo.gre.external.messaging.Messages.SelectNReq

data class SelectNEnvelope(
    val req: SelectNReq,
    val prompt: Prompt,
    val allowCancel: AllowCancel = AllowCancel.None_a526,
    val gameStateAugmentation: GameStateAugmentation = GameStateAugmentation.None,
) {
    sealed interface GameStateAugmentation {
        data object None : GameStateAugmentation

        data object LookAndPick : GameStateAugmentation
    }

    companion object {
        fun default(req: SelectNReq): SelectNEnvelope =
            SelectNEnvelope(
                req = req,
                prompt = Prompt.newBuilder().setPromptId(PromptIds.SELECT_N).build(),
            )

        fun cleanupDiscard(req: SelectNReq): SelectNEnvelope =
            SelectNEnvelope(
                req = req,
                prompt =
                    Prompt
                        .newBuilder()
                        .setPromptId(PromptIds.DISCARD_TO_HAND_SIZE)
                        .addParameters(
                            PromptParameter
                                .newBuilder()
                                .setParameterName("NumberOfCards")
                                .setType(ParameterType.Number)
                                .setNumberValue(req.maxSel),
                        ).build(),
            )

        fun sacrificeEffect(
            req: SelectNReq,
            hostId: Int,
        ): SelectNEnvelope =
            SelectNEnvelope(
                req = req,
                prompt =
                    Prompt
                        .newBuilder()
                        .setPromptId(PromptIds.SELECT_N_SACRIFICE)
                        .addParameters(cardIdPromptParameter(hostId))
                        .addParameters(cardIdPromptParameter(req.maxSel))
                        .build(),
                allowCancel = AllowCancel.No_a526,
            )

        fun legendRule(req: SelectNReq): SelectNEnvelope =
            SelectNEnvelope(
                req = req,
                prompt =
                    Prompt
                        .newBuilder()
                        .setPromptId(PromptIds.SELECT_N_LEGEND_RULE)
                        .addParameters(cardIdPromptParameter())
                        .build(),
                allowCancel = AllowCancel.No_a526,
            )

        // protocol: SelectNReq.library-pick-to-hand
        fun resolution(
            req: SelectNReq,
            picksGoToChoosersHand: Boolean,
        ): SelectNEnvelope {
            val handPickCount = req.maxSel.takeIf { picksGoToChoosersHand && req.minSel == it }
            val promptId =
                when (handPickCount) {
                    1 -> PromptIds.SELECT_N_PUT_ONE_IN_HAND
                    2 -> PromptIds.SELECT_N_STOCK_UP
                    else -> return libraryChoice(req)
                }
            val selection =
                if (handPickCount == 1) {
                    req.toBuilder().apply { setSelectNInnerPrompt(PromptIds.SELECT_N_PUT_ONE_IN_HAND_INNER_PARAMETER) }.build()
                } else {
                    req
                }
            return SelectNEnvelope(
                req = selection,
                prompt = promptWithSourceAndCount(promptId, req),
                allowCancel = AllowCancel.No_a526,
                gameStateAugmentation = GameStateAugmentation.LookAndPick,
            )
        }

        fun mappedResolution(req: SelectNReq): SelectNEnvelope =
            SelectNEnvelope(
                req = req,
                prompt =
                    Prompt
                        .newBuilder()
                        .setPromptId(if (req.maxSel == 1) PromptIds.CHOOSE_CARD else PromptIds.CHOOSE_TYPE)
                        .build(),
                allowCancel = AllowCancel.No_a526,
                gameStateAugmentation = GameStateAugmentation.LookAndPick,
            )

        /**
         * A pick among library cards the effect shows its chooser, alone or with the chooser's hand;
         * the count lives in the request bounds.
         */
        fun libraryChoice(req: SelectNReq): SelectNEnvelope =
            mappedResolution(req).copy(prompt = Prompt.newBuilder().setPromptId(PromptIds.CHOOSE_CARD).build())

        /** One revealed library card onto the battlefield, the rest into hand, named by its source. */
        fun librarySplit(
            req: SelectNReq,
            hostId: Int,
        ): SelectNEnvelope =
            mappedResolution(req).copy(
                prompt =
                    Prompt
                        .newBuilder()
                        .setPromptId(
                            PromptIds.LIBRARY_SPLIT_TO_HAND,
                        ).addParameters(cardIdPromptParameter(hostId))
                        .build(),
            )

        fun manifestDread(req: SelectNReq): SelectNEnvelope =
            SelectNEnvelope(
                req = req,
                prompt = promptWithSourceAndCount(PromptIds.MANIFEST_DREAD, req),
                allowCancel = AllowCancel.No_a526,
            )

        fun libraryPutback(req: SelectNReq): SelectNEnvelope =
            SelectNEnvelope(
                req = req,
                prompt = promptWithSourceAndCount(PromptIds.SELECT_N_LIBRARY_PUTBACK, req),
                allowCancel = AllowCancel.No_a526,
            )

        fun suspectChoice(req: SelectNReq): SelectNEnvelope =
            SelectNEnvelope(
                req = req,
                prompt = promptWithSourceAndCount(PromptIds.SUSPECT_ONE_OF_THOSE_CREATURES, req),
                allowCancel = AllowCancel.Continue,
            )

        fun mutateTopBottom(req: SelectNReq): SelectNEnvelope =
            SelectNEnvelope(
                req = req,
                prompt = Prompt.newBuilder().setPromptId(PromptIds.SELECT_N).build(),
                allowCancel = AllowCancel.No_a526,
            )

        fun learnLesson(
            req: SelectNReq,
            promptId: Int,
        ): SelectNEnvelope =
            SelectNEnvelope(
                req = req,
                prompt = promptWithSourceAndCount(promptId, req),
                allowCancel = AllowCancel.Continue,
            )

        private fun promptWithSourceAndCount(
            promptId: Int,
            req: SelectNReq,
        ): Prompt =
            Prompt
                .newBuilder()
                .setPromptId(promptId)
                .addParameters(cardIdPromptParameter(req.sourceId))
                .addParameters(cardIdPromptParameter(req.maxSel))
                .build()
    }
}
