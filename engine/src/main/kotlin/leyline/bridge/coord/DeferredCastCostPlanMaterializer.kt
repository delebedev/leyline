package leyline.bridge.coord

import forge.card.mana.ManaCost
import forge.card.mana.ManaCostShard
import forge.game.GameActionUtil
import forge.game.card.Card
import forge.game.cost.CostBlight
import forge.game.cost.CostDiscard
import forge.game.cost.CostPartMana
import forge.game.cost.CostPayLife
import forge.game.cost.CostSacrifice
import forge.game.keyword.Keyword
import forge.game.keyword.KeywordInterface
import forge.game.keyword.KeywordWithCostInterface
import forge.game.mana.ManaCostBeingPaid
import forge.game.spellability.CastOfferEffect
import forge.game.spellability.OptionalCost
import forge.game.spellability.OptionalCostValue
import forge.game.spellability.SpellAbility
import forge.game.staticability.StaticAbilityLayer
import forge.game.zone.ZoneType
import leyline.bridge.ActionAvailability
import leyline.bridge.ActionManaCosts
import leyline.bridge.AdditionalCostChoices
import leyline.bridge.handoff.CastChoices
import leyline.bridge.handoff.DeferredCastCostPlan
import leyline.bridge.handoff.DeferredCastCostPlan.AdditionalCostKind
import leyline.bridge.handoff.GameActionBridge
import leyline.bridge.handoff.HybridManaAnswer
import leyline.bridge.handoff.ManaRequirementSpec
import leyline.bridge.handoff.PlayerAction
import leyline.bridge.hasAdditionalCostChoice
import leyline.bridge.types.ManaColorMapping
import leyline.bridge.types.SelectedAdditionalCost
import leyline.game.data.ADDITIONAL_COST_ABILITY_CATEGORY
import leyline.game.data.CardData
import leyline.game.data.CardRepository
import leyline.game.data.catalogKeywords
import leyline.game.mapping.ActionMapper
import leyline.game.state.GameBridge
import leyline.game.state.KeywordRowSlots
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

/** Forge-thread materialization of deferred-cast values and exact child handles. */
internal object DeferredCastCostPlanMaterializer {
    data class Result(
        val plan: DeferredCastCostPlan,
        val childSelections: Map<Long, RuntimeActionSelection>,
    )

    fun materialize(
        bridge: GameBridge,
        offer: GameActionBridge.ActionOffer,
        nextToken: () -> Long,
    ): Result? {
        materializeActivation(offer)?.let { return it }
        return materialize(offer, bridge.cardRepository, nextToken)
    }

