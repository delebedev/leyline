package leyline.copilot

import leyline.bridge.handoff.AUTOMATIC_TRIGGER_ORDERING
import leyline.game.mapping.ZoneIds
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AllowCancel
import wotc.mtgo.gre.external.messaging.Messages.AllowFailToFind
import wotc.mtgo.gre.external.messaging.Messages.CardType
import wotc.mtgo.gre.external.messaging.Messages.CounterPair
import wotc.mtgo.gre.external.messaging.Messages.DamageRecType
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameObjectInfo
import wotc.mtgo.gre.external.messaging.Messages.GroupReq
import wotc.mtgo.gre.external.messaging.Messages.GroupingContext
import wotc.mtgo.gre.external.messaging.Messages.OrderingType
import wotc.mtgo.gre.external.messaging.Messages.SearchFromGroupsReq
import wotc.mtgo.gre.external.messaging.Messages.SelectCountersReq

/** Where a complete desired decision came from. */
internal enum class PromptDecisionSource {
    ForgeAi,
    Default,
    CopilotSafeguard,
}

/** Why a Forge-AI-owned prompt family could not produce a desired decision. */
internal enum class PromptUnavailableReason {
    UnsupportedPrompt,
    NoForgeChoice,
    RejectedAttempt,
    ConsultFailed,
}

internal sealed interface PromptDecisionResult {
    /** Whether Forge AI was asked for this prompt, whatever it answered. */
    val forgeAiAttempted: Boolean

    data class Chosen(
        val decision: SimDecision,
        val source: PromptDecisionSource,
        override val forgeAiAttempted: Boolean = false,
        /** Why this answer is weaker than a considered one, carried to the proposal's reason. */
        val note: String? = null,
    ) : PromptDecisionResult

    data class Unavailable(
        val reason: PromptUnavailableReason,
        val detail: String,
        override val forgeAiAttempted: Boolean = false,
    ) : PromptDecisionResult
}

/**
 * Read-only prompt decision seam shared by simclient and Copilot.
 *
 * The advisor chooses a complete desired response. Simclient submits that
 * response as a whole, while Copilot diffs it against the host's committed
 * state and delivers one native response at a time. Host strategy, retry
 * suppression, and response delivery stay outside this class.
 */
