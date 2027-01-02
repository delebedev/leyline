package leyline.bridge.coord

import forge.ai.ComputerUtilMana
import forge.card.mana.ManaAtom
import forge.card.mana.ManaCost
import forge.card.mana.ManaCostShard
import forge.game.GameActionUtil
import forge.game.ability.AbilityKey
import forge.game.card.Card
import forge.game.card.CardCollection
import forge.game.cost.CostPart
import forge.game.cost.CostPartMana
import forge.game.cost.CostPartWithList
import forge.game.cost.CostSacrifice
import forge.game.cost.CostTap
import forge.game.cost.CostUntap
import forge.game.mana.Mana
import forge.game.mana.ManaCostBeingPaid
import forge.game.player.Player
import forge.game.spellability.SpellAbility
import forge.game.trigger.TriggerType
import forge.game.zone.ZoneType
import leyline.bridge.ActionManaCosts
import leyline.bridge.AutomaticPayer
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
                ?.let { card ->
                    if (kind == ManaSourcePaymentKind.AttackTax) {
                        owner.bridge.resolveGrpId(card)
                    } else {
                        owner.bridge.cardRepository.findGrpIdByName(card.name)
                    }
                }
                ?: request.sourceCardName?.let(owner.bridge.cardRepository::findGrpIdByName)
                ?: 0
        val sourceAbilityGrpId =
            if (kind == ManaSourcePaymentKind.Waterbend && sourceGrpId != 0) {
                owner.bridge.cardRepository.findKeywordAbilityGrpId(sourceGrpId, KeywordAbilityIds.WATERBEND) ?: 0
            } else if (kind == ManaSourcePaymentKind.AttackTax && source != null) {
                val card = owner.bridge.findCard(source)
                val data = owner.bridge.cardRepository.findByGrpId(sourceGrpId)
                request.attackTaxAbilityDefinitionId?.let { definition ->
                    if (card != null && data != null) owner.bridge.abilityRegistryFor(card, data)?.forStaticAbility(definition) else null
                } ?: 0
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
                stackAbility = request.manaPaymentStackAbilityId,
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
            stackAbility = prior.stackAbilityForgeId,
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
        stackAbility: Int?,
        sourceGrpId: Int,
        sourceAbilityGrpId: Int,
        costString: String?,
        defaultOptionIndex: Int,
        maxSelection: Int,
        payingAbility: SpellAbility?,
        payer: Player?,
    ): Built {
        // The ability the mana pays for and the player who pays it: for a ward tax, not the ability's controller.
        val manaPayment = payingAbility?.let { ability -> payer?.let { ability to it } }
        val costBeforePool = ManaColorMapping.manaCostOf(shardCounts(manaCost))
        val cost = manaPayment?.let { (ability, player) -> afterFloatingMana(costBeforePool, ability, player) } ?: costBeforePool
        val displayedCost = if (cost === costBeforePool) manaCost else wireCost(cost)
        // Forge's limit on how many permanents may help, such as a waterbend amount below the spell's generic cost.
        val candidates = if (selected.size < maxSelection) candidates(kind, handlesByOption, cost) else emptyList()
        val selectedIds = selected.mapTo(mutableSetOf()) { it.forgeCardId }
        val chosen = chosenCards(payer, selectedIds)
        val plan =
            manaPayment?.takeIf { !cost.isNoCost }?.let { (ability, player) ->
                autoTapSolution(ability, player, costBeforePool, chosen)
            }
        val planned =
            plan
                ?.autoTapActionsList
                .orEmpty()
                .map { it.instanceId to it.abilityGrpId }
                .toSet()
        val offered =
            manaPayment
                ?.let { (ability, player) ->
                    val abilities =
                        manaAbilities(player, selectedIds, chosen).filterKeys { offer ->
                            canOfferSourceMana(source, kind, ability, offer, planned)
                        }
                    if (kind == ManaSourcePaymentKind.AttackTax) {
                        val pays = canHelpPay(cost, ability, player)
                        // Going back to the declaration must undo every tap, and a nested mana cost could tap a
                        // source that cannot be undone.
                        return@let abilities.filterValues {
                            it.payCosts.totalMana.isZero && canReverseMana(it, player) && pays(it)
                        }
                    }
                    if (cost.isNoCost) return@let abilities.filterValues { !it.payCosts.hasSpecificCostType(CostSacrifice::class.java) }
                    // Forge's plan can also tap a land to pay for another source's mana ability.
                    val pays = canHelpPay(cost, ability, player)
                    abilities.filter { (offer, mana) ->
                        (offer.action.instanceId to offer.action.abilityGrpId) in planned ||
                            (!mana.payCosts.hasSpecificCostType(CostSacrifice::class.java) && pays(mana))
                    }
                }.orEmpty()
        val value =
            ManaSourcePaymentWindowValue(
                kind = kind,
                candidates = candidates,
                selections = selected,
                manaCost = displayedCost,
                sourceForgeCardId = source,
                stackAbilityForgeId = stackAbility,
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
                autoTapSolution =
                    plan?.takeIf {
                        kind != ManaSourcePaymentKind.AttackTax ||
                            planned.size == it.autoTapActionsCount &&
                            planned.all { (iid, grp) ->
                                offered.keys.any { offer ->
                                    offer.action.instanceId == iid &&
                                        offer.action.abilityGrpId == grp
                                }
                            }
                    },
                manaPaysRest =
                    displayedCost.isEmpty() ||
                        (
                            kind != ManaSourcePaymentKind.AttackTax &&
                                payingAbility != null &&
                                payer != null &&
                                AutomaticPayer.manaPays(costBeforePool, payingAbility, payer, chosen)
                        ),
            )
        return Built(value, offered)
    }

    /** Forge's plan checks that the permanent can make mana for its own ability. */
    private fun canOfferSourceMana(
        paymentSource: ForgeCardId?,
        kind: ManaSourcePaymentKind,
        ability: SpellAbility,
        offer: ManaSourcePaymentManaAbilityValue,
        planned: Set<Pair<Int, Int>>,
    ): Boolean {
        if (offer.forgeCardId != paymentSource) return true
        return when (kind) {
            ManaSourcePaymentKind.OptionalPayment, ManaSourcePaymentKind.AttackTax -> true
            ManaSourcePaymentKind.Waterbend -> !ability.isSpell && (offer.action.instanceId to offer.action.abilityGrpId) in planned
            ManaSourcePaymentKind.Convoke, ManaSourcePaymentKind.Improvise -> false
        }
    }

    private fun candidates(
        kind: ManaSourcePaymentKind,
        handlesByOption: Map<Int, Card>,
        cost: ManaCost,
    ): List<ManaSourcePaymentCandidateValue> {
        val convoke = kind == ManaSourcePaymentKind.Convoke
        if (!convoke && cost.genericCost == 0) return emptyList()
        // A mana activation can already have used a helper, either as its source or to pay its cost.
        val available = handlesByOption.filterValues { !it.isTapped && it in it.game.getCardsIn(ZoneType.Battlefield) }
        // Forge picks the shards; a creature that can make mana comes last so it may pay another symbol.
        val convokeShards =
            if (convoke) {
                ComputerUtilMana.getConvokeOrImproviseFromList(
                    cost,
                    available.values.sortedBy { it.manaAbilities.isNotEmpty() }.toMutableList(),
                    false,
                    true,
                )
            } else {
                emptyMap()
            }
        return available.mapNotNull { (option, card) ->
            val shard =
                if (convoke) {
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
    }

    /**
     * Whether [player] can still pay the mana [mana] costs, now that the [chosen] cards are used. Forge can only
     * be told to leave their {T} abilities alone, so none is payable while a chosen card makes mana without
     * {T}, such as an Eldrazi Spawn, or an untapped card can use one up for mana, such as a Springleaf Drum.
     */
    private fun payableWithout(
        chosen: List<Card>,
        mana: SpellAbility,
        player: Player,
    ): Boolean {
        val fee = mana.payCosts?.totalMana ?: return true
        if (chosen.isEmpty() || fee.isZero) return true
        return chosen.all { card -> card.manaAbilities.all { it.payCosts.hasTapCost() } } &&
            player.getCardsIn(ZoneType.Battlefield).all { card ->
                card.manaAbilities.all { ability ->
                    card.isTapped &&
                        ability.payCosts.hasTapCost() ||
                        ability.payCosts.costParts.none { it.usesAnotherCard() }
                }
            } &&
            AutomaticPayer.manaPays(fee, mana, player, chosen + mana.hostCard)
    }

    private fun chosenCards(
        payer: Player?,
        chosen: Set<ForgeCardId>,
    ): List<Card> = payer?.getCardsIn(ZoneType.Battlefield).orEmpty().filter { ForgeCardId(it.id) in chosen }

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
        AutomaticPayer.converting(payer, AutomaticPayer.conversions(ability, payer)) {
            if (!pool.payManaCostFromPool(toPay, ability, true, spent)) pool.refundMana(spent)
        }
        return toPay.toManaCost()
    }

    /** Forge's test, as its own payment prompt applies it, for a mana ability whose mana [ability]'s [cost] can use. */
    private fun canHelpPay(
        cost: ManaCost,
        ability: SpellAbility,
        payer: Player,
    ): (SpellAbility) -> Boolean {
        val toPay = ManaCostBeingPaid(cost)
        val usable =
            AutomaticPayer.converting(payer, AutomaticPayer.conversions(ability, payer)) {
                (ManaAtom.MANATYPES.map { it.toInt() } + ManaAtom.GENERIC)
                    .filter { toPay.isAnyPartPayableWith(it.toByte(), payer.manaPool) }
                    .fold(0) { colors, color -> colors or color }
                    .toByte()
            }
        return { mana -> mana.isManaAbilityFor(ability, usable) }
    }

    private fun wireCost(cost: ManaCost): List<Pair<List<ManaColor>, Int>> =
        ManaColorMapping.paymentShardCounts(cost).map { (shard, count) -> ManaColorMapping.requirementColors(shard) to count }

    /**
     * The player's untapped mana sources that have not been chosen as helpers, as `Activate_Mana` actions
     * with their Forge abilities. Only abilities that cost the source's tap, its own sacrifice or mana: any
     * other cost part (another permanent, exile, discard, counters) asks a question the open payment cannot
     * answer, or spends a card the payment may count. The [chosen] cards cannot pay an ability's mana cost.
     */
    private fun manaAbilities(
        player: Player,
        excluded: Set<ForgeCardId>,
        chosen: List<Card>,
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
                        { source ->
                            val sourceId = identities[ForgeCardId(source.id)]?.value ?: 0
                            bridge.cardRepository.findByGrpId(bridge.resolveGrpId(source, sourceId))
                        },
                        { c, d -> bridge.abilityRegistryFor(c, d) },
                    ).filter { offer ->
                        offer.ability.payCosts
                            ?.costParts
                            .orEmpty()
                            .all { it.isOwnSourceOrMana() }
                    }.filter { payableWithout(chosen, it.ability, player) }
                    .map { ManaSourcePaymentManaAbilityValue(ForgeCardId(card.id), it.action) to it.ability }
            }.toMap()
    }

    private fun CostPart.usesAnotherCard(): Boolean = this is CostPartWithList && !payCostFromSource()

    private fun CostPart.isOwnSourceOrMana(): Boolean =
        this is CostTap || this is CostUntap || this is CostPartMana || (this is CostSacrifice && payCostFromSource())

    /**
     * Whether Forge can undo this activation when the payment is taken back. A mana ability may be undoable
     * until a tap or mana trigger runs, so ask Forge whether those can fire before activating it, for every
     * possible produced color, including replacements.
     */
    fun canReverseMana(
        ability: SpellAbility,
        payer: Player,
    ): Boolean {
        val cost = ability.payCosts ?: return false
        if (!ability.isUndoable || ability.subAbility != null) return false
        val game = payer.game
        val source = ability.hostCard
        // A post-tap trigger on the source can become runnable because it is now tapped.
        // Use Forge's trigger, zone and phase metadata without posing a live tap.
        if (cost.hasTapCost() &&
            source.triggers.any {
                it.mode in POST_TAP_TRIGGERS && !it.isSuppressed && it.phasesCheck(game) && it.zonesCheck(game.getZoneOf(source))
            }
        ) {
            return false
        }
        // Forge's mana prediction can mark dynamic production non-undoable. Probe a copy.
        val reversible =
            ActionManaCosts.affordabilityProbe(
                probe = {
                    val copy = ability.copy(payer)
                    GameActionUtil.generatedTotalMana(copy)
                    copy.isUndoable
                },
                fallback = { false },
            )
        if (!reversible) return false
        val parameters =
            AbilityKey.mapFromCard(ability.hostCard).apply {
                put(AbilityKey.Activator, payer)
                put(AbilityKey.Player, payer)
                put(AbilityKey.AbilityMana, ability)
                put(AbilityKey.SpellAbility, ability)
                put(AbilityKey.Produced, "W U B R G C")
                put(AbilityKey.Cause, ability)
                put(AbilityKey.Cards, CardCollection(ability.hostCard))
                put(AbilityKey.Attacker, false)
                put(AbilityKey.FirstTime, true)
            }
        val handler = game.triggerHandler
        return MANA_ACTIVATION_TRIGGERS.none { handler.getActiveTrigger(it, parameters).isNotEmpty() }
    }

    /**
     * Forge's plan for paying [cost] with mana, floating mana first and without the cards the player
     * already [chosen]. The payment request drops a plan with a step it does not offer.
     */
    private fun autoTapSolution(
        ability: SpellAbility,
        player: Player,
        cost: ManaCost,
        chosen: List<Card>,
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
        return ActionAutoTapSupport.build(ability, cost, context, chosen)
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

private val POST_TAP_TRIGGERS =
    listOf(TriggerType.TapAll, TriggerType.TapsForMana, TriggerType.ManaAdded, TriggerType.AbilityCast, TriggerType.AbilityResolves)
private val MANA_ACTIVATION_TRIGGERS = listOf(TriggerType.Taps) + POST_TAP_TRIGGERS
