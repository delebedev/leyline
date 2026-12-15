package leyline.bridge.coord

import leyline.bridge.handoff.DeferredCastCostPlan
import leyline.bridge.handoff.PromptSideEffect
import leyline.bridge.types.SeatId
import leyline.game.bundle.BundleBuilder
import leyline.game.bundle.LogicalSequencePlanner
import leyline.game.state.ProjectionState
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionType
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionsReq
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

internal data class DeferredCastOptionResponse(
    val ctoId: Int,
    val manaColor: ManaColor?,
)

internal data class DeferredCastResponse(
    val gameStateId: Int,
    val ctoId: Int,
    val selectedCtoId: Int?,
    val options: List<DeferredCastOptionResponse>,
)

internal class DeferredCastReceipt internal constructor(
    internal val actionId: String,
    internal val token: Long,
)

internal enum class DeferredCastRejection {
    Stale,
    Duplicate,
    WrongOption,
}

internal sealed interface DeferredCastAdmission {
    data class Rejected(
        val reason: DeferredCastRejection,
    ) : DeferredCastAdmission

    data object Optional : DeferredCastAdmission

    data class ManaAfterOptional(
        val receipt: DeferredCastReceipt,
        val plan: DeferredCastCostPlan.HybridManaPlan,
    ) : DeferredCastAdmission

    data class Hybrid(
        val receipt: DeferredCastReceipt,
        val optionalSelected: Boolean = false,
    ) : DeferredCastAdmission

    /** The answers leave a cost the board cannot pay: refuse them and ask the same rows again. */
    data class UnpayableMana(
        val receipt: DeferredCastReceipt,
        val plan: DeferredCastCostPlan.HybridManaPlan,
        val optionalSelected: Boolean,
    ) : DeferredCastAdmission

    data object Alternate : DeferredCastAdmission
}

internal interface DeferredCastActionOwner {
    fun completeDeferredClaim(
        claim: MatchActionWindowRuntime.ActionClaim,
        childToken: Long? = null,
    ): Boolean

    fun isDeferredClaim(claim: MatchActionWindowRuntime.ActionClaim): Boolean

    fun reopenDeferredClaim(claim: MatchActionWindowRuntime.ActionClaim): Boolean

    fun seatFor(actionId: String): SeatId
}

