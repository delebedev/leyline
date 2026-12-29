package leyline.copilot

import leyline.bridge.types.StaticChoiceIds
import wotc.mtgo.gre.external.messaging.Messages.AllowFailToFind
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.Group
import wotc.mtgo.gre.external.messaging.Messages.GroupReq
import wotc.mtgo.gre.external.messaging.Messages.GroupingContext
import wotc.mtgo.gre.external.messaging.Messages.GroupingStyle
import wotc.mtgo.gre.external.messaging.Messages.ManaColor
import wotc.mtgo.gre.external.messaging.Messages.NumericInputType
import wotc.mtgo.gre.external.messaging.Messages.OptionContext
import wotc.mtgo.gre.external.messaging.Messages.OrderingType
import wotc.mtgo.gre.external.messaging.Messages.SearchFromGroupsReq
import wotc.mtgo.gre.external.messaging.Messages.SelectNReq
import wotc.mtgo.gre.external.messaging.Messages.SelectionContext
import wotc.mtgo.gre.external.messaging.Messages.SelectionListType
import wotc.mtgo.gre.external.messaging.Messages.StaticList
import wotc.mtgo.gre.external.messaging.Messages.ZoneType

/**
 * Pure prompt → [SimDecision] defaults shared by the two response pipelines: the
 * copilot endpoint (its fallback when Forge AI declines, and its handler for
 * families Forge AI doesn't model) and the simclient greedy policy.
 *
 * Every function reads only the prompt — no game state — so it is the single
 * source of "the safe default answer" for a family. This is what lets the copilot
 * endpoint cover every prompt type simclient already handles instead of falling
 * through to `unrealizable`.
 */
internal object DefaultDecisions {
    private const val NUMERIC_INPUT_DEFAULT_MAX = 3

    /** Keep the order the engine offered. */
    fun order(msg: GREToClientMessage): SimDecision = SimDecision.Order(msg.orderReq.idsList.toList())

    /**
     * Allocate the required total with one point per target, giving the remainder to the first target.
     * A division with no per-target minimum (a prevention shield) is left to the game with an empty
     * answer: Leyline splits it evenly within each recipient's cap, which the request does not carry,
     * the outcome it gave before it asked.
     */
    fun distribution(msg: GREToClientMessage): SimDecision {
        val req = msg.distributionReq
        val ids = req.validSelectedTargetIdsList.ifEmpty { req.targetIdsList }
        if (req.minPerTarget == 0 && ids.isNotEmpty()) return SimDecision.Distribution(emptyMap())
        val min = req.minPerTarget.coerceAtLeast(1)
        val total = req.maxAmount.coerceAtLeast(req.minAmount)
        val amounts = ids.map { it to min }.toMutableList()
        val remainder = total - amounts.sumOf { it.second }
        if (remainder > 0 && amounts.isNotEmpty()) {
            val (id, amount) = amounts.first()
            amounts[0] = id to (amount + remainder)
        }
        return SimDecision.Distribution(amounts.toMap())
    }

    /** Take the required number of sought items. */
    fun search(msg: GREToClientMessage): SimDecision {
        val req = msg.searchReq
        val count = (if (req.maxFind > 0) req.maxFind else req.minFind).coerceAtLeast(req.minFind).coerceAtLeast(1)
        return SimDecision.Search(req.itemsSoughtList.take(count))
    }

    /**
     * Select the first permitted entries from the first grouped-search row, or find nothing when
     * the request is the branch [findsNothing] accepts. When no group can supply `minFind` alone,
     * fill rows across groups instead ([noGroupSuppliesMinFind]). Other requests without rows
     * have no legal answer; the placeholder returned for them fails validation.
     */
    fun groupedSearch(msg: GREToClientMessage): SimDecision {
        val req = msg.searchFromGroupsReq
        if (findsNothing(req)) return SimDecision.GroupedSearchFindNothing
        if (noGroupSuppliesMinFind(req)) return acrossGroups(req)
        val group =
            req.groupsList.firstOrNull()
                ?: return SimDecision.GroupedSearch(0, emptyList(), 0)
        val count = group.maxSelect.coerceAtLeast(1).let { if (req.maxFind > 0) it.coerceAtMost(req.maxFind) else it }
        return SimDecision.GroupedSearch(group.groupId, group.idsList.take(count), group.maxSelect)
    }

    /** The most cards one group row can name: its `maxSelect`, capped by the cards it offers. */
    fun groupCapacity(group: Group): Int = group.idsCount.coerceAtMost(group.maxSelect)