internal class PromptDecisionAdvisor(
    private val forgeAi: ForgeAiPolicy,
    /** The opening-hand action the default answer takes next; null passes. */
    private val openingHandDefault: () -> Action? = { null },
) {
    fun decide(
        prompt: GREToClientMessage,
        context: PromptDecisionContext = PromptDecisionContext(),
    ): PromptDecisionResult {
        forgeAi.clearAsked()
        val result =
            try {
                validated(prompt, decideSafely(prompt, context))
            } catch (t: Throwable) {
                unavailable(PromptUnavailableReason.ConsultFailed, "${t::class.simpleName}: ${t.message ?: "no message"}")
            }
        val asked = forgeAi.asked
        return when (result) {
            is PromptDecisionResult.Unavailable -> result.copy(forgeAiAttempted = asked)
            // A choice the policy derived without asking Forge AI is not Forge AI's.
            is PromptDecisionResult.Chosen ->
                result.copy(
                    source = if (asked) result.source else PromptDecisionSource.Default,
                    forgeAiAttempted = asked,
                )
        }
    }

    private fun validated(
        prompt: GREToClientMessage,
        result: PromptDecisionResult,
    ): PromptDecisionResult {
        if (result !is PromptDecisionResult.Chosen || PromptDecisionValidator.isValid(prompt, result.decision)) return result
        val chooser = if (result.source == PromptDecisionSource.ForgeAi) "Forge AI's" else "prompt-derived"
        return unavailable(
            PromptUnavailableReason.NoForgeChoice,
            "$chooser decision did not validate against its legal response domain",
        )
    }

    @Suppress("CyclomaticComplexMethod")
    private fun decideSafely(
        prompt: GREToClientMessage,
        context: PromptDecisionContext,
    ): PromptDecisionResult =
        when (prompt.type) {
            GREMessageType.MulliganReq_aa0d -> defaulted(SimDecision.KeepHand)

            GREMessageType.ActionsAvailableReq_695e ->
                if (prompt.actionsAvailableReq.actionsList.any { it.actionType == ActionType.OpeningHandAction }) {
                    defaulted(openingHandDefault()?.let(SimDecision::PerformAction) ?: SimDecision.PassPriority)
                } else {
                    chooseAar(prompt, context)
                }

            GREMessageType.SelectTargetsReq_695e ->
                forgeAi.chooseSelectTargets(prompt)?.let { forgeChosen(SimDecision.SelectTargets(it)) } ?: unavailable(
                    PromptUnavailableReason.NoForgeChoice,
                    "Forge AI returned no grouped target plan",
                )

            GREMessageType.SelectNreq ->
                // A trigger order has no Forge AI choice to weigh: the game's own order is the default.
                DefaultDecisions.automaticTriggerOrder
                    .takeIf { DefaultDecisions.isTriggerOrder(prompt.selectNReq) }
                    ?.let { defaulted(it) }
                    ?: forgeAi.chooseSelectN(prompt.selectNReq)?.let {
                        val note = "declined: Forge AI chose no card".takeIf { _ -> it.isEmpty() }
                        forgeChosen(SimDecision.SelectN(it)).copy(note = note)
                    }
                    ?: forgeAi.chooseStaticColorSelectN(prompt)?.let { forgeChosen(SimDecision.SelectN(it)) }
                    ?: forgeAi.chooseStaticParitySelectN(prompt)?.let { forgeChosen(SimDecision.SelectN(it)) }
                    ?: DefaultDecisions.staticListFallback(prompt)?.let {
                        PromptDecisionResult.Chosen(
                            SimDecision.SelectN(it),
                            PromptDecisionSource.Default,
                            note = "unconsidered: a fixed value of ${prompt.selectNReq.staticList.name}; no choice was weighed",
                        )
                    }
                    ?: defaultSelectN(prompt)

            GREMessageType.SelectCountersReq_695e -> selectCountersDecision(prompt)

            GREMessageType.CastingTimeOptionsReq_695e ->
                forgeAi.chooseCastingTimeOptions(prompt)?.let(::forgeChosen)
                    ?: defaulted(DefaultDecisions.castingTimeOptions(prompt))

            GREMessageType.OrderReq_695e -> defaulted(DefaultDecisions.order(prompt))

            GREMessageType.SearchReq_695e ->
                defaulted(
                    context.board?.let { board ->
                        chooseBoardAwareSearch(prompt, board)?.let(SimDecision::Search)
                    } ?: DefaultDecisions.search(prompt),
                )

            GREMessageType.SearchFromGroupsReq_695e -> groupedSearchDecision(prompt)

            GREMessageType.SelectReplacementReq_695e -> defaulted(DefaultDecisions.selectReplacement(prompt))

            GREMessageType.NumericInputReq_695e ->
                forgeAi.chooseNumericInput(prompt)?.let { forgeChosen(SimDecision.NumericInput(it)) }
                    ?: defaulted(DefaultDecisions.numericInput(prompt))

            GREMessageType.StringInputReq_695e ->
                cardNameDecision(prompt)

            GREMessageType.DistributionReq_695e ->
                DefaultDecisions.forcedDistribution(prompt)?.let(::defaulted)
                    ?: unavailable(PromptUnavailableReason.UnsupportedPrompt, "distribution is not forced")

            GREMessageType.PayCostsReq_695e -> choosePayCosts(prompt)

            GREMessageType.GroupReq_695e ->
                groupRowsDecision(prompt) ?: defaulted(
                    context.board?.let { board ->
                        chooseBoardAwareGroupAway(prompt, board)?.let { awayIds ->
                            SimDecision.GroupAway(
                                awayInstanceIds = awayIds,
                                allInstanceIds = prompt.groupReq.instanceIdsList,
                                context = prompt.groupReq.context,
                            )
                        }
                    } ?: DefaultDecisions.group(prompt),
                )

            GREMessageType.DeclareAttackersReq_695e ->
                forgeAi.chooseAttackers(prompt.declareAttackersReq)?.let(::forgeChosen)
                    ?: unavailable(
                        PromptUnavailableReason.NoForgeChoice,
                        "Forge AI declared no attackers",
                    )

            GREMessageType.AssignDamageReq_695e -> defaulted(DefaultDecisions.assignDamage(prompt))

            GREMessageType.DeclareBlockersReq_695e ->
                forgeAi
                    .chooseBlockers(prompt)
                    ?.let { blocks ->
                        if (blocks.isEmpty()) return@let forgeChosen(SimDecision.DeclareNoBlockers)
                        CombatDeclarationDiff
                            .qualifiedDesiredBlocks(prompt.declareBlockersReq, blocks)
                            .takeIf { it.isNotEmpty() }
                            ?.let { forgeChosen(SimDecision.DeclareBlockers(it)) }
                    }
                    ?: defaulted(SimDecision.DeclareNoBlockers)

            GREMessageType.OptionalActionMessage_695e ->
                forgeAi.confirmOptionalAction(prompt)?.let { forgeChosen(SimDecision.OptionalAction(it)) }
                    ?: defaulted(DefaultDecisions.optionalAction(accept = !forgeAi.declinesOptionalAction(prompt)))

            else -> unavailable(PromptUnavailableReason.UnsupportedPrompt, "no advisor route for ${prompt.type}")
        }

    private fun defaultSelectN(prompt: GREToClientMessage): PromptDecisionResult.Chosen {
        val decision = DefaultDecisions.selectN(prompt)
        val skipsOffer = decision is SimDecision.SelectN && decision.selectedInstanceIds.isEmpty() && prompt.selectNReq.maxSel > 0
        val note = "unconsidered: nothing selected, as the request allows; no choice was weighed".takeIf { skipsOffer }
        return defaulted(decision).copy(note = note)
    }

    private fun chooseAar(
        prompt: GREToClientMessage,
        context: PromptDecisionContext,
    ): PromptDecisionResult {
        val actions = prompt.actionsAvailableReq.actionsList
        val choice = forgeAi.chooseAarAction(actions, context.isSkippedAction)
        if (choice != null) return forgeChosen(SimDecision.PerformAction(choice.action))

        val actionable = actions.filter(Action::isAdvisorActionable)
        val rejected = actionable.isNotEmpty() && actionable.all(context.isSkippedAction)
        return unavailable(
            if (rejected) PromptUnavailableReason.RejectedAttempt else PromptUnavailableReason.NoForgeChoice,
            if (rejected) {
                "all Forge-AI action candidates were suppressed after an attempted response"
            } else {
                "Forge AI returned no available action"
            },
        )
    }

    private fun choosePayCosts(prompt: GREToClientMessage): PromptDecisionResult {
        if (prompt.isOptionalPayment()) return optionalPaymentDecision(prompt)
        if (prompt.payCostsReq.autoTapActionsReq.autoTapSolutionsCount > 0) {
            return defaulted(SimDecision.AutoTapPayment(0))
        }
        if (prompt.isAttackManaPayment()) {
            return if (prompt.payCostsReq.manaCostList.none { it.count > 0 }) {
                defaulted(SimDecision.PassPriority)
            } else {
                unavailable(PromptUnavailableReason.NoForgeChoice, "No attack payment plan was offered; revise the attack")
            }
        }
        if (isPaidInFull(prompt) || isOwnManaPayment(prompt) && forgeAi.manaPaysRestOf(prompt)) {
            return defaulted(SimDecision.PassPriority)
        }
        if (isOwnManaPayment(prompt)) {
            return forgeAi.choosePermanentPayment(prompt)?.let(::forgeChosen)
                ?: unavailable(PromptUnavailableReason.NoForgeChoice, "Forge AI finds no way to pay for the spell")
        }
        DefaultDecisions.gatherCounters(prompt)?.let { return defaulted(it) }
        if (forgeAi.declinesUnlessCost(prompt)) return forgeChosen(SimDecision.CancelAction)
        return forgeAi.chooseEffectCostPayment(prompt)?.let { forgeChosen(SimDecision.EffectCost(it)) }
            ?: DefaultDecisions.forcedEffectCost(prompt)?.let { defaulted(it) }
            ?: DefaultDecisions
                .firstEffectCost(prompt)
                ?.takeIf { forgeAi.paysTriggerCost(prompt) }
                ?.let {
                    PromptDecisionResult.Chosen(
                        it,
                        PromptDecisionSource.Default,
                        note = "unconsidered: the first offered cards pay the cost; no choice was weighed",
                    )
                }
            ?: unavailable(
                PromptUnavailableReason.NoForgeChoice,
                "Forge AI returned no effect-cost selection",
            )
    }

    /** Forge AI's yes, paid as the request offers, or its no; without its answer the cost is declined, marked. */
    private fun optionalPaymentDecision(prompt: GREToClientMessage): PromptDecisionResult =
        when (forgeAi.paysOptionalCost(prompt)) {
            true ->
                forgeChosen(
                    if (prompt.payCostsReq.autoTapActionsReq.autoTapSolutionsCount > 0) {
                        SimDecision.AutoTapPayment(0)
                    } else {
                        SimDecision.PassPriority
                    },
                )
            false -> forgeChosen(SimDecision.CancelAction)
            null ->
                PromptDecisionResult.Chosen(
                    SimDecision.CancelAction,
                    PromptDecisionSource.Default,
                    note = "unconsidered: the optional payment is declined; no choice was weighed",
                )
        }

    private fun defaulted(decision: SimDecision): PromptDecisionResult.Chosen =
        PromptDecisionResult.Chosen(decision, PromptDecisionSource.Default)

    private fun forgeChosen(decision: SimDecision): PromptDecisionResult.Chosen =
        PromptDecisionResult.Chosen(decision, PromptDecisionSource.ForgeAi)

    private fun unavailable(
        reason: PromptUnavailableReason,
        detail: String,
    ): PromptDecisionResult.Unavailable = PromptDecisionResult.Unavailable(reason, detail)

    /** An answer across groups that leaves offered cards behind picked them by request order, so it is marked. */
    private fun groupedSearchDecision(prompt: GREToClientMessage): PromptDecisionResult.Chosen {
        val decision = DefaultDecisions.groupedSearch(prompt)
        val req = prompt.searchFromGroupsReq
        val leftBehind =
            decision is SimDecision.GroupedSearchAcrossGroups &&
                decision.rows.sumOf { it.itemsFound.size } < req.groupsList.sumOf(DefaultDecisions::groupCapacity)
        return if (leftBehind) {
            PromptDecisionResult.Chosen(
                decision,
                PromptDecisionSource.Default,
                note = "unconsidered: the first offered groups in request order; no choice was weighed",
            )
        } else {
            defaulted(decision)
        }
    }

    /**
     * The London mulligan's bottom cards and a piles split, as rows for each group specification:
     * Forge AI's choice, else a marked legal default. Null for scry and surveil.
     */
    private fun groupRowsDecision(prompt: GREToClientMessage): PromptDecisionResult? {
        val req = prompt.groupReq
        val defaultRows = DefaultDecisions.groupRows(req) ?: return null
        val (forgeRows, note) =
            if (DefaultDecisions.mulliganBottomCount(req) != null) {
                forgeAi.chooseMulliganBottom(prompt)?.let { DefaultDecisions.twoRows(req, it) } to
                    "unconsidered: the last cards of the hand go to the bottom; no choice was weighed"
            } else {
                // Forge AI's pile must name only offered cards; the complement would hide a stray id.
                forgeAi
                    .chooseFirstPile(prompt)
                    ?.takeIf { pile -> pile.all { it in req.instanceIdsList } }
                    ?.let { DefaultDecisions.pileRows(req, it) } to
                    "unconsidered: every card in the first pile; no choice was weighed"
            }
        return forgeRows
            ?.takeIf { PromptDecisionValidator.isValid(prompt, it) }
            ?.let(::forgeChosen)
            ?: PromptDecisionResult.Chosen(defaultRows, PromptDecisionSource.Default, note = note)
    }

    /**
     * Forge AI's name when the effect accepts it, else the first fixed name it accepts, marked. The
     * effect's own check runs first, so a prompt that reports a rejected name gets the same answer
     * as a fresh one. Without the effect a fixed name is a guess, offered only on a fresh prompt.
     */
    private fun cardNameDecision(prompt: GREToClientMessage): PromptDecisionResult {
        fun fixed(
            decision: SimDecision.CardName,
            note: String,
        ) = PromptDecisionResult.Chosen(decision, PromptDecisionSource.Default, note = "unconsidered: a fixed card name; $note")

        val ask =
            forgeAi.cardNameAsk(prompt)
                ?: return DefaultDecisions
                    .cardName(prompt)
                    ?.let { fixed(it, "what the effect accepts could not be read, so it is unchecked") }
                    ?: unavailable(
                        PromptUnavailableReason.RejectedAttempt,
                        "a card name was rejected and what the effect accepts could not be read",
                    )
        return forgeAi.chooseCardName(ask)?.let { forgeChosen(SimDecision.CardName(it)) }
            ?: DefaultDecisions.CARD_NAME_CANDIDATES
                .firstNotNullOfOrNull(ask::accepted)
                ?.let { fixed(SimDecision.CardName(it), "no choice was weighed") }
            ?: unavailable(
                PromptUnavailableReason.NoForgeChoice,
                "Forge AI named no card and the effect accepts no fixed name",
            )
    }

    private fun selectCountersDecision(prompt: GREToClientMessage): PromptDecisionResult {
        val forgePick = forgeAi.chooseSelectCounters(prompt)
        // Forge AI declines; only a request that accepts no counters has a grounded way to decline.
        if (forgePick?.isEmpty() == true && prompt.selectCountersReq.minSel > 0) {
            return unavailable(
                PromptUnavailableReason.NoForgeChoice,
                "Forge AI declines the removal and the request accepts no empty selection",
            )
        }
        // Forge AI's pick is checked too: it is mapped from a counter table the request did not build.
        return forgePick
            ?.let { SimDecision.SelectCounters(it) }
            ?.takeIf { PromptDecisionValidator.isValid(prompt, it) }
            ?.let(::forgeChosen)
            // Without Forge AI's answer, removing counters the seat may decline would weigh neither.
            ?: DefaultDecisions.minimumCounters(prompt)?.takeUnless { prompt.allowCancel !in NO_CANCEL }?.let {
                PromptDecisionResult.Chosen(
                    it,
                    PromptDecisionSource.Default,
                    note = "unconsidered: the fewest counters the request accepts; no choice was weighed",
                )
            }
            ?: unavailable(PromptUnavailableReason.NoForgeChoice, "Forge AI returned no counter selection")
    }

    companion object {
        /** A request with these offers the seat no way to decline it. */
        private val NO_CANCEL = setOf(AllowCancel.None_a526, AllowCancel.No_a526)

        internal fun chooseBoardAwareSearchIds(
            prompt: GREToClientMessage,
            board: PromptDecisionBoard,
        ): List<Int>? = chooseBoardAwareSearch(prompt, board)

        internal fun chooseBoardAwareGroupAwayIds(
            prompt: GREToClientMessage,
            board: PromptDecisionBoard,
        ): List<Int>? = chooseBoardAwareGroupAway(prompt, board)

        private fun chooseBoardAwareSearch(
            prompt: GREToClientMessage,
            board: PromptDecisionBoard,
        ): List<Int>? {
            val req = prompt.searchReq
            val max = if (req.maxFind > 0) req.maxFind else req.minFind
            val count = max.coerceAtLeast(req.minFind).coerceAtLeast(1)
            val soughtIds = req.itemsSoughtList
            if (soughtIds.isEmpty()) return null
            val candidates = soughtIds.mapNotNull { id -> board.objects[id]?.let { SearchCandidate(id, it) } }
            if (candidates.size != soughtIds.size) return null
            val chooserSeat = board.objects[req.sourceId]?.controllerSeatId.takeIf { it != 0 } ?: 1
            val battlefieldLands = board.objects.values.count { it.isBattlefieldLand(chooserSeat) }
            val originalOrder = soughtIds.withIndex().associate { it.value to it.index }
            return candidates
                .sortedWith(
                    compareByDescending<SearchCandidate> { searchPriority(it.objectInfo, battlefieldLands) }
                        .thenBy { originalOrder[it.instanceId] ?: Int.MAX_VALUE },
                ).take(count)
                .map { it.instanceId }
        }

        private fun chooseBoardAwareGroupAway(
            prompt: GREToClientMessage,
            board: PromptDecisionBoard,
        ): List<Int>? {
            val req = prompt.groupReq
            if (req.context != GroupingContext.Scry_a0f6 && req.context != GroupingContext.Surveil) return null
            val ids = req.instanceIdsList
            if (ids.isEmpty()) return null
            val chooserSeat = board.objects[req.sourceId]?.controllerSeatId.takeIf { it != 0 } ?: 1
            val battlefieldLands = board.objects.values.count { it.isBattlefieldLand(chooserSeat) }
            return ids.filter { id ->
                board.objects[id]?.let { searchPriority(it, battlefieldLands) == GROUP_AWAY_PRIORITY } == true
            }
        }

        private data class SearchCandidate(
            val instanceId: Int,
            val objectInfo: GameObjectInfo,
        )

        private fun searchPriority(
            objectInfo: GameObjectInfo,
            battlefieldLands: Int,
        ): Int =
            when {
                CardType.Land_a80b in objectInfo.cardTypesList -> if (battlefieldLands < SEARCH_LAND_FLOOR) 300 else 50
                CardType.Creature in objectInfo.cardTypesList -> 200 + objectInfo.creatureScore()
                else -> 100
            }

        private fun GameObjectInfo.isBattlefieldLand(seat: Int): Boolean =
            zoneId == ZoneIds.BATTLEFIELD && controllerSeatId == seat && CardType.Land_a80b in cardTypesList

        private fun GameObjectInfo.creatureScore(): Int =
            (if (hasPower()) power.value else 0) + (if (hasToughness()) toughness.value else 0)

        private const val SEARCH_LAND_FLOOR = 4
        private const val GROUP_AWAY_PRIORITY = 50
    }
}