    fun materialize(
        offer: GameActionBridge.ActionOffer,
        repository: CardRepository,
        nextToken: () -> Long,
    ): Result? {
        val command = offer.command as? PlayerAction.CastSpell ?: return null
        val ability = command.ability ?: return null
        val card = ability.hostCard ?: return null
        val player = ability.activatingPlayer ?: return null

        val hybrid = materializeManaPlan(ability, player)

        val optionalCosts =
            GameActionUtil.getOptionalCostValues(ability).filterNot { ability.isOptionalCostPaid(it.type) }
        val keywordCosts = card.binaryKeywordCosts()
        val effectComparison = if (keywordCosts.isEmpty()) optionalEffectComparison(ability, optionalCosts) else null
        val optional =
            if (optionalCosts.isEmpty() && keywordCosts.isEmpty()) {
                null
            } else {
                val cardData = repository.findByGrpId(offer.action.grpId)
                val rows = OptionalCostRows(card, cardData, repository)
                val entries =
                    optionalCosts.map { cost ->
                        rows
                            .entry(cost, effectComparison)
                            .copy(manaPlan = materializeManaPlan(GameActionUtil.addOptionalCosts(ability, listOf(cost)), player))
                    } +
                        keywordCosts.map { keyword ->
                            val name = keyword.keyword.toString()
                            DeferredCastCostPlan.OptionalCostEntry(
                                type = CastingTimeOptionType.AdditionalCost,
                                abilityGrpId = rows.id(name),
                                keywordName = name,
                                description = (keyword as? KeywordWithCostInterface)?.title,
                                manaPlan = hybrid,
                            )
                        }
                DeferredCastCostPlan.optional(entries, cardData?.manaCost.orEmpty())
            }

        val childSelections = linkedMapOf<Long, RuntimeActionSelection>()
        // Only the submitted way's options: another permission or alternative cost is another offer. Each option is its
        // own spell ability, and those ActionAvailability does not prove unaffordable are offered.
        val promptOptions =
            if (hasAdditionalCostChoice(card)) AdditionalCostChoices.promptOptions(ability, offer.castCandidates) else emptyList()
        val alternateChoices =
            if (promptOptions.size > 1) {
                offer.castCandidates
                    .mapIndexed { index, alternateAbility -> index to alternateAbility }
                    .filter { (_, alternateAbility) ->
                        promptOptions.any { it === alternateAbility } && ActionAvailability.canExecute(alternateAbility, player)
                    }.map { (index, alternateAbility) ->
                        val token = nextToken()
                        val kind = additionalCostKind(alternateAbility)
                        childSelections[token] =
                            RuntimeActionSelection(
                                offer.copy(
                                    command = command.copy(abilityId = index, ability = alternateAbility),
                                    castCandidates = emptyList(),
                                ),
                                offer.action,
                                CastChoices(selectedCost = SelectedAdditionalCost.Blight.takeIf { kind == AdditionalCostKind.Blight }),
                            )
                        DeferredCastCostPlan.AlternateCostChoice(
                            runtimeToken = token,
                            // Forge formats the additional cost before merging it into payCosts.
                            description = alternateAbility.description,
                            kind = kind,
                        )
                    }
            } else {
                emptyList()
            }
        val alternate = alternateChoices.takeIf { it.isNotEmpty() }?.let(DeferredCastCostPlan::alternate)
        if (hybrid == null && optional == null && alternate == null) return null

        return Result(
            DeferredCastCostPlan.frozen(offer.action.instanceId, offer.action.grpId, hybrid, optional, alternate),
            childSelections.toMap(),
        )
    }

    class OptionalCostRows(
        private val card: Card,
        private val cardData: CardData?,
        private val repository: CardRepository,
    ) {
        private val ids = cardData?.abilityIds.orEmpty().map { it.first }
        private val named = ids.map(repository::catalogKeywords)

        fun id(keyword: String): Int = KeywordRowSlots.matching(named, keyword).firstOrNull()?.let(ids::get) ?: 0

        // Generic costs have no keyword. Only a spell's own optional static can use its
        // additional-cost row; a cost granted by a different card cannot claim it.
        private fun genericCost(): Int {
            val own =
                card.staticAbilities.singleOrNull {
                    it.isIntrinsic && it.getParam("Mode") == "OptionalCost" && it.getParam("ValidCard") == "Card.Self"
                } ?: return 0
            // A named cost part such as Waterbend<4> can have its own keyword base.
            val keyword = own.getParam("Cost").substringBefore('<')
            id(keyword).takeIf { it != 0 }?.let { return it }
            val categories = cardData?.abilityCategories ?: return 0
            val row = ids.indices.singleOrNull { categories.getOrNull(it) == ADDITIONAL_COST_ABILITY_CATEGORY } ?: return 0
            return if (named[row].isEmpty()) ids[row] else 0
        }

        // Forge splits Kicker:G:W into two costs. A catalog can keep the declaration together
        // or give each cost its own Kicker row. An already-paid first cost can be absent from the offer.
        private fun secondKicker(): Int {
            val rows = KeywordRowSlots.matching(named, "Kicker").map(ids::get).toList()
            rows.getOrNull(1)?.let { return it }
            val only = rows.singleOrNull() ?: return 0
            val declaration = repository.findAbilityLocalization(only)?.declaration
            return if (declaration != null && declaration.count { it == ':' } >= 2) only else 0
        }

        fun entry(
            cost: OptionalCostValue,
            effectComparison: DeferredCastCostPlan.CastEffectComparison?,
        ): DeferredCastCostPlan.OptionalCostEntry {
            val kicker = cost.type == OptionalCost.Kicker1 || cost.type == OptionalCost.Kicker2
            val abilityGrpId =
                when (cost.type) {
                    OptionalCost.Kicker1 -> id("Kicker")
                    OptionalCost.Kicker2 -> secondKicker()
                    OptionalCost.PromiseGift -> id("Gift")
                    OptionalCost.Flash -> id("MayFlashCost")
                    OptionalCost.Generic -> genericCost()
                    OptionalCost.AltCost, OptionalCost.ReduceW, OptionalCost.ReduceU,
                    OptionalCost.ReduceB, OptionalCost.ReduceR, OptionalCost.ReduceG,
                    -> 0
                    else -> id(cost.type.name)
                }
            return DeferredCastCostPlan.OptionalCostEntry(
                if (kicker) CastingTimeOptionType.Kicker else CastingTimeOptionType.AdditionalCost,
                abilityGrpId,
                keywordName = null,
                description = cost.toString(),
                effectComparison = effectComparison,
            )
        }
    }