    /**
     * A `SingleGroup` request with groups none of which can supply `minFind` alone, such as
     * one-card groups of different names.
     */
    fun noGroupSuppliesMinFind(req: SearchFromGroupsReq): Boolean =
        req.groupingStyle == GroupingStyle.SingleGroup &&
            req.groupsCount > 0 &&
            req.groupsList.all { groupCapacity(it) < req.minFind }

    /**
     * Fill groups in request order, each up to its capacity, until `maxFind` cards are found.
     * When every offered card is fewer than `minFind`, this names them all.
     */
    private fun acrossGroups(req: SearchFromGroupsReq): SimDecision.GroupedSearchAcrossGroups {
        var remaining = if (req.maxFind > 0) req.maxFind else req.minFind
        val rows =
            req.groupsList.mapNotNull { group ->
                val take = groupCapacity(group).coerceAtMost(remaining)
                remaining -= take
                SimDecision.GroupedSearch(group.groupId, group.idsList.take(take), group.maxSelect).takeIf { take > 0 }
            }
        return SimDecision.GroupedSearchAcrossGroups(rows)
    }

    /** A single-group search that offers no groups and may find nothing, answered by a response with no groups. */
    fun findsNothing(req: SearchFromGroupsReq): Boolean =
        req.groupsCount == 0 &&
            req.groupingStyle == GroupingStyle.SingleGroup &&
            req.minFind == 0 &&
            req.allowFailToFind == AllowFailToFind.Any

    /** Echo the first complete replacement row as the documented default. */
    fun selectReplacement(msg: GREToClientMessage): SimDecision =
        SimDecision.SelectReplacement(msg.selectReplacementReq.replacementsList.first())

    /**
     * Pick a small legal X (min, capped at [NUMERIC_INPUT_DEFAULT_MAX]), and the least of an amount the
     * player gives away: a life bid, mana for another player's spell with assist, or cards exiled to cast a spell.
     */
    fun numericInput(msg: GREToClientMessage): SimDecision {
        val req = msg.numericInputReq
        if (req.numericInputType == NumericInputType.ChooseAnyAmount) return SimDecision.NumericInput(req.minValue)
        return SimDecision.NumericInput(req.minValue.coerceAtLeast(NUMERIC_INPUT_DEFAULT_MAX.coerceAtMost(req.maxValue)))
    }

    /**
     * Card names spanning the types a naming effect usually restricts to. The prompt lists
     * no permitted names, so a host answers a rejected name with the next one.
     */
    val CARD_NAME_CANDIDATES =
        listOf(
            "Grizzly Bears",
            "Plains",
            "Lightning Bolt",
            "Pacifism",
            "Ornithopter",
            "Divination",
            "Prodigal Sorcerer",
            "Mutavault",
            "Liliana of the Veil",
        )

    /** The first candidate name, or null when the prompt reports a rejected name. */
    fun cardName(msg: GREToClientMessage): SimDecision.CardName? =
        SimDecision.CardName(CARD_NAME_CANDIDATES.first()).takeUnless { msg.rejectsCardName() }

    fun GREToClientMessage.rejectsCardName(): Boolean = prompt.parametersList.any { it.parameterName == "validationError" }

    /** Submit an allocation only when the prompt constraints leave one possible answer. */
    fun forcedDistribution(msg: GREToClientMessage): SimDecision.Distribution? {
        val req = msg.distributionReq
        if (req.minAmount <= 0 || req.minAmount != req.maxAmount) return null
        if (req.existingDistributionValuesCount > 0 || req.requiredDistributionValuesCount > 0) return null
        val targets = (req.validSelectedTargetIdsList.ifEmpty { req.targetIdsList }).distinct()
        if (targets.isEmpty() || (req.targetIdsCount > 0 && targets.toSet() != req.targetIdsList.toSet())) return null
        val amount =
            when {
                targets.size == 1 -> req.minAmount
                req.minAmount == targets.size * req.minPerTarget -> req.minPerTarget
                else -> return null
            }
        if (amount < req.minPerTarget) return null
        return SimDecision.Distribution(targets.associateWith { amount })
    }