internal object PromptDecisionValidator {
    @Suppress("CyclomaticComplexMethod", "LongMethod") // One fail-closed row per desired-decision shape keeps legal domains explicit.
    fun isValid(
        prompt: GREToClientMessage,
        decision: SimDecision,
    ): Boolean =
        when (decision) {
            SimDecision.KeepHand -> prompt.hasMulliganReq()
            is SimDecision.SelectN ->
                prompt.hasSelectNReq() &&
                    if (decision.useArbitrary != OrderingType.None_a754) {
                        // The automatic trigger-order answer: `ids=[0]` is a placeholder, not an offered ID.
                        DefaultDecisions.isTriggerOrder(prompt.selectNReq) &&
                            decision.selectedInstanceIds == listOf(0) &&
                            decision.useArbitrary in AUTOMATIC_TRIGGER_ORDERING
                    } else {
                        run {
                            val req = prompt.selectNReq
                            val max = if (req.maxSel > 0) req.maxSel else req.minSel
                            decision.selectedInstanceIds.size in req.minSel..max &&
                                decision.selectedInstanceIds.distinct().size == decision.selectedInstanceIds.size &&
                                (req.idsList.isEmpty() || decision.selectedInstanceIds.all { it in req.idsList })
                        }
                    }
            is SimDecision.SelectCounters ->
                prompt.hasSelectCountersReq() &&
                    countersAreValid(prompt.selectCountersReq, decision.selections)
            is SimDecision.Order ->
                prompt.hasOrderReq() &&
                    decision.orderedInstanceIds.toSet() == prompt.orderReq.idsList.toSet() &&
                    decision.orderedInstanceIds.size == prompt.orderReq.idsCount
            is SimDecision.Search ->
                prompt.hasSearchReq() &&
                    run {
                        val req = prompt.searchReq
                        val max = if (req.maxFind > 0) req.maxFind else req.minFind
                        decision.itemsFound.size in req.minFind..max &&
                            decision.itemsFound.distinct().size == decision.itemsFound.size &&
                            decision.itemsFound.all { it in req.itemsSoughtList }
                    }
            is SimDecision.GroupedSearch ->
                prompt.hasSearchFromGroupsReq() &&
                    run {
                        val req = prompt.searchFromGroupsReq
                        val max = if (req.maxFind > 0) req.maxFind else req.minFind
                        decision.itemsFound.size in req.minFind..max &&
                            req.groupsList.any { group ->
                                group.groupId == decision.groupId &&
                                    group.maxSelect == decision.maxSelect &&
                                    decision.itemsFound.size <= group.maxSelect &&
                                    decision.itemsFound.distinct().size == decision.itemsFound.size &&
                                    decision.itemsFound.all { it in group.idsList }
                            }
                    }
            is SimDecision.GroupedSearchAcrossGroups ->
                prompt.hasSearchFromGroupsReq() && acrossGroupsIsValid(prompt.searchFromGroupsReq, decision.rows)
            SimDecision.GroupedSearchFindNothing ->
                prompt.hasSearchFromGroupsReq() && DefaultDecisions.findsNothing(prompt.searchFromGroupsReq)
            is SimDecision.SelectReplacement ->
                prompt.hasSelectReplacementReq() && decision.replacement in prompt.selectReplacementReq.replacementsList
            is SimDecision.Distribution ->
                prompt.hasDistributionReq() && DefaultDecisions.forcedDistribution(prompt) == decision
            is SimDecision.GatherCounters ->
                prompt.hasPayCostsReq() && DefaultDecisions.gatherCounters(prompt) == decision
            is SimDecision.AutoTapPayment ->
                prompt.hasPayCostsReq() &&
                    decision.solutionIndex in 0 until prompt.payCostsReq.autoTapActionsReq.autoTapSolutionsCount
            is SimDecision.GroupTop ->
                prompt.hasGroupReq() &&
                    decision.instanceIds == prompt.groupReq.instanceIdsList &&
                    groupBoundsAreValid(prompt, awayCount = 0)
            is SimDecision.GroupRows -> prompt.hasGroupReq() && groupRowsAreValid(prompt.groupReq, decision)
            is SimDecision.GroupAway ->
                prompt.hasGroupReq() &&
                    decision.allInstanceIds.toSet() == prompt.groupReq.instanceIdsList.toSet() &&
                    decision.allInstanceIds.size == prompt.groupReq.instanceIdsCount &&
                    decision.awayInstanceIds.distinct().size == decision.awayInstanceIds.size &&
                    decision.awayInstanceIds.all { it in decision.allInstanceIds } &&
                    decision.context == prompt.groupReq.context &&
                    groupBoundsAreValid(prompt, decision.awayInstanceIds.size)
            is SimDecision.OptionalCost ->
                prompt.hasCastingTimeOptionsReq() &&
                    prompt.castingTimeOptionsReq.castingTimeOptionReqList.any {
                        // A decline answers `Done` by type, whatever id the row carries.
                        it.castingTimeOptionType == decision.type && (decision.ctoId == 0 || it.ctoId == decision.ctoId)
                    }
            is SimDecision.AlternateCost ->
                prompt.hasCastingTimeOptionsReq() &&
                    prompt.castingTimeOptionsReq.castingTimeOptionReqList.any { option ->
                        option.ctoId == decision.ctoId &&
                            option.hasSelectNReq() &&
                            decision.optionIndex in option.selectNReq.idsList
                    }
            is SimDecision.ModalChoice ->
                prompt.hasCastingTimeOptionsReq() &&
                    run {
                        val option =
                            prompt.castingTimeOptionsReq.castingTimeOptionReqList.singleOrNull { it.ctoId == decision.ctoId }
                                ?: return@run false
                        val req = option.modalReq
                        val max = if (req.maxSel > 0) req.maxSel else req.minSel
                        val selected = decision.selectedGrpIds
                        val weights = req.modalOptionsList.associate { it.grpId to it.weight }
                        // A weighted request bounds the chosen modes' summed weights by maxSel.
                        selected.size in req.minSel..max &&
                            (!req.isWeighted || selected.sumOf { weights[it] ?: 0 } <= max) &&
                            (req.repeatedSelectAllowed || selected.distinct().size == selected.size) &&
                            selected.all { it in weights }
                    }
            is SimDecision.ManaTypeChoices ->
                prompt.hasCastingTimeOptionsReq() &&
                    run {
                        val options =
                            prompt.castingTimeOptionsReq.castingTimeOptionReqList.filter { it.hasSelectManaTypeReq() }
                        decision.choicesByCtoId.map { it.first }.toSet() == options.map { it.ctoId }.toSet() &&
                            decision.choicesByCtoId.distinctBy { it.first }.size == decision.choicesByCtoId.size &&
                            decision.choicesByCtoId.all { (ctoId, color) ->
                                options.any { option -> option.ctoId == ctoId && color in option.selectManaTypeReq.manaColorsList }
                            }
                    }
            is SimDecision.NumericInput ->
                prompt.hasNumericInputReq() && decision.value in prompt.numericInputReq.minValue..prompt.numericInputReq.maxValue
            is SimDecision.CardName -> prompt.hasStringInputReq() && decision.name.isNotBlank()
            is SimDecision.AssignDamage ->
                prompt.hasAssignDamageReq() && decision == DefaultDecisions.assignDamage(prompt)
            is SimDecision.OptionalAction -> prompt.hasOptionalActionMessage()
            SimDecision.DeclareNoBlockers ->
                prompt.hasDeclareBlockersReq() && !prompt.declareBlockersReq.hasRequirements
            is SimDecision.DeclareBlockers ->
                prompt.hasDeclareBlockersReq() &&
                    decision.assignments.isNotEmpty() &&
                    decision.assignments.all { (blocker, attacker) ->
                        prompt.declareBlockersReq.blockersList.any { row ->
                            row.blockerInstanceId == blocker &&
                                (attacker in row.attackerInstanceIdsList || attacker in row.selectedAttackerInstanceIdsList)
                        }
                    }
            SimDecision.SubmitBlockers ->
                prompt.hasDeclareBlockersReq() &&
                    run {
                        val req = prompt.declareBlockersReq
                        // A requirement no row names cannot be checked from the request.
                        val named = req.blockersList.any { it.mustBlock }
                        !(req.hasRequirements && !named) &&
                            CombatDeclarationDiff.requiredBlocks(req).isEmpty() &&
                            !CombatDeclarationDiff.warnsOfRefusal(req)
                    }
            is SimDecision.EffectCost ->
                prompt.hasPayCostsReq() &&
                    prompt.payCostsReq.hasEffectCostReq() &&
                    run {
                        val selection = prompt.payCostsReq.effectCostReq.costSelection
                        // Only a total-power cost has no upper bound; its minimum counts power, not cards.
                        val totalPower = selection.maxSel == Int.MAX_VALUE && selection.weightsCount == selection.idsCount
                        effectCostSelectionIds(decision.selectedInstanceIds, selection, totalPower) != null &&
                            (
                                selection.weightsCount == 0 ||
                                    selection.weightsCount == selection.idsCount &&
                                    decision.selectedInstanceIds.sumOf { id ->
                                        selection.getWeights(selection.idsList.indexOf(id))
                                    } in selection.minWeight..selection.maxWeight
                            )
                    }
            SimDecision.PassPriority ->
                prompt.hasActionsAvailableReq() &&
                    prompt.actionsAvailableReq.actionsList.any { it.actionType == ActionType.Pass } ||
                    prompt.isManaPayment()
            is SimDecision.DeclareAttackers ->
                prompt.hasDeclareAttackersReq() &&
                    // Attacking with nothing is an answer unless the prompt names a required attacker.
                    (
                        decision.attackerInstanceIds.isNotEmpty() ||
                            CombatDeclarationDiff.requiredAttackers(prompt.declareAttackersReq).isEmpty()
                    ) &&
                    decision.attackerInstanceIds.distinct().size == decision.attackerInstanceIds.size &&
                    decision.attackerInstanceIds.containsAll(decision.recipients.keys) &&
                    decision.attackerInstanceIds.all { id ->
                        prompt.declareAttackersReq.offeredRecipients(id).any { offered ->
                            decision.recipients[id]?.let { it == offered } ?: (offered.type == DamageRecType.Player_a0e5)
                        }
                    }
            SimDecision.SubmitAttackers ->
                prompt.hasDeclareAttackersReq() &&
                    run {
                        val req = prompt.declareAttackersReq
                        val required = CombatDeclarationDiff.requiredAttackers(req)
                        req.canSubmitAttackers &&
                            !(req.hasRequirements && required.isEmpty()) &&
                            CombatDeclarationDiff.committedAttackers(req).containsAll(required)
                    }
            is SimDecision.PerformAction ->
                prompt.hasActionsAvailableReq() &&
                    decision.action in prompt.actionsAvailableReq.actionsList ||
                    prompt.isManaPayment() &&
                    decision.action in prompt.payCostsReq.paymentActions.actionsList
            SimDecision.CancelAction ->
                prompt.isOptionalPayment() ||
                    prompt.isAttackManaPayment() ||
                    prompt.hasPayCostsReq() &&
                    prompt.payCostsReq.hasEffectCostReq()
            is SimDecision.SelectTargets ->
                prompt.hasSelectTargetsReq() && TargetSelectionDiff.isValid(prompt.selectTargetsReq, decision.targetGroups)
            is SimDecision.CastingTimeX ->
                prompt.hasCastingTimeOptionsReq() &&
                    prompt.castingTimeOptionsReq.castingTimeOptionReqList.any { option ->
                        option.ctoId == decision.ctoId &&
                            option.hasNumericInputReq() &&
                            decision.value in option.numericInputReq.minValue..option.numericInputReq.maxValue
                    }
            // Steps and host answers the advisor never returns.
            is SimDecision.UnselectTargets,
            SimDecision.SubmitTargets,
            SimDecision.DeclareAllAttackers,
            is SimDecision.UndeclareBlocker,
            -> false
        }

