package leyline.game.bundle

import leyline.bridge.handoff.CardSelectKind
import leyline.bridge.handoff.CardSelectOriginZone
import leyline.bridge.handoff.CardSelectWindowValue
import leyline.bridge.handoff.hasPrivateCandidates
import leyline.bridge.types.StackAbilityKey
import leyline.game.mapping.PromptIds
import wotc.mtgo.gre.external.messaging.Messages.AllowCancel
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.IdType
import wotc.mtgo.gre.external.messaging.Messages.OptionContext
import wotc.mtgo.gre.external.messaging.Messages.Prompt
import wotc.mtgo.gre.external.messaging.Messages.SelectNReq
import wotc.mtgo.gre.external.messaging.Messages.SelectionContext
import wotc.mtgo.gre.external.messaging.Messages.SelectionListType
import wotc.mtgo.gre.external.messaging.Messages.SelectionValidationType
import wotc.mtgo.gre.external.messaging.Messages.Visibility

/** Value-only GRE preparation for coordinator-owned card-backed SelectN windows. */
internal class CardSelectWindowMaterializer {
    fun prepare(
        context: SettledPromptMaterializationContext,
        window: CardSelectWindowValue,
    ): SettledPromptMaterialization {
        val request = buildRequest(window, context)
        if (window.kind.hasPrivateCandidates) {
            requirePrivateCandidates(context, request.unfilteredIdsList.ifEmpty { request.idsList })
        }
        val hostId = window.sourceForgeCardId?.let { context.requiredInstanceId(it, "CardSelect card") } ?: 0
        val envelope = envelope(window, request, hostId)
        val state =
            context.gameState
                .toBuilder()
                .setPendingMessageCount(1)
                .build()
        val messages =
            listOf(
                context.message(GREMessageType.GameStateMessage_695e) {
                    it.gameStateMessage = state
                },
                context.message(GREMessageType.SelectNreq) {
                    it.selectNReq = envelope.req
                    it.prompt = envelope.prompt
                    if (envelope.allowCancel != AllowCancel.None_a526) it.allowCancel = envelope.allowCancel
                },
            )
        return context.prepared(messages, awaitedRequest = messages.last())
    }

    private fun buildRequest(
        window: CardSelectWindowValue,
        context: SettledPromptMaterializationContext,
    ): SelectNReq {
        val cleanup = window.kind == CardSelectKind.CleanupDiscard
        val discard = window.kind == CardSelectKind.Discard || cleanup
        return SelectNReq
            .newBuilder()
            .setContext(if (discard) SelectionContext.Discard_a163 else SelectionContext.Resolution_a163)
            .setListType(if (discard && !cleanup) SelectionListType.Static else SelectionListType.Dynamic)
            .setValidationType(SelectionValidationType.NonRepeatable)
            .setOptionContext(
                if (cleanup) {
                    OptionContext.TurnBased
                } else if (discard) {
                    OptionContext.Payment
                } else {
                    OptionContext.Resolution_a9d7
                },
            ).setMinWeight(Int.MIN_VALUE)
            .setMaxWeight(Int.MAX_VALUE)
            .setIdType(IdType.InstanceId_ab2c)
            .setMinSel(if (window.kind == CardSelectKind.Learn && window.candidates.isNotEmpty()) 1 else window.min)
            .setMaxSel(window.max)
            .addAllIds(window.candidates.map { context.requiredInstanceId(it.forgeCardId, "CardSelect card") })
            .apply {
                if (cleanup) {
                    clearMinWeight()
                    clearMaxWeight()
                }
                window.sourceForgeCardId?.let { sourceId = context.requiredInstanceId(it, "CardSelect card") }
                when (window.kind) {
                    CardSelectKind.LegendRule -> {
                        prompt = Prompt.getDefaultInstance()
                        sourceId = PromptIds.SELECT_N_LEGEND_RULE_SOURCE
                    }
                    CardSelectKind.LibraryPutback -> setSelectNInnerPrompt(PromptIds.SELECT_N_INNER_PARAMETER)
                    CardSelectKind.ManifestDread -> {
                        addAllUnfilteredIds(idsList)
                        setSelectNInnerPrompt(PromptIds.MANIFEST_DREAD_INNER_PARAMETER)
                    }
                    CardSelectKind.Resolution,
                    CardSelectKind.LibraryChoice,
                    CardSelectKind.ResolutionMapped,
                    -> {
                        if (window.shownForgeCardIds.isEmpty()) {
                            addAllUnfilteredIds(idsList)
                        } else {
                            addAllUnfilteredIds(window.shownForgeCardIds.map { context.requiredInstanceId(it, "CardSelect card") })
                        }
                        setSelectNInnerPrompt(PromptIds.SELECT_N_INNER_PARAMETER)
                    }
                    // protocol: SelectNReq.library-split
                    CardSelectKind.LibrarySplit -> Unit
                    CardSelectKind.Learn -> setSelectNInnerPrompt(PromptIds.SELECT_N_LEARN_INNER_PARAMETER)
                    CardSelectKind.CleanupDiscard -> Unit
                    CardSelectKind.Discard -> prompt = Prompt.newBuilder().setPromptId(PromptIds.DISCARD_COST).build()
                    CardSelectKind.Suspect -> setSelectNInnerPrompt(PromptIds.SELECT_N_INNER_PARAMETER)
                    CardSelectKind.SacrificeEffect -> {
                        setSelectNInnerPrompt(PromptIds.SELECT_N_SACRIFICE_INNER_PARAMETER)
                        if (window.forgeAbilityId != 0) {
                            sourceId =
                                context.requiredInstanceId(
                                    StackAbilityKey.FromAbility(window.forgeAbilityId),
                                    "CardSelect ability",
                                )
                        }
                    }
                    CardSelectKind.MutateTopBottom,
                    -> prompt = Prompt.newBuilder().setPromptId(PromptIds.SELECT_N).build()
                }
            }.build()
    }