    /** Submit an effect-cost selection only when every offered candidate is required. */
    fun forcedEffectCost(msg: GREToClientMessage): SimDecision.EffectCost? {
        if (!msg.hasPayCostsReq() || !msg.payCostsReq.hasEffectCostReq()) return null
        val selection = msg.payCostsReq.effectCostReq.costSelection
        val ids = selection.idsList
        if (ids.isEmpty() || ids.distinct().size != ids.size) return null
        val min = selection.minSel.coerceAtLeast(0)
        val max = if (selection.maxSel > 0) selection.maxSel else min
        if (min == 0 || ids.size != min || ids.size > max) return null
        if (selection.weightsCount !in setOf(0, ids.size)) return null
        if (selection.weightsCount == ids.size) {
            val weight = selection.weightsList.sum()
            if (weight !in selection.minWeight..selection.maxWeight) return null
        }
        return SimDecision.EffectCost(ids)
    }

    /**
     * The first offered cards that pay an effect cost; null when they are too few. Where cards count by weight or by
     * power, they are taken until they reach the total.
     */
    fun firstEffectCost(msg: GREToClientMessage): SimDecision.EffectCost? {
        if (!msg.payCostsReq.hasEffectCostReq()) return null
        val selection = msg.payCostsReq.effectCostReq.costSelection
        val ids = selection.idsList
        val weighted = selection.weightsCount == ids.size
        // Only a total-power cost has no upper bound; its minimum counts power, not cards.
        val totalPower = weighted && selection.maxSel == Int.MAX_VALUE
        val total = if (totalPower) selection.minSel else selection.minWeight
        if (!weighted || total <= 0) {
            return ids
                .distinct()
                .take(selection.minSel)
                .takeIf { selection.minSel > 0 && it.size == selection.minSel }
                ?.let(SimDecision::EffectCost)
        }
        var reached = 0
        val count = selection.weightsList.indexOfFirst { weight -> (reached + weight).also { reached = it } >= total } + 1
        val least = if (totalPower) count else maxOf(count, selection.minSel)
        val most = selection.maxSel.takeIf { it > 0 } ?: selection.minSel
        return ids.take(least).takeIf { count > 0 && it.size <= most }?.let(SimDecision::EffectCost)
    }

    /** Gather the exact amount a counter cost asks for, from its sources in order; null when they hold too few. */
    fun gatherCounters(msg: GREToClientMessage): SimDecision.GatherCounters? {
        if (!msg.payCostsReq.effectCostReq.hasGatherReq()) return null
        val req = msg.payCostsReq.effectCostReq.gatherReq
        var remaining = req.amountToGather
        val amounts =
            req.sourcesList
                .associate { source ->
                    val take = minOf(source.maxAmount, remaining)
                    remaining -= take
                    source.sourceId to take
                }.filterValues { it > 0 }
        return SimDecision.GatherCounters(amounts).takeIf { remaining == 0 && amounts.isNotEmpty() }
    }

    /** The gathered counters when only one split is legal: a single source, or every counter on offer. */
    fun forcedGatherCounters(msg: GREToClientMessage): SimDecision.GatherCounters? {
        val req = msg.payCostsReq.effectCostReq.gatherReq
        return gatherCounters(msg)?.takeIf { req.sourcesCount == 1 || req.sourcesList.sumOf { it.maxAmount } == req.amountToGather }
    }

    /**
     * The fewest counters a `SelectCountersReq` accepts, taken from its pairs in order: a legal
     * answer that weighs nothing about the game. None when the request accepts none; null when it
     * offers too few.
     */
    fun minimumCounters(msg: GREToClientMessage): SimDecision.SelectCounters? {
        if (!msg.hasSelectCountersReq()) return null
        val req = msg.selectCountersReq
        var remaining = req.minSel
        if (remaining <= 0) return SimDecision.SelectCounters(emptyList())
        val selections =
            req.counterPairsList.mapNotNull { pair ->
                val take = minOf(pair.count, remaining)
                remaining -= take
                pair
                    .toBuilder()
                    .setCount(take)
                    .build()
                    .takeIf { take > 0 }
            }
        return SimDecision.SelectCounters(selections).takeIf { remaining == 0 }
    }

    /** Answer a "you may" trigger; accept by default. */
    fun optionalAction(accept: Boolean = true): SimDecision = SimDecision.OptionalAction(accept)

    /** A piles request: two specifications with no destination zone and no grouping context. */
    fun isPiles(req: GroupReq): Boolean =
        req.context == GroupingContext.None_a0f6 &&
            req.groupSpecsCount == 2 &&
            req.groupSpecsList.all { it.zoneType == ZoneType.None_a5ce }