    fun optionalEffectComparison(
        ability: SpellAbility,
        costs: List<OptionalCostValue>,
    ): DeferredCastCostPlan.CastEffectComparison? =
        CastOfferEffect.inspect(ability, costs)?.let {
            DeferredCastCostPlan.CastEffectComparison(it.damageWithoutCost(), it.damageWithCost(), it.scryWithCost())
        }

    /** An activated ability, mana or not, defers only its per-symbol mana-or-alternative choices; it has no cast-time options. */
    private fun materializeActivation(offer: GameActionBridge.ActionOffer): Result? {
        val ability =
            when (val command = offer.command) {
                is PlayerAction.ActivateAbility -> command.ability
                is PlayerAction.ActivateMana -> command.ability
                else -> null
            } ?: return null
        val player = ability.activatingPlayer ?: return null
        val hybrid = materializeManaPlan(ability, player) ?: return null
        return Result(
            DeferredCastCostPlan.frozen(offer.action.instanceId, offer.action.grpId, hybrid, null, null),
            emptyMap(),
        )
    }

    private fun materializeManaPlan(
        ability: SpellAbility,
        player: forge.game.player.Player,
    ): DeferredCastCostPlan.HybridManaPlan? {
        val effectiveCost = ActionMapper.computeEffectiveCost(ability, player) ?: return null
        val lifeForBlack = player.hasKeyword("PayLifeInsteadOf:B")
        val paymentShards = ManaCostBeingPaid(effectiveCost).unpaidShards.manaChoiceShards(lifeForBlack)
        if (paymentShards.isEmpty()) return null

        val baseCost = ability.payCosts?.totalMana
        val printedShards = baseCost?.manaChoiceShards(lifeForBlack)
        val keepPrintedOrder = printedShards?.groupingBy { it }?.eachCount() == paymentShards.groupingBy { it }.eachCount()
        val promptShards = if (keepPrintedOrder) checkNotNull(printedShards) else paymentShards
        val rows = promptShards.map { checkNotNull(HybridManaChoices.options(it, lifeForBlack)) }
        val shardKeys = promptShards.map { it.name }
        val promptCost =
            if (keepPrintedOrder && rows.none { ManaColor.Phyrexian_afc9 in it }) checkNotNull(baseCost) else effectiveCost
        return DeferredCastCostPlan.HybridManaPlan.frozen(
            rows,
            shardKeys,
            promptCost.toManaRequirementSpecs(lifeForBlack),
            payableChoices(ability, player, effectiveCost, rows, shardKeys, lifeForBlack),
        )
    }

    /**
     * Every answer to the rows, in prompt order, whose cost Forge can pay now: the life it pays and the mana left over.
     * One symbol's answer can decide whether another's is payable, so whole combinations are checked, each distinct
     * leftover cost once. Null, so no answer is refused before payment, past [MAX_CHECKED_ROWS] rows and when the
     * spell may be reduced at payment by sources a mana-only check does not count. Runs for each offer a window
     * publishes.
     */
    private fun payableChoices(
        ability: SpellAbility,
        player: forge.game.player.Player,
        cost: ManaCost,
        rows: List<List<ManaColor>>,
        shardKeys: List<String>,
        lifeForBlack: Boolean,
    ): Set<List<ManaColor>>? {
        if (rows.size > MAX_CHECKED_ROWS || mayReduceAtPayment(ability, player)) return null
        val answers =
            rows.fold(listOf(emptyList<ManaColor>())) { partial, row ->
                partial.flatMap { prefix -> row.map { prefix + it } }
            }
        val payable = mutableMapOf<Pair<String, Int>, Boolean>()
        return answers.filterTo(linkedSetOf()) { choices ->
            val toPay = ManaCostBeingPaid(cost)
            val life =
                HybridManaChoices.apply(toPay, shardKeys.zip(choices, ::HybridManaAnswer), lifeForBlack)?.amount
                    ?: return@filterTo false
            payable.getOrPut(toPay.toManaCost().toString() to life) {
                HybridManaChoices.canPayLife(ability, player, life) &&
                    (toPay.isPaid || ActionManaCosts.canPayWithManaOnly(toPay, ability, player))
            }
        }
    }