    private fun envelope(
        window: CardSelectWindowValue,
        request: SelectNReq,
        hostId: Int,
    ): SelectNEnvelope =
        when (window.kind) {
            CardSelectKind.LegendRule -> SelectNEnvelope.legendRule(request)
            CardSelectKind.LibraryPutback -> SelectNEnvelope.libraryPutback(request)
            CardSelectKind.ManifestDread -> SelectNEnvelope.manifestDread(request)
            CardSelectKind.Resolution -> SelectNEnvelope.resolution(request, window.picksGoToChoosersHand)
            CardSelectKind.LibraryChoice -> SelectNEnvelope.libraryChoice(request)
            CardSelectKind.LibrarySplit -> SelectNEnvelope.librarySplit(request, hostId)
            CardSelectKind.ResolutionMapped -> SelectNEnvelope.mappedResolution(request)
            CardSelectKind.Learn ->
                SelectNEnvelope.learnLesson(
                    request,
                    when (window.candidates.map { it.originZone }.toSet()) {
                        setOf(CardSelectOriginZone.Hand) -> PromptIds.LEARN_DISCARD_ONLY
                        setOf(CardSelectOriginZone.Sideboard) -> PromptIds.LEARN_LESSON_ONLY
                        else -> PromptIds.LEARN_LESSON_OR_DISCARD
                    },
                )
            CardSelectKind.CleanupDiscard -> SelectNEnvelope.cleanupDiscard(request)
            CardSelectKind.Discard -> SelectNEnvelope.default(request)
            CardSelectKind.SacrificeEffect -> SelectNEnvelope.sacrificeEffect(request, hostId)
            CardSelectKind.Suspect -> SelectNEnvelope.suspectChoice(request)
            CardSelectKind.MutateTopBottom -> SelectNEnvelope.mutateTopBottom(request)
        }

    private fun requirePrivateCandidates(
        context: SettledPromptMaterializationContext,
        candidateIds: List<Int>,
    ) {
        val objectsById = context.gameState.gameObjectsList.associateBy { it.instanceId }
        candidateIds.forEach { candidateId ->
            val candidate = checkNotNull(objectsById[candidateId]) { "Private CardSelect candidate $candidateId was not projected" }
            check(candidate.visibility == Visibility.Private && candidate.viewersList == listOf(context.seatId)) {
                "Private CardSelect candidate $candidateId must be private to its chooser"
            }
        }
    }
}