    /** London mulligan: the second specification's lower bound is the number of cards put on the bottom. */
    fun mulliganBottomCount(req: GroupReq): Int? =
        req.takeIf { it.context == GroupingContext.LondonMulligan && it.groupSpecsCount == 2 }?.getGroupSpecs(1)?.lowerBound

    /**
     * The request's rows for a two-specification split: the offered cards of [second] in the
     * second row in [second]'s order, every other card in the first in request order, labelled
     * as the specifications are.
     */
    fun twoRows(
        req: GroupReq,
        second: List<Int>,
    ): SimDecision.GroupRows {
        val rows = listOf(req.instanceIdsList.filter { it !in second }, second.filter { it in req.instanceIdsList })
        return SimDecision.GroupRows(
            rows.zip(req.groupSpecsList) { ids, spec -> SimDecision.GroupRow(ids, spec.zoneType, spec.subZoneType) },
            req.groupType,
        )
    }

    /**
     * A piles split with [pile] in the face-down pile's row when a specification is face-down,
     * else in the first row; every other card goes in the other row. [pile] is kept as given in
     * either row, so a stray or repeated id fails validation wherever the pile sits.
     */
    fun pileRows(
        req: GroupReq,
        pile: List<Int>,
    ): SimDecision.GroupRows {
        val pileRow = req.groupSpecsList.indexOfFirst { it.isFacedown }.coerceAtLeast(0)
        val rest = req.instanceIdsList.filter { it !in pile }
        val rows = if (pileRow == 1) listOf(rest, pile) else listOf(pile, rest)
        return SimDecision.GroupRows(
            rows.zip(req.groupSpecsList) { ids, spec -> SimDecision.GroupRow(ids, spec.zoneType, spec.subZoneType) },
            req.groupType,
            choiceRow = pileRow,
        )
    }

    /**
     * The unweighed rows for a London mulligan (the last cards of the hand to the bottom) or a
     * piles split (every card in the first pile); null for other splits.
     */
    fun groupRows(req: GroupReq): SimDecision.GroupRows? =
        mulliganBottomCount(req)?.let { twoRows(req, req.instanceIdsList.takeLast(it)) }
            ?: if (isPiles(req)) pileRows(req, req.instanceIdsList) else null

    /** Scry/surveil: keep everything on top (moves nothing). */
    fun group(msg: GREToClientMessage): SimDecision = SimDecision.GroupTop(msg.groupReq.instanceIdsList.toList())

    /** Echo the engine's pre-filled combat damage assignment (lethal per blocker + trample overflow). */
    fun assignDamage(msg: GREToClientMessage): SimDecision =
        SimDecision.AssignDamage(
            msg.assignDamageReq.damageAssignersList.map { da ->
                SimDecision.DamageAssignerDecision(
                    instanceId = da.instanceId,
                    totalDamage = da.totalDamage,
                    assignments =
                        da.assignmentsList.map { assignment ->
                            SimDecision.DamageAssignmentDecision(
                                instanceId = assignment.instanceId,
                                minDamage = assignment.minDamage,
                                maxDamage = assignment.maxDamage.takeIf { it > 0 } ?: da.totalDamage,
                                assignedDamage = assignment.assignedDamage,
                            )
                        },
                )
            },
        )

    /** A request to order simultaneous triggered abilities. */
    fun isTriggerOrder(req: SelectNReq): Boolean =
        req.context == SelectionContext.TriggeredAbility_c799 && req.optionContext == OptionContext.Stacking

    /** Lets the game order the triggers itself, keeping its own stack order. */
    val automaticTriggerOrder = SimDecision.SelectN(listOf(0), OrderingType.OrderArbitraryOnce)

    /**
     * Select the minimum required entries. A trigger order has no minimum to take: picking an
     * ability is a manual order, so it is left to the game.
     */
    fun selectN(msg: GREToClientMessage): SimDecision {
        val req = msg.selectNReq
        if (isTriggerOrder(req)) return automaticTriggerOrder
        val min = req.minSel.coerceAtLeast(0)
        val max = if (req.maxSel > 0) req.maxSel else min
        return SimDecision.SelectN(req.idsList.take(min.coerceAtMost(max)))
    }