    private const val MAX_CHECKED_ROWS = 6

    private val paymentReducers = listOf(Keyword.ASSIST, Keyword.DELVE, Keyword.CONVOKE, Keyword.IMPROVISE)

    /**
     * Forge reduces these costs at payment by tapping creatures or artifacts, exiling cards, a teammate's help, or the
     * mana value of the permanent an emerge or offering cast sacrifices. A keyword a static grants on the stack is not
     * on the card yet, so any such grant counts as a possible reducer.
     */
    private fun mayReduceAtPayment(
        ability: SpellAbility,
        player: forge.game.player.Player,
    ): Boolean =
        paymentReducers.any(ability.hostCard::hasKeyword) ||
            ability.isEmerge ||
            ability.isOffering ||
            ability.hasParam("TapCreaturesForMana") ||
            (ability.maxWaterbend ?: 0) > 0 ||
            player.game.action.hasStaticAbilityAffectingZone(ZoneType.Stack, StaticAbilityLayer.ABILITIES)

    private val binaryKeywordCostNames = setOf(Keyword.OFFSPRING, Keyword.CASUALTY, Keyword.CONSPIRE)

    private fun Card.binaryKeywordCosts(): List<KeywordInterface> =
        keywords.mapNotNull { keyword -> keyword.takeIf { it.keyword in binaryKeywordCostNames } }

    private fun additionalCostKind(ability: SpellAbility): DeferredCastCostPlan.AdditionalCostKind {
        val costs = ability.payCosts ?: return DeferredCastCostPlan.AdditionalCostKind.Unsupported
        if (costs.isOnlyManaCost) return DeferredCastCostPlan.AdditionalCostKind.Mana
        val nonManaPart = costs.costParts.filterNot { it is CostPartMana }.singleOrNull()
        if (nonManaPart is CostPayLife) {
            nonManaPart.amount.toIntOrNull()?.takeIf { it > 0 }?.let {
                return DeferredCastCostPlan.AdditionalCostKind.PayLife(it)
            }
        }
        if (nonManaPart?.amount == "1") {
            when {
                nonManaPart is CostSacrifice && nonManaPart.type == "Artifact" ->
                    return DeferredCastCostPlan.AdditionalCostKind.SacrificeArtifact
                nonManaPart is CostDiscard && nonManaPart.type == "Card" ->
                    return DeferredCastCostPlan.AdditionalCostKind.DiscardCard
            }
        }
        val parts = costs.costParts.map { it.javaClass.simpleName }
        return when {
            costs.costParts.any { it is CostBlight } -> DeferredCastCostPlan.AdditionalCostKind.Blight
            parts.any { it.contains("Sacrifice") } -> DeferredCastCostPlan.AdditionalCostKind.Sacrifice
            parts.any { it.contains("Exile") } -> DeferredCastCostPlan.AdditionalCostKind.Exile
            else -> DeferredCastCostPlan.AdditionalCostKind.Unsupported
        }
    }

    private fun Iterable<ManaCostShard>.manaChoiceShards(lifeForBlack: Boolean): List<ManaCostShard> =
        filter { HybridManaChoices.options(it, lifeForBlack) != null }

    private fun ManaCost.toManaRequirementSpecs(lifeForBlack: Boolean): List<ManaRequirementSpec> =
        buildList {
            for (shard in this@toManaRequirementSpecs) {
                val colors = HybridManaChoices.options(shard, lifeForBlack) ?: listOf(ManaColorMapping.fromShard(shard) ?: continue)
                add(ManaRequirementSpec.frozen(colors))
            }
            if (genericCost > 0) add(ManaRequirementSpec.frozen(listOf(ManaColor.Generic), genericCost))
        }
}
