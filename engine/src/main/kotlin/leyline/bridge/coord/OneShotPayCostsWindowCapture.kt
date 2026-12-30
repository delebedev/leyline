package leyline.bridge.coord

import forge.game.card.Card
import leyline.bridge.handoff.OneShotPayCostsCandidateValue
import leyline.bridge.handoff.OneShotPayCostsWindowValue
import leyline.bridge.handoff.PayCostsPromptSourceInput
import leyline.bridge.handoff.PayCostsPromptSourceValue
import leyline.bridge.handoff.PayCostsRouteKind
import leyline.bridge.handoff.PromptOptionGap
import leyline.bridge.handoff.PromptRequest
import leyline.bridge.handoff.ResolvedPromptRoute
import leyline.bridge.handoff.TapPaymentKind
import leyline.bridge.handoff.recordOptionGap
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.SeatId

/** Engine-thread freezing for the non-iterative PayCosts routes. */
internal class OneShotPayCostsWindowCapture(
    private val owner: MatchCutCoordinator,
    private val seatId: SeatId,
) {
    data class Initial(
        val value: OneShotPayCostsWindowValue,
        val handlesByOption: Map<Int, Card>,
    )

    fun initial(
        request: PromptRequest,
        candidateHandles: List<Card>,
    ): Initial {
        val route = request.route as? ResolvedPromptRoute.PayCosts ?: error("One-shot payment requires a PayCosts route")
        require(route.descriptor.manaSourcePayment == null) { "Iterative mana-source payment cannot use one-shot runtime" }
        val handlesById = candidateHandles.associateBy { it.id }
        require(handlesById.size == candidateHandles.size) { "One-shot PayCosts candidates require unique Forge ids" }
        val handlesByOption =
            request.candidateRefs.associate { ref ->
                ref.index to (handlesById[ref.entityId] ?: error("Missing PayCosts candidate ${ref.entityId}"))
            }
        require(handlesByOption.size == request.candidateRefs.size) { "PayCosts option indices must be unique" }
        val weights = selectionWeights(route.descriptor.kind, request)
        val candidates =
            request.candidateRefs.mapIndexed { index, ref ->
                OneShotPayCostsCandidateValue(
                    originalOptionIndex = ref.index,
                    forgeCardId = ForgeCardId(ref.entityId),
                    weight = weights[index],
                )
            }
        val (minSelections, maxSelections) = selectionRange(route.descriptor.kind, request)
        val sourceForgeCardId = request.sourceEntityId?.let(::ForgeCardId)
        val tapPayment = route.descriptor.tapPayment
        require((route.descriptor.kind == PayCostsRouteKind.TapPayment) == (tapPayment != null)) {
            "Tap-payment routes require exactly one tap descriptor"
        }
        if (tapPayment?.kind == TapPaymentKind.TotalPower) {
            require(request.minSelectionWeight == tapPayment.required) {
                "Total-power threshold must match the route descriptor"
            }
        }
        val promptSource = freezePromptSource(request, request.payCostsPromptSource, sourceForgeCardId)
        if (tapPayment != null) require(promptSource != null) { "Tap payment requires an exact stack source" }
        return Initial(
            value =
                OneShotPayCostsWindowValue(
                    kind = route.descriptor.kind,
                    graveyardExileFilter = request.graveyardExileFilter,
                    candidates = candidates,
                    sourceForgeCardId = sourceForgeCardId,
                    promptSource = promptSource,
                    minSelections = minSelections,
                    maxSelections = maxSelections,
                    minimumWeight = request.minSelectionWeight,
                    tapPayment = tapPayment,
                    defaultOptionIndex = request.defaultIndex,
                ),
            handlesByOption = handlesByOption,
        )
    }

    private fun selectionWeights(
        kind: PayCostsRouteKind,
        request: PromptRequest,
    ): List<Int> =
        when (kind) {
            PayCostsRouteKind.CollectEvidence,
            -> {
                require(request.costSelectionWeights.size == request.candidateRefs.size) {
                    "$kind requires one weight per candidate"
                }
                request.costSelectionWeights.map { it.coerceAtLeast(0) }
            }
            PayCostsRouteKind.TapPayment ->
                if (routeTapPayment(request).kind == TapPaymentKind.TotalPower) {
                    require(request.costSelectionWeights.size == request.candidateRefs.size) {
                        "Total-power tap payment requires one weight per candidate"
                    }
                    request.costSelectionWeights.map { it.coerceAtLeast(0) }
                } else {
                    List(request.candidateRefs.size) { 1 }
                }
            PayCostsRouteKind.Sacrifice,
            PayCostsRouteKind.SelectCostExileFromGrave,
            PayCostsRouteKind.SelectCostReturnAttacker,
            PayCostsRouteKind.SelectCostReturnCreature,
            PayCostsRouteKind.StationTapCost,
            PayCostsRouteKind.EnlistCost,
            PayCostsRouteKind.ConvokeCost,
            PayCostsRouteKind.ImproviseCost,
            PayCostsRouteKind.WaterbendCost,
            PayCostsRouteKind.OptionalManaPayment,
            PayCostsRouteKind.AttackManaPayment,
            -> List(request.candidateRefs.size) { 1 }
        }

    private fun selectionRange(
        kind: PayCostsRouteKind,
        request: PromptRequest,
    ): Pair<Int, Int> =
        when (kind) {
            PayCostsRouteKind.CollectEvidence,
            PayCostsRouteKind.SelectCostExileFromGrave,
            -> request.min.coerceAtLeast(0) to request.max.coerceAtLeast(request.min)
            PayCostsRouteKind.TapPayment ->
                routeTapPayment(request).let { tap ->
                    if (tap.kind == TapPaymentKind.TotalPower) {
                        1 to request.candidateRefs.size
                    } else {
                        tap.required to tap.required
                    }
                }
            PayCostsRouteKind.Sacrifice,
            PayCostsRouteKind.SelectCostReturnAttacker,
            PayCostsRouteKind.SelectCostReturnCreature,
            PayCostsRouteKind.StationTapCost,
            PayCostsRouteKind.EnlistCost,
            PayCostsRouteKind.ConvokeCost,
            PayCostsRouteKind.ImproviseCost,
            PayCostsRouteKind.WaterbendCost,
            PayCostsRouteKind.OptionalManaPayment,
            PayCostsRouteKind.AttackManaPayment,
            -> {
                val exact = request.max.coerceAtLeast(1)
                exact to exact
            }
        }

    private fun routeTapPayment(request: PromptRequest) =
        checkNotNull((request.route as? ResolvedPromptRoute.PayCosts)?.descriptor?.tapPayment) {
            "Tap payment requires a route descriptor"
        }

    /** Freezes [input], and counts a gap on [request] when the catalog has no row for it. */
    internal fun freezePromptSource(
        request: PromptRequest,
        input: PayCostsPromptSourceInput?,
        fallbackCardId: ForgeCardId?,
    ): PayCostsPromptSourceValue? {
        return when (input) {
            is PayCostsPromptSourceInput.StackAbility -> {
                val abilityGrpId = input.abilityIdentity?.abilityGrpId ?: 0
                // The live source of a placed ability can have changed controller or ceased to exist.
                val game = owner.bridge.getGame() ?: error("Game unavailable")
                if (game.stack.any { it.spellAbility.id == input.forgeAbilityId }) {
                    if (abilityGrpId == 0) {
                        owner.bridge.promptBridge(seatId).recordOptionGap(request, PromptOptionGap.MissingLabel, emptyList())
                    }
                    return PayCostsPromptSourceValue.PlacedAbility(input.forgeAbilityId, input.sourceForgeCardId)
                }
                val source = owner.bridge.findCard(input.sourceForgeCardId) ?: error("PayCosts ability source is unavailable")
                val sourceCardGrpId = owner.bridge.cardGrpId(source) ?: 0
                if (abilityGrpId == 0 || sourceCardGrpId == 0) {
                    owner.bridge.promptBridge(seatId).recordOptionGap(request, PromptOptionGap.MissingLabel, emptyList())
                }
                val activator = input.activatorId?.let { id -> game.players.firstOrNull { it.id == id.value } }
                PayCostsPromptSourceValue.StackAbility(
                    forgeAbilityId = input.forgeAbilityId,
                    sourceForgeCardId = input.sourceForgeCardId,
                    abilityGrpId = abilityGrpId,
                    sourceCardGrpId = sourceCardGrpId,
                    ownerSeatId = owner.bridge.seatOf(source.owner)?.value ?: error("PayCosts source owner is unavailable"),
                    controllerSeatId =
                        owner.bridge.seatOf(activator ?: source.controller)?.value
                            ?: error("PayCosts ability controller is unavailable"),
                    targetForgeCardIds = input.targetForgeCardIds,
                )
            }
            is PayCostsPromptSourceInput.StackCard -> PayCostsPromptSourceValue.StackCard(input.forgeCardId)
            null -> fallbackCardId?.let(PayCostsPromptSourceValue::StackCard)
        }
    }
}