/** Owns exact deferred cast prompt correlation and retained cost choices. */
internal class DeferredCastWindowRuntime(
    private val owner: MatchCutCoordinator,
    private val actions: DeferredCastActionOwner,
) {
    internal var beforeMaterialization: (() -> Unit)? = null
    internal var beforeInstall: (() -> Unit)? = null

    private sealed interface Prompt {
        val actionClaim: MatchActionWindowRuntime.ActionClaim
        var request: GREToClientMessage
        var adopted: Boolean

        data class Optional(
            override val actionClaim: MatchActionWindowRuntime.ActionClaim,
            override var request: GREToClientMessage,
            val costCtoIds: List<Int>,
            val additionalCostGrpIdsByCtoId: Map<Int, Int>,
            val keywordCostsByCtoId: Map<Int, String>,
            override var adopted: Boolean = false,
        ) : Prompt

        data class HybridManaType(
            override val actionClaim: MatchActionWindowRuntime.ActionClaim,
            override var request: GREToClientMessage,
            val ctoIds: List<Int>,
            val plan: DeferredCastCostPlan.HybridManaPlan,
            val optionalSelected: Boolean,
            val reasked: Boolean,
            override var adopted: Boolean = false,
        ) : Prompt

        data class AlternateCostChoice(
            override val actionClaim: MatchActionWindowRuntime.ActionClaim,
            override var request: GREToClientMessage,
            val choicesByCtoId: Map<Int, DeferredCastCostPlan.AlternateCostChoice>,
            override var adopted: Boolean = false,
        ) : Prompt
    }

    private sealed interface Publication {
        val claim: MatchActionWindowRuntime.ActionClaim
        val request: CastingTimeOptionsReq

        data class Hybrid(
            override val claim: MatchActionWindowRuntime.ActionClaim,
            override val request: CastingTimeOptionsReq,
            val ctoIds: List<Int>,
            val plan: DeferredCastCostPlan.HybridManaPlan,
            val optionalSelected: Boolean,
            val reasked: Boolean = false,
        ) : Publication

        data class Optional(
            override val claim: MatchActionWindowRuntime.ActionClaim,
            override val request: CastingTimeOptionsReq,
            val ctoIds: List<Int>,
            val clearHybridStash: Boolean,
        ) : Publication

        data class Alternate(
            override val claim: MatchActionWindowRuntime.ActionClaim,
            override val request: CastingTimeOptionsReq,
            val ctoIds: List<Int>,
        ) : Publication
    }

    private var prompt: Prompt? = null

    fun publishHybrid(
        claim: MatchActionWindowRuntime.ActionClaim,
        request: CastingTimeOptionsReq,
        ctoIds: List<Int>,
        plan: DeferredCastCostPlan.HybridManaPlan,
    ) = publishClaimed(Publication.Hybrid(claim, request, ctoIds, plan, optionalSelected = false))

    fun publishHybrid(
        receipt: DeferredCastReceipt,
        request: CastingTimeOptionsReq,
        ctoIds: List<Int>,
        plan: DeferredCastCostPlan.HybridManaPlan,
        optionalSelected: Boolean = true,
        reasked: Boolean = false,
    ): Boolean = publishAdopted(receipt) { claim -> Publication.Hybrid(claim, request, ctoIds, plan, optionalSelected, reasked) }

    fun publishOptional(
        claim: MatchActionWindowRuntime.ActionClaim,
        request: CastingTimeOptionsReq,
        ctoIds: List<Int>,
        preserveHybridStash: Boolean = false,
    ) = publishClaimed(Publication.Optional(claim, request, ctoIds, clearHybridStash = !preserveHybridStash))

    fun publishOptional(
        receipt: DeferredCastReceipt,
        request: CastingTimeOptionsReq,
        ctoIds: List<Int>,
        preserveHybridStash: Boolean,
    ): Boolean = publishAdopted(receipt) { claim -> Publication.Optional(claim, request, ctoIds, clearHybridStash = !preserveHybridStash) }

    fun publishAlternate(
        claim: MatchActionWindowRuntime.ActionClaim,
        request: CastingTimeOptionsReq,
        ctoIds: List<Int>,
    ) = publishClaimed(Publication.Alternate(claim, request, ctoIds))

    fun deferredCostPlan(receipt: DeferredCastReceipt): DeferredCastCostPlan? =
        synchronized(owner.feedLock) {
            val pending = prompt ?: return@synchronized null
            if (pending.actionClaim.actionId != receipt.actionId ||
                pending.actionClaim.token != receipt.token ||
                !pending.adopted
            ) {
                return@synchronized null
            }
            pending.actionClaim.deferredCostPlan
        }

    fun hasPrompt(seatId: SeatId? = null): Boolean =
        synchronized(owner.feedLock) {
            prompt?.let { seatId == null || actions.seatFor(it.actionClaim.actionId) == seatId } == true
        }

    fun reconnectHorizonLocked(seatId: SeatId): PromptReconnectHorizon? {
        val pending = prompt?.takeUnless { it.adopted } ?: return null
        if (actions.seatFor(pending.actionClaim.actionId) != seatId) return null
        return PromptReconnectHorizon(PromptTerminalPriority.DeferredCast, pending.request) { request, _ ->
            check(prompt === pending && !pending.adopted) { "Deferred cast prompt changed during reconnect" }
            pending.request = request
        }
    }

    fun discard() =
        synchronized(owner.feedLock) {
            prompt?.actionClaim?.deferredCostPlan?.sourceCardId?.let { cardId ->
                owner.bridge.setSelectedAdditionalCost(cardId, null)
            }
            prompt = null
        }

    fun close(actionId: String) {
        synchronized(owner.feedLock) {
            val pending = prompt?.takeIf { it.actionClaim.actionId == actionId }
            pending?.actionClaim?.deferredCostPlan?.sourceCardId?.let { cardId ->
                owner.bridge.setSelectedAdditionalCost(cardId, null)
            }
            if (pending != null) {
                clearPaymentChoices(pending.actionClaim)
                prompt = null
            }
        }
    }

    fun admit(response: DeferredCastResponse): DeferredCastAdmission =
        synchronized(owner.feedLock) {
            val pending =
                prompt ?: return@synchronized DeferredCastAdmission.Rejected(
                    DeferredCastRejection.Stale,
                )
            if (response.gameStateId != pending.request.gameStateId) {
                return@synchronized DeferredCastAdmission.Rejected(
                    DeferredCastRejection.Stale,
                )
            }
            if (pending.adopted) {
                return@synchronized DeferredCastAdmission.Rejected(
                    DeferredCastRejection.Duplicate,
                )
            }
            val receipt = DeferredCastReceipt(pending.actionClaim.actionId, pending.actionClaim.token)
            when (pending) {
                is Prompt.Optional -> admitOptional(pending, response)
                is Prompt.HybridManaType -> admitHybrid(pending, response, receipt)
                is Prompt.AlternateCostChoice -> admitAlternate(pending, response)
            }
        }

    fun complete(receipt: DeferredCastReceipt): Boolean =
        synchronized(owner.feedLock) {
            val pending = prompt ?: return@synchronized false
            if (!pending.adopted ||
                pending.actionClaim.actionId != receipt.actionId ||
                pending.actionClaim.token != receipt.token
            ) {
                return@synchronized false
            }
            actions.completeDeferredClaim(pending.actionClaim).also { if (it) prompt = null }
        }

    fun cancel(promptGameStateId: Int): Boolean =
        synchronized(owner.feedLock) {
            val pending = prompt ?: return@synchronized false
            if (pending.request.gameStateId != promptGameStateId || !actions.isDeferredClaim(pending.actionClaim)) {
                return@synchronized false
            }
            val claim = pending.actionClaim
            prompt = null
            claim.deferredCostPlan?.sourceCardId?.let { cardId ->
                owner.bridge.setSelectedSpellGrpId(cardId, null)
                owner.bridge.setSelectedAdditionalCost(cardId, null)
            }
            clearPaymentChoices(claim)
            actions.reopenDeferredClaim(claim)
        }

    private fun clearPaymentChoices(claim: MatchActionWindowRuntime.ActionClaim) {
        claim.deferredCostPlan?.sourceCardId?.let { owner.bridge.consumeSelectedAdditionalCostGrpId(it) }
        val journal =
            owner.bridge
                .seat(actions.seatFor(claim.actionId))
                .prompt.journal
        journal.clearHybridManaStash()
        journal.consumeOptionalCostStash()
        journal.clearKeywordCostStash()
    }

    private fun admitOptional(
        pending: Prompt.Optional,
        response: DeferredCastResponse,
    ): DeferredCastAdmission {
        val chosen = response.ctoId
        val accepted = chosen != 0 && chosen in pending.costCtoIds
        val valid = chosen == 0 || accepted || chosen in pending.keywordCostsByCtoId
        if (!valid) {
            return DeferredCastAdmission.Rejected(
                DeferredCastRejection.WrongOption,
            )
        }
        pending.adopted = true
        val acceptedIndices = if (accepted && chosen !in pending.keywordCostsByCtoId) listOf(chosen - 1) else emptyList()
        val decisions = pending.keywordCostsByCtoId.values.associateWith { it == pending.keywordCostsByCtoId[chosen] }
        val seatBridge = owner.bridge.seat(actions.seatFor(pending.actionClaim.actionId))
        seatBridge.prompt.journal.record(PromptSideEffect.OptionalCostStash(acceptedIndices))
        pending.additionalCostGrpIdsByCtoId[chosen]?.let { grpId ->
            pending.actionClaim.deferredCostPlan
                ?.sourceCardId
                ?.let { cardId -> owner.bridge.setSelectedAdditionalCostGrpId(cardId, grpId) }
        }
        if (decisions.isNotEmpty()) seatBridge.prompt.journal.record(PromptSideEffect.KeywordCostStash(decisions))
        val plan = pending.actionClaim.deferredCostPlan
        if (plan?.manaAfterOptional == true) {
            val selectedMana =
                if (accepted) {
                    plan.optional
                        ?.entries
                        ?.getOrNull(chosen - 1)
                        ?.manaPlan
                } else {
                    plan.hybrid
                }
            if (selectedMana != null) {
                return DeferredCastAdmission.ManaAfterOptional(
                    DeferredCastReceipt(pending.actionClaim.actionId, pending.actionClaim.token),
                    selectedMana,
                )
            }
        }
        check(actions.completeDeferredClaim(pending.actionClaim)) { "Deferred optional action claim did not complete" }
        prompt = null
        return DeferredCastAdmission.Optional
    }

    private fun admitHybrid(
        pending: Prompt.HybridManaType,
        response: DeferredCastResponse,
        receipt: DeferredCastReceipt,
    ): DeferredCastAdmission {
        val seen = response.options.map { it.ctoId }
        if (seen.any { it != 0 && it !in pending.ctoIds } || seen.filter { it != 0 }.distinct().size != seen.count { it != 0 }) {
            return DeferredCastAdmission.Rejected(DeferredCastRejection.WrongOption)
        }
        val byCtoId = response.options.associateBy { it.ctoId }
        val promptChoices =
            pending.ctoIds.mapIndexed { index, ctoId ->
                byCtoId[ctoId]?.manaColor ?: response.options.getOrNull(index)?.manaColor
                    ?: pending.plan.promptColors.getOrNull(index) ?: ManaColor.TwoGeneric
            }
        val alternatives = pending.plan.alternatives
        if (promptChoices.withIndex().any { (index, choice) ->
                choice != pending.plan.promptColors[index] && choice != (alternatives.getOrNull(index) ?: ManaColor.TwoGeneric)
            } ||
            alternatives.contains(ManaColor.Phyrexian_afc9) &&
            pending.ctoIds.any { it !in byCtoId }
        ) {
            return DeferredCastAdmission.Rejected(DeferredCastRejection.WrongOption)
        }
        val choices = HybridManaChoices.inPaymentOrder(promptChoices, pending.plan.promptColors, pending.plan.paymentColors)
        pending.adopted = true
        // Asked once more only: answers refused again go on to payment, which rolls the cast back.
        if (!pending.reasked && !pending.plan.pays(choices)) {
            return DeferredCastAdmission.UnpayableMana(receipt, pending.plan, pending.optionalSelected)
        }
        owner.bridge
            .seat(actions.seatFor(pending.actionClaim.actionId))
            .prompt.journal
            .record(PromptSideEffect.HybridManaStash(choices))
        return DeferredCastAdmission.Hybrid(receipt, pending.optionalSelected)
    }

    private fun admitAlternate(
        pending: Prompt.AlternateCostChoice,
        response: DeferredCastResponse,
    ): DeferredCastAdmission {
        val selected = response.selectedCtoId ?: response.ctoId
        val choice =
            pending.choicesByCtoId[selected]
                ?: return DeferredCastAdmission.Rejected(
                    DeferredCastRejection.WrongOption,
                )
        pending.adopted = true
        val sourceCardId = pending.actionClaim.deferredCostPlan?.sourceCardId
        sourceCardId?.let { cardId ->
            owner.bridge.setSelectedAdditionalCost(cardId, choice.selectedCost)
        }
        val completed = actions.completeDeferredClaim(pending.actionClaim, choice.runtimeToken)
        if (!completed) {
            sourceCardId?.let { cardId -> owner.bridge.setSelectedAdditionalCost(cardId, null) }
        }
        check(completed) { "Deferred alternate action claim did not complete" }
        prompt = null
        return DeferredCastAdmission.Alternate
    }

    private fun optionalPrompt(
        claim: MatchActionWindowRuntime.ActionClaim,
        request: GREToClientMessage,
        ctoIds: List<Int>,
    ): Prompt.Optional {
        val entries =
            claim.deferredCostPlan
                ?.optional
                ?.entries
                .orEmpty()
        check(entries.size == ctoIds.size) { "Deferred optional-cost catalog no longer matches the action plan" }
        return Prompt.Optional(
            claim,
            request,
            ctoIds.toList(),
            entries
                .mapIndexedNotNull { index, entry ->
                    entry.abilityGrpId.takeIf { entry.type == CastingTimeOptionType.AdditionalCost }?.let { ctoIds[index] to it }
                }.toMap(),
            entries.mapIndexedNotNull { index, entry -> entry.keywordName?.let { ctoIds[index] to it } }.toMap(),
        )
    }

    private fun publishClaimed(publication: Publication) {
        owner.beforePublicationLock?.invoke()
        synchronized(owner.feedLock) {
            owner.ensureOpen()
            checkClaim(publication.claim)
            validate(publication)
            val seatId = actions.seatFor(publication.claim.actionId)
            owner.registerViewer(seatId)
            val routes = owner.viewerRoutes(seatId)
            val prior = owner.bridge.projectionStateSnapshot()
            val planner = LogicalSequencePlanner(prior.sequence)
            prepareAndInstallLocked(routes, publication, prior, planner)
        }
    }

    private fun publishAdopted(
        receipt: DeferredCastReceipt,
        publicationFor: (MatchActionWindowRuntime.ActionClaim) -> Publication,
    ): Boolean {
        synchronized(owner.feedLock) {
            if (adoptedPrompt(receipt) == null) return false
        }
        owner.beforePublicationLock?.invoke()
        synchronized(owner.feedLock) {
            owner.ensureOpen()
            val pending = adoptedPrompt(receipt) ?: return false
            checkClaim(pending.actionClaim)
            val publication = publicationFor(pending.actionClaim)
            validate(publication)
            val seatId = actions.seatFor(pending.actionClaim.actionId)
            owner.registerViewer(seatId)
            val routes = owner.viewerRoutes(seatId)
            val prior = owner.bridge.projectionStateSnapshot()
            val planner = LogicalSequencePlanner(prior.sequence)
            prepareAndInstallLocked(routes, publication, prior, planner)
            return true
        }
    }

    private fun adoptedPrompt(receipt: DeferredCastReceipt): Prompt? =
        prompt?.takeIf {
            it.adopted && it.actionClaim.actionId == receipt.actionId && it.actionClaim.token == receipt.token
        }

    private fun validate(publication: Publication) {
        when (publication) {
            is Publication.Hybrid ->
                check(publication.ctoIds.size == publication.plan.promptColors.size) {
                    "Deferred hybrid catalog no longer matches the action plan"
                }
            is Publication.Optional -> {
                val entries =
                    publication.claim.deferredCostPlan
                        ?.optional
                        ?.entries
                        .orEmpty()
                check(entries.size == publication.ctoIds.size) { "Deferred optional-cost catalog no longer matches the action plan" }
            }
            is Publication.Alternate -> {
                val tokens =
                    publication.claim.deferredCostPlan
                        ?.alternate
                        ?.choices
                        .orEmpty()
                check(tokens.size == publication.ctoIds.size) { "Deferred alternate-cost catalog no longer matches the action plan" }
            }
        }
    }

    private fun prepareAndInstallLocked(
        routes: List<BundleBuilder.ViewerRoute>,
        publication: Publication,
        prior: ProjectionState,
        planner: LogicalSequencePlanner,
    ) {
        val prepared = materialize(routes, publication.request, planner)
        val player = prepared.player
        val request = player.bundle.messages.single { it.hasCastingTimeOptionsReq() }
        val nextPrompt =
            when (publication) {
                is Publication.Hybrid ->
                    Prompt.HybridManaType(
                        publication.claim,
                        request,
                        publication.ctoIds.toList(),
                        publication.plan,
                        publication.optionalSelected,
                        publication.reasked,
                    )
                is Publication.Optional -> optionalPrompt(publication.claim, request, publication.ctoIds)
                is Publication.Alternate -> {
                    val choices =
                        publication.claim.deferredCostPlan
                            ?.alternate
                            ?.choices
                            .orEmpty()
                    Prompt.AlternateCostChoice(publication.claim, request, publication.ctoIds.zip(choices).toMap())
                }
            }
        install(prepared, nextPrompt, publication, prior, planner)
    }

    private fun materialize(
        routes: List<BundleBuilder.ViewerRoute>,
        request: CastingTimeOptionsReq,
        planner: LogicalSequencePlanner,
    ): BundleBuilder.PreparedViewerCut<BundleBuilder.ActionWindowPrepared> =
        try {
            beforeMaterialization?.invoke()
            val game = owner.bridge.getGame() ?: error("Game unavailable")
            val playerRoute = routes.single { it.viewer.role == leyline.game.state.ProjectionViewerRole.Player }
            playerRoute.builder.prepareCastingTimeOptions(game, planner, request, routes)
        } catch (ex: Exception) {
            owner.fail(ex)
        }

    private fun install(
        prepared: BundleBuilder.PreparedViewerCut<BundleBuilder.ActionWindowPrepared>,
        nextPrompt: Prompt,
        publication: Publication,
        prior: ProjectionState,
        planner: LogicalSequencePlanner,
    ) {
        owner.cutInstaller.install(
            PreparedCut.prepareForViewers(
                prior = prior,
                planner = planner,
                outputs = prepared.viewers.map { PreparedViewerOutput(it.seatId, it.batches) },
                projection = prepared.transition,
                closesPlaybackFrame = prepared.closesPlaybackFrame,
                playbackOwnerSeatId = actions.seatFor(publication.claim.actionId).takeIf { prepared.closesPlaybackFrame },
            ),
            CutInstallHooks(beforeInstall = beforeInstall),
            onInstalled = {
                prompt = nextPrompt
                when (publication) {
                    is Publication.Hybrid ->
                        owner.bridge
                            .seat(actions.seatFor(publication.claim.actionId))
                            .prompt.journal
                            .clearHybridManaStash()
                    is Publication.Optional -> clearCostStashes(publication.claim, publication.clearHybridStash)
                    is Publication.Alternate -> Unit
                }
            },
        ) { ex -> owner.fail(ex) }
    }

    private fun clearCostStashes(
        claim: MatchActionWindowRuntime.ActionClaim,
        clearHybrid: Boolean,
    ) {
        val journal =
            owner.bridge
                .seat(actions.seatFor(claim.actionId))
                .prompt.journal
        journal.clearKeywordCostStash()
        if (clearHybrid) journal.clearHybridManaStash()
        journal.clearCollectEvidenceCost()
    }

    private fun checkClaim(claim: MatchActionWindowRuntime.ActionClaim) {
        check(actions.isDeferredClaim(claim)) { "Deferred cast prompt is not owned by its action claim" }
    }
}