    /**
     * Each selection names an offered object and counter type once, taking at least one and at
     * most the offered count, and the total lies within the request's bounds.
     */
    private fun countersAreValid(
        req: SelectCountersReq,
        selections: List<CounterPair>,
    ): Boolean {
        val max = if (req.maxSel > 0) req.maxSel else req.minSel
        // Counter numbers outside the enum all read as UNRECOGNIZED, so compare the numbers.
        val keys = selections.map { it.instanceId to it.counterTypeValue }
        return (selections.isNotEmpty() || req.minSel == 0) &&
            keys.distinct().size == keys.size &&
            selections.sumOf { it.count } in req.minSel..max &&
            selections.all { selected ->
                req.counterPairsList.any { offered ->
                    offered.instanceId == selected.instanceId &&
                        offered.counterTypeValue == selected.counterTypeValue &&
                        selected.count in 1..offered.count
                }
            }
    }

    /**
     * Rows from several groups answer only a request no single group can satisfy. Each row names
     * an offered group once, echoes its `maxSelect` and stays within it. The total reaches
     * `minFind`, may fall short under `AllowFailToFind_Any`, and under `AllowFailToFind_Zero`
     * falls short only by naming every offered card.
     */
    private fun acrossGroupsIsValid(
        req: SearchFromGroupsReq,
        rows: List<SimDecision.GroupedSearch>,
    ): Boolean {
        if (!DefaultDecisions.noGroupSuppliesMinFind(req) || rows.isEmpty()) return false
        val found = rows.flatMap { it.itemsFound }
        val offered = req.groupsList.sumOf(DefaultDecisions::groupCapacity)
        val max = if (req.maxFind > 0) req.maxFind else req.minFind
        val enough =
            found.size >= req.minFind ||
                req.allowFailToFind == AllowFailToFind.Any ||
                (req.allowFailToFind == AllowFailToFind.Zero && found.size == offered)
        return enough &&
            found.size <= max &&
            found.distinct().size == found.size &&
            rows.map { it.groupId }.distinct().size == rows.size &&
            rows.all { row ->
                row.itemsFound.isNotEmpty() &&
                    req.groupsList.any { group ->
                        group.groupId == row.groupId &&
                            group.maxSelect == row.maxSelect &&
                            row.itemsFound.size <= group.maxSelect &&
                            row.itemsFound.all { it in group.idsList }
                    }
            }
    }

