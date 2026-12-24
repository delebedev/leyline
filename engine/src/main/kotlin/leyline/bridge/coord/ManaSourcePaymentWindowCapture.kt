package leyline.bridge.coord

import forge.ai.ComputerUtilMana
import forge.card.mana.ManaCost
import forge.card.mana.ManaCostShard
import forge.game.card.Card
import forge.game.cost.CostPart
import forge.game.cost.CostPartMana
import forge.game.cost.CostTap
import forge.game.cost.CostUntap
import forge.game.mana.Mana
import forge.game.mana.ManaCostBeingPaid
import forge.game.player.Player
import forge.game.spellability.SpellAbility
import forge.game.zone.ZoneType
import leyline.bridge.handoff.ManaSourcePaymentCandidateValue
import leyline.bridge.handoff.ManaSourcePaymentKind
import leyline.bridge.handoff.ManaSourcePaymentManaAbilityValue
import leyline.bridge.handoff.ManaSourcePaymentSelectionValue
import leyline.bridge.handoff.ManaSourcePaymentWindowValue
import leyline.bridge.handoff.PromptRequest
import leyline.bridge.handoff.ResolvedPromptRoute
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.GrpId
import leyline.bridge.types.ManaColorMapping
import leyline.bridge.types.ManaCostText
import leyline.game.data.KeywordAbilityIds
import leyline.game.mapping.ActionAutoTapSupport
import leyline.game.mapping.ActionBuildContext
import leyline.game.mapping.ActivatedActionEmitter
import wotc.mtgo.gre.external.messaging.Messages.AutoTapSolution
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