    /**
     * Even, for a complete single-pick `Parities` prompt no mapping answered: a legal answer
     * that weighs nothing about the game. Null for every other list, a restricted list or a
     * multi-pick prompt. A complete `Colors` list may still offer only some colours, so no
     * colour is fixed. Type, subtype, name, counter, keyword and coin lists are left out: which
     * of their values a prompt accepts depends on the effect, or their values are not known.
     */
    fun staticListFallback(msg: GREToClientMessage): List<Int>? {
        if (!msg.hasSelectNReq()) return null
        val req = msg.selectNReq
        val max = if (req.maxSel > 0) req.maxSel else req.minSel
        if (req.listType != SelectionListType.Static || req.idsCount > 0 || req.minSel != 1 || max != 1) return null
        if (req.staticList != StaticList.Parities) return null
        return StaticChoiceIds.parityIdForName("even")?.let(::listOf)
    }

    /** Per-cto mana colours for a mana-type casting-time choice, or null if not one. */
    fun manaTypeChoices(msg: GREToClientMessage): List<Pair<Int, ManaColor>>? {
        val options =
            msg.castingTimeOptionsReq.castingTimeOptionReqList.filter {
                it.castingTimeOptionType == CastingTimeOptionType.ManaType && it.hasSelectManaTypeReq()
            }
        if (options.isEmpty()) return null
        return options.map { option ->
            val color =
                option.selectManaTypeReq.manaColorsList.firstOrNull { it != ManaColor.TwoGeneric && it != ManaColor.Phyrexian_afc9 }
                    ?: ManaColor.TwoGeneric
            option.ctoId to color
        }
    }

    /**
     * [minSel] modal grpIds, bound to the casting-time option that offered them: the
     * offered modes in order, cycling through them again when repeats are allowed and
     * fewer modes are offered than must be chosen. A weighted choice takes a mode only
     * while the weights stay within the budget `maxSel` states.
     */
    fun modalChoice(msg: GREToClientMessage): SimDecision.ModalChoice? {
        val option =
            msg.castingTimeOptionsReq.castingTimeOptionReqList
                .firstOrNull { it.castingTimeOptionType == CastingTimeOptionType.Modal_a7b4 && it.hasModalReq() }
                ?: return null
        val req = option.modalReq
        val min = req.minSel.coerceAtLeast(0)
        val max = if (req.maxSel > 0) req.maxSel else min
        val offered = req.modalOptionsList
        val order =
            if (req.repeatedSelectAllowed && offered.isNotEmpty()) List(min) { offered[it % offered.size] } else offered.take(min)
        var spent = 0
        val chosen =
            order
                .take(min.coerceAtMost(max))
                .filter { mode -> !req.isWeighted || (spent + mode.weight <= max).also { if (it) spent += mode.weight } }
        return SimDecision.ModalChoice(ctoId = option.ctoId, selectedGrpIds = chosen.map { it.grpId })
    }

    /** The grpIds [modalChoice] selects, for callers that do not submit the response themselves. */
    fun modalGrpIds(msg: GREToClientMessage): List<Int>? = modalChoice(msg)?.selectedGrpIds

    /**
     * The required branch pick for an alternate additional cost, or null if this
     * request carries no such option. The branch is named by a `selectNReq` id,
     * so declining with ctoId 0 leaves the cast unanswerable.
     */
    fun alternateCostChoice(msg: GREToClientMessage): SimDecision.AlternateCost? {
        val option =
            msg.castingTimeOptionsReq.castingTimeOptionReqList
                .firstOrNull { it.castingTimeOptionType == CastingTimeOptionType.ChooseOrCost && it.hasSelectNReq() }
                ?: return null
        val optionIndex = option.selectNReq.idsList.firstOrNull() ?: return null
        return SimDecision.AlternateCost(ctoId = option.ctoId, optionIndex = optionIndex)
    }

    /** CastingTimeOptions: mana-type, else modal, else alternate cost, else decline optional costs (ctoId 0). */
    fun castingTimeOptions(
        msg: GREToClientMessage,
        acceptOptionalCosts: Boolean = false,
    ): SimDecision {
        manaTypeChoices(msg)?.let { return SimDecision.ManaTypeChoices(it) }
        modalChoice(msg)?.let { return it }
        alternateCostChoice(msg)?.let { return it }
        if (!acceptOptionalCosts) return SimDecision.OptionalCost.DECLINE
        val row =
            msg.castingTimeOptionsReq.castingTimeOptionReqList
                .firstOrNull { it.ctoId != 0 && it.castingTimeOptionType in SimDecision.OptionalCost.TYPES }
                ?: return SimDecision.OptionalCost.DECLINE
        return SimDecision.OptionalCost(row.ctoId, row.castingTimeOptionType)
    }
}