    /**
     * One row per specification carrying its labels, the request's group type, every card in
     * exactly one row, and each row's size within its specification's bounds.
     */
    private fun groupRowsAreValid(
        req: GroupReq,
        decision: SimDecision.GroupRows,
    ): Boolean {
        val named = decision.rows.flatMap { it.instanceIds }
        return decision.groupType == req.groupType &&
            decision.rows.size == req.groupSpecsCount &&
            decision.choiceRow in decision.rows.indices &&
            named.size == req.instanceIdsCount &&
            named.toSet() == req.instanceIdsList.toSet() &&
            decision.rows.zip(req.groupSpecsList).all { (row, spec) ->
                row.zoneType == spec.zoneType &&
                    row.subZoneType == spec.subZoneType &&
                    row.instanceIds.size in spec.lowerBound..spec.upperBound
            }
    }

    private fun groupBoundsAreValid(
        prompt: GREToClientMessage,
        awayCount: Int,
    ): Boolean {
        val req = prompt.groupReq
        if (req.groupSpecsCount == 0) return false
        val keepCount = req.instanceIdsCount - awayCount
        return req.groupSpecsList.all { spec ->
            val count =
                when {
                    spec.subZoneType == wotc.mtgo.gre.external.messaging.Messages.SubZoneType.Top -> keepCount
                    spec.subZoneType == wotc.mtgo.gre.external.messaging.Messages.SubZoneType.Bottom -> awayCount
                    spec.zoneType == wotc.mtgo.gre.external.messaging.Messages.ZoneType.Graveyard -> awayCount
                    else -> return false
                }
            count in spec.lowerBound..spec.upperBound
        }
    }
}