/** Engine-thread freezing and immutable re-planning for iterative mana-source payments. */
internal class ManaSourcePaymentWindowCapture(
    private val owner: MatchCutCoordinator,
) {
    data class Initial(
        val value: ManaSourcePaymentWindowValue,
        val handlesByOption: Map<Int, Card>,
        val manaAbilities: Map<ManaSourcePaymentManaAbilityValue, SpellAbility>,
    )

    /** A window value with the Forge mana ability behind each of its `Activate_Mana` offers. */
    data class Built(
        val value: ManaSourcePaymentWindowValue,
        val manaAbilities: Map<ManaSourcePaymentManaAbilityValue, SpellAbility>,
    )

    fun initial(
        request: PromptRequest,
        candidateHandles: List<Card>,
        payingAbility: SpellAbility?,
        payer: Player?,
    ): Initial {
        val route = request.route as? ResolvedPromptRoute.PayCosts ?: error("Mana-source payment requires a PayCosts route")
        val kind = route.descriptor.manaSourcePayment ?: error("PayCosts route is not an iterative mana-source payment")
        val handlesById = candidateHandles.associateBy { it.id }
        require(handlesById.size == candidateHandles.size) { "Mana-source payment candidates must have unique Forge ids" }
        val handlesByOption =
            request.candidateRefs.associate { ref ->
                ref.index to (handlesById[ref.entityId] ?: error("Missing mana-source candidate ${ref.entityId}"))
            }
        require(handlesByOption.size == request.candidateRefs.size) { "Mana-source payment option indices must be unique" }
        val source = request.sourceEntityId?.let(::ForgeCardId)
        val sourceGrpId =
            source
                ?.let(owner.bridge::findCard)
                ?.let { card -> owner.bridge.cardRepository.findGrpIdByName(card.name) }
                ?: request.sourceCardName?.let(owner.bridge.cardRepository::findGrpIdByName)
                ?: 0
        val sourceAbilityGrpId =
            if (kind == ManaSourcePaymentKind.Waterbend && sourceGrpId != 0) {
                owner.bridge.cardRepository.findKeywordAbilityGrpId(sourceGrpId, KeywordAbilityIds.WATERBEND) ?: 0
            } else {
                0
            }
        val built =
            buildValue(
                kind = kind,
                handlesByOption = handlesByOption,
                selected = emptyList(),
                manaCost = request.waterbendManaCost.map { (shard, count) -> ManaColorMapping.requirementColors(shard) to count },
                source = source,
                sourceGrpId = sourceGrpId,
                sourceAbilityGrpId = sourceAbilityGrpId,
                costString = request.waterbendCostString,
                defaultOptionIndex = request.defaultIndex,
                maxSelection = request.max,
                payingAbility = payingAbility,
                payer = payer,
            )
        return Initial(built.value, handlesByOption, built.manaAbilities)
    }

    /**
     * The window after the player chose [selectedOptions]. An empty list plans the same window again
     * after the player's mana abilities changed the board or the mana pool.
     */
    fun select(
        prior: ManaSourcePaymentWindowValue,
        handlesByOption: Map<Int, Card>,
        selectedOptions: List<Int>,
        payingAbility: SpellAbility?,
        payer: Player?,
    ): Built {
        val byOption = prior.candidates.associateBy { it.originalOptionIndex }
        val additions =
            selectedOptions.map { option ->
                val candidate = byOption[option] ?: error("Mana-source option $option is not currently available")
                ManaSourcePaymentSelectionValue(option, candidate.forgeCardId, candidate.paymentColor, candidate.costColors)
            }
        val nextSelections = prior.selections + additions
        val nextManaCost = reduceManaCost(prior.kind, prior.costBeforePool, additions)
        return buildValue(
            kind = prior.kind,
            handlesByOption = handlesByOption.filterKeys { option -> nextSelections.none { it.originalOptionIndex == option } },
            selected = nextSelections,
            manaCost = nextManaCost,
            source = prior.sourceForgeCardId,
            sourceGrpId = prior.sourceGrpId,
            sourceAbilityGrpId = prior.sourceAbilityGrpId,
            costString = prior.costString,
            defaultOptionIndex = prior.defaultOptionIndex,
            maxSelection = prior.maxSelection,
            payingAbility = payingAbility,
            payer = payer,
        )
    }

    @Suppress("LongParameterList") // one field per window value it builds
    private fun buildValue(
        kind: ManaSourcePaymentKind,
        handlesByOption: Map<Int, Card>,
        selected: List<ManaSourcePaymentSelectionValue>,
        manaCost: List<Pair<List<ManaColor>, Int>>,
        source: ForgeCardId?,
        sourceGrpId: Int,
        sourceAbilityGrpId: Int,
        costString: String?,
        defaultOptionIndex: Int,
        maxSelection: Int,
        payingAbility: SpellAbility?,
        payer: Player?,
    ): Built {
        // The ability the mana pays for and the player who pays it: for a ward tax, not the ability's controller.
        val manaPayment =
            payingAbility?.takeIf { kind != ManaSourcePaymentKind.Waterbend }?.let { ability -> payer?.let { ability to it } }
        val costBeforePool = ManaColorMapping.manaCostOf(shardCounts(manaCost))
        val cost = manaPayment?.let { (ability, player) -> afterFloatingMana(costBeforePool, ability, player) } ?: costBeforePool
        val displayedCost = if (cost === costBeforePool) manaCost else wireCost(cost)
        // Forge picks what each creature pays, as it does for the payment itself.
        val convokeShards =
            if (kind == ManaSourcePaymentKind.Convoke) {
                ComputerUtilMana.getConvokeOrImproviseFromList(cost, handlesByOption.values.toMutableList(), false, true)
            } else {
                emptyMap()
            }
        val candidates =
            handlesByOption.mapNotNull { (option, card) ->
                if (kind != ManaSourcePaymentKind.Convoke && cost.genericCost == 0) {
                    return@mapNotNull null
                }
                val shard =
                    if (kind == ManaSourcePaymentKind.Convoke) {
                        convokeShards[card]
                            ?: ComputerUtilMana.getConvokeOrImproviseFromList(cost, mutableListOf(card), false, true)[card]
                            ?: return@mapNotNull null
                    } else {
                        ManaCostShard.GENERIC
                    }
                val forgeId = ForgeCardId(card.id)
                val instanceId =
                    owner.bridge
                        .projectionStateSnapshot()
                        .identities.keyToInstanceId[forgeId]
                val grpId =
                    instanceId?.let { owner.bridge.resolveGrpId(card, it.value) }?.takeIf { it != 0 }
                        ?: owner.bridge.cardRepository.findGrpIdByName(card.name)
                        ?: 0
                ManaSourcePaymentCandidateValue(
                    originalOptionIndex = option,
                    forgeCardId = forgeId,
                    grpId = grpId,
                    fromCreature = card.isCreature,
                    paymentColor = ManaColorMapping.paymentWireColor(shard, card.color),
                    costColors = ManaColorMapping.requirementColors(shard),
                )
            }
        val selectedIds = selected.mapTo(mutableSetOf()) { it.forgeCardId }
        val paymentSourceIds = handlesByOption.values.mapTo(selectedIds.toMutableSet()) { ForgeCardId(it.id) }
        val offered = manaPayment?.let { (_, player) -> manaAbilities(player, paymentSourceIds + listOfNotNull(source)) }.orEmpty()
        val plan =
            manaPayment?.takeIf { !cost.isNoCost }?.let { (ability, player) -> autoTapSolution(ability, player, costBeforePool) }
        val waterbend =
            payingAbility
                ?.takeIf { kind == ManaSourcePaymentKind.Waterbend && !cost.isNoCost }
                ?.let { ability -> payer?.let { ability to it } }
        val identities =
            owner.bridge
                .projectionStateSnapshot()
                .identities.keyToInstanceId
        val selectedInstanceIds = selectedIds.mapNotNullTo(mutableSetOf()) { identities[it]?.value }
        val value =
            ManaSourcePaymentWindowValue(
                kind = kind,
                candidates = candidates,
                selections = selected,
                manaCost = displayedCost,
                sourceForgeCardId = source,
                sourceGrpId = sourceGrpId,
                sourceAbilityGrpId = sourceAbilityGrpId,
                costString =
                    if (selected.isEmpty() && cost === costBeforePool) {
                        costString
                    } else {
                        ManaCostText.clientText(shardCounts(displayedCost)).takeIf { it.isNotEmpty() }
                    },
                defaultOptionIndex = defaultOptionIndex,
                maxSelection = maxSelection,
                costBeforePool = manaCost,
                manaAbilities = offered.keys.toList(),
                autoTapSolution = plan,
                manaPaysRest =
                    displayedCost.isEmpty() ||
                        waterbend?.let { (ability, player) -> manaPaysWaterbend(cost, ability, player, selectedInstanceIds) }
                            ?: plan.tapsNone(selectedInstanceIds),
            )
        return Built(value, offered)
    }

    /** A waterbend request shows neither floating mana nor a solution, but Done still pays the rest with both. */
    private fun manaPaysWaterbend(
        cost: ManaCost,
        ability: SpellAbility,
        payer: Player,
        selectedInstanceIds: Set<Int>,
    ): Boolean =
        wireCost(afterFloatingMana(cost, ability, payer)).isEmpty() ||
            autoTapSolution(ability, payer, cost).tapsNone(selectedInstanceIds)

    /** Forge plans with chosen cards still untapped; a plan that taps one does not survive Done. */
    private fun AutoTapSolution?.tapsNone(selectedInstanceIds: Set<Int>): Boolean =
        this?.autoTapActionsList?.none { it.instanceId in selectedInstanceIds } == true

    /** What is left of [cost] after the floating mana Forge would spend on it. */
    private fun afterFloatingMana(
        cost: ManaCost,
        ability: SpellAbility,
        payer: Player,
    ): ManaCost {
        val pool = payer.manaPool
        if (pool.isEmpty || cost.isNoCost) return cost
        val toPay = ManaCostBeingPaid(cost)
        val spent = mutableListOf<Mana>()
        // Test payment: Forge refunds a full payment itself and leaves a partial one to the caller.
        if (!pool.payManaCostFromPool(toPay, ability, true, spent)) pool.refundMana(spent)
        return toPay.toManaCost()
    }

    private fun wireCost(cost: ManaCost): List<Pair<List<ManaColor>, Int>> =
        ManaColorMapping.paymentShardCounts(cost).map { (shard, count) -> ManaColorMapping.requirementColors(shard) to count }

    /**
     * The player's untapped mana sources that are not payment candidates, as `Activate_Mana` actions
     * with their Forge abilities. Only abilities that cost the source's tap or mana: any other cost
     * part (sacrifice, tapping another permanent, exile, discard, counters) asks a question the open
     * payment cannot answer, or spends a card the payment may count.
     */
    private fun manaAbilities(
        player: Player,
        excluded: Set<ForgeCardId>,
    ): Map<ManaSourcePaymentManaAbilityValue, SpellAbility> {
        val bridge = owner.bridge
        val identities = bridge.projectionStateSnapshot().identities.keyToInstanceId
        return player
            .getCardsIn(ZoneType.Battlefield)
            .filter { !it.isTapped && ForgeCardId(it.id) !in excluded }
            .flatMap { card ->
                val instanceId = identities[ForgeCardId(card.id)]?.value ?: return@flatMap emptyList()
                val grpId = bridge.resolveGrpId(card, instanceId)
                ActivatedActionEmitter
                    .buildActivateManaActions(
                        card,
                        instanceId,
                        grpId,
                        { bridge.cardRepository.findByGrpId(grpId) },
                        { c, d -> bridge.abilityRegistryFor(c, d) },
                    ).filter { offer ->
                        offer.ability.payCosts
                            ?.costParts
                            .orEmpty()
                            .all { it.isSelfTapOrMana() }
                    }.map { ManaSourcePaymentManaAbilityValue(ForgeCardId(card.id), it.action) to it.ability }
            }.toMap()
    }

    private fun CostPart.isSelfTapOrMana(): Boolean = this is CostTap || this is CostUntap || this is CostPartMana

    /**
     * Forge's plan for paying [cost] with mana, floating mana first. It may tap a card the player
     * already chose (still untapped in Forge); the payment request drops a plan with a step it does not offer.
     */
    private fun autoTapSolution(
        ability: SpellAbility,
        player: Player,
        cost: ManaCost,
    ): AutoTapSolution? {
        val bridge = owner.bridge
        val context =
            ActionBuildContext(
                player = player,
                idResolver = bridge::getOrAllocInstanceId,
                grpIdResolver = { c -> GrpId(bridge.resolveGrpId(c, bridge.instanceId(c))) },
                cardDataLookup = { bridge.cardRepository.findByGrpId(it.value) },
                abilityRegistryLookup = { c, d -> bridge.abilityRegistryFor(c, d) },
            )
        return ActionAutoTapSupport.build(ability, cost, context)
    }

    private fun reduceManaCost(
        kind: ManaSourcePaymentKind,
        cost: List<Pair<List<ManaColor>, Int>>,
        selections: List<ManaSourcePaymentSelectionValue>,
    ): List<Pair<List<ManaColor>, Int>> {
        val remaining = cost.associate { it.first to it.second }.toMutableMap()
        for (selection in selections) {
            val color = if (kind == ManaSourcePaymentKind.Convoke) selection.costColors else listOf(ManaColor.Generic)
            val next = (remaining[color] ?: 0) - 1
            if (next <= 0) remaining.remove(color) else remaining[color] = next
        }
        return cost.mapNotNull { (color, _) -> remaining[color]?.takeIf { it > 0 }?.let { color to it } }
    }

    private fun shardCounts(cost: List<Pair<List<ManaColor>, Int>>): List<Pair<ManaCostShard, Int>> =
        cost.mapNotNull { (colors, count) -> ManaColorMapping.shardForRequirement(colors)?.let { it to count } }
}