internal data class PromptDecisionContext(
    val isSkippedAction: (Action) -> Boolean = { false },
    val board: PromptDecisionBoard? = null,
)

internal data class PromptDecisionBoard(
    val objects: Map<Int, GameObjectInfo>,
)

private fun Action.isAdvisorActionable(): Boolean =
    actionType.isCopilotCastOffer() ||
        actionType == wotc.mtgo.gre.external.messaging.Messages.ActionType.Play_add3 ||
        actionType == wotc.mtgo.gre.external.messaging.Messages.ActionType.Activate_add3

/**
 * The payment of mana for the player's own spell or ability. Its `Pass` means Done: Forge pays the rest with mana.
 * The advisor proposes it when the cost is paid in full ([isPaidInFull]), when the open payment says mana pays the
 * rest ([ForgeAiPolicy.manaPaysRestOf]), and on a rebuilt board when Forge AI taps no permanent and mana pays
 * ([ForgeAiPolicy.choosePermanentPayment]). An optional payment (`allowCancel=Continue`) is a choice, not covered here.
 */
private fun isOwnManaPayment(prompt: GREToClientMessage): Boolean = prompt.isManaPayment() && !prompt.isOptionalPayment()

/** A payment whose cost the chosen permanents already paid: only Done is left to answer. */
private fun isPaidInFull(prompt: GREToClientMessage): Boolean =
    isOwnManaPayment(prompt) && prompt.payCostsReq.hasPaymentSelection() && prompt.payCostsReq.manaCostCount == 0

/** A `PayCostsReq` for mana, rather than for cards or counters. */
internal fun GREToClientMessage.isManaPayment(): Boolean = hasPayCostsReq() && !payCostsReq.hasEffectCostReq()

/** A mana payment the player may decline while an effect resolves, rather than one for their own spell or ability. */
internal fun GREToClientMessage.isOptionalPayment(): Boolean = isManaPayment() && allowCancel == AllowCancel.Continue

internal fun GREToClientMessage.isAttackManaPayment(): Boolean =
    isManaPayment() &&
        allowCancel == AllowCancel.Abort &&
        payCostsReq.manaCostList.any { it.objectId != 0 && it.objectId in systemSeatIdsList }
