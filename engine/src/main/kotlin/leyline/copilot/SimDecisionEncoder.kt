package leyline.copilot

import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AssignDamageResp
import wotc.mtgo.gre.external.messaging.Messages.Attacker
import wotc.mtgo.gre.external.messaging.Messages.AutoPassPriority
import wotc.mtgo.gre.external.messaging.Messages.Blocker
import wotc.mtgo.gre.external.messaging.Messages.CancelActionReq
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionResp
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionType
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionsResp
import wotc.mtgo.gre.external.messaging.Messages.ChooseModalResp
import wotc.mtgo.gre.external.messaging.Messages.ClientMessageType
import wotc.mtgo.gre.external.messaging.Messages.ClientToGREMessage
import wotc.mtgo.gre.external.messaging.Messages.DamageAssigner
import wotc.mtgo.gre.external.messaging.Messages.DamageAssignment
import wotc.mtgo.gre.external.messaging.Messages.DamageRecType
import wotc.mtgo.gre.external.messaging.Messages.DamageRecipient
import wotc.mtgo.gre.external.messaging.Messages.DeclareAttackersResp
import wotc.mtgo.gre.external.messaging.Messages.DeclareBlockersResp
import wotc.mtgo.gre.external.messaging.Messages.Distribution
import wotc.mtgo.gre.external.messaging.Messages.DistributionResp
import wotc.mtgo.gre.external.messaging.Messages.EffectCostResp
import wotc.mtgo.gre.external.messaging.Messages.EffectCostType
import wotc.mtgo.gre.external.messaging.Messages.GatherResp
import wotc.mtgo.gre.external.messaging.Messages.Gathering
import wotc.mtgo.gre.external.messaging.Messages.Group
import wotc.mtgo.gre.external.messaging.Messages.GroupResp
import wotc.mtgo.gre.external.messaging.Messages.GroupType
import wotc.mtgo.gre.external.messaging.Messages.GroupingContext
import wotc.mtgo.gre.external.messaging.Messages.MulliganOption
import wotc.mtgo.gre.external.messaging.Messages.MulliganResp
import wotc.mtgo.gre.external.messaging.Messages.NumericInputResp
import wotc.mtgo.gre.external.messaging.Messages.OptionResponse
import wotc.mtgo.gre.external.messaging.Messages.OptionalResp
import wotc.mtgo.gre.external.messaging.Messages.OrderResp
import wotc.mtgo.gre.external.messaging.Messages.OrderingType
import wotc.mtgo.gre.external.messaging.Messages.PerformActionResp
import wotc.mtgo.gre.external.messaging.Messages.PerformAutoTapActionsResp
import wotc.mtgo.gre.external.messaging.Messages.SearchFromGroupsResp
import wotc.mtgo.gre.external.messaging.Messages.SearchResp
import wotc.mtgo.gre.external.messaging.Messages.SelectAction
import wotc.mtgo.gre.external.messaging.Messages.SelectCountersResp
import wotc.mtgo.gre.external.messaging.Messages.SelectManaTypeResp
import wotc.mtgo.gre.external.messaging.Messages.SelectNResp
import wotc.mtgo.gre.external.messaging.Messages.SelectReplacementResp
import wotc.mtgo.gre.external.messaging.Messages.SelectTargetsResp
import wotc.mtgo.gre.external.messaging.Messages.StringInputResp
import wotc.mtgo.gre.external.messaging.Messages.SubZoneType
import wotc.mtgo.gre.external.messaging.Messages.Target
import wotc.mtgo.gre.external.messaging.Messages.TargetSelection
import wotc.mtgo.gre.external.messaging.Messages.ZoneType

/** What a response takes from its host: the answering [seat], and the prompt's game state and message. */
internal data class ResponseEnvelope(
    val seat: Int,
    val gsId: Int = 0,
    val respId: Int = 0,
    /** Whom an attack without a recipient of its own attacks; null when there is no such player. */
    val opponentSeat: Int? = null,
)

/**
 * The one encoding of a [SimDecision] as native responses, in delivery order. The copilot
 * proposal and simclient both send these messages. How they are delivered is each host's own.
 *
 * The `when` has no `else`: a new decision type does not compile without an encoding.
 */
internal object SimDecisionEncoder {
    /** One message per decision, except a target plan, which takes one per target group. */
    @Suppress("CyclomaticComplexMethod", "LongMethod") // One row per decision type.
    fun encode(
        decision: SimDecision,
        envelope: ResponseEnvelope,
    ): List<ClientToGREMessage> {
        fun one(
            type: ClientMessageType,
            configure: ClientToGREMessage.Builder.() -> Unit = {},
        ) = listOf(message(type, envelope, configure))

        fun castingTimeOption(
            ctoId: Int,
            type: CastingTimeOptionType,
            configure: CastingTimeOptionResp.Builder.() -> Unit = {},
        ) = one(ClientMessageType.CastingTimeOptionsResp_097b) {
            setCastingTimeOptionsResp(
                CastingTimeOptionsResp.newBuilder().setCastingTimeOptionResp(castingTimeOptionResp(ctoId, type).apply(configure)),
            )
        }

        fun groups(resp: GroupResp) = one(ClientMessageType.GroupResp_097b) { setGroupResp(resp) }

        fun searchedGroups(rows: List<SimDecision.GroupedSearch>) =
            one(ClientMessageType.SearchFromGroupsResp_097b) { setSearchFromGroupsResp(searchFromGroupsResp(rows)) }

        return when (decision) {
            is SimDecision.PerformAction ->
                one(ClientMessageType.PerformActionResp_097b) {
                    setPerformActionResp(performActionResp(decision.action, decision.holdPriority))
                }
            SimDecision.PassPriority ->
                one(ClientMessageType.PerformActionResp_097b) {
                    setPerformActionResp(performActionResp(Action.newBuilder().setActionType(ActionType.Pass).build()))
                }
            is SimDecision.SelectTargets -> targetMessages(decision.targetGroups, SelectAction.Select_a1ad, envelope)
            is SimDecision.UnselectTargets -> targetMessages(decision.targetGroups, SelectAction.Unselect, envelope)
            SimDecision.SubmitTargets -> one(ClientMessageType.SubmitTargetsReq)
            is SimDecision.SelectN ->
                one(ClientMessageType.SelectNresp) {
                    setSelectNResp(SelectNResp.newBuilder().addAllIds(decision.selectedInstanceIds).setUseArbitrary(decision.useArbitrary))
                }
            is SimDecision.SelectCounters ->
                one(ClientMessageType.SelectCountersResp_097b) {
                    setSelectCountersResp(SelectCountersResp.newBuilder().addAllSelections(decision.selections))
                }
            is SimDecision.EffectCost ->
                one(ClientMessageType.EffectCostResp_097b) {
                    setEffectCostResp(
                        EffectCostResp
                            .newBuilder()
                            .setEffectCostType(EffectCostType.Select_a59c)
                            .setCostSelection(SelectNResp.newBuilder().addAllIds(decision.selectedInstanceIds)),
                    )
                }
            is SimDecision.GatherCounters ->
                one(ClientMessageType.EffectCostResp_097b) {
                    setEffectCostResp(
                        EffectCostResp
                            .newBuilder()
                            .setEffectCostType(EffectCostType.GatherCounters)
                            .setGatherResp(
                                GatherResp.newBuilder().addAllGatherings(
                                    decision.amountsByInstanceId.map { (id, amount) ->
                                        Gathering
                                            .newBuilder()
                                            .setInstanceId(id)
                                            .setAmount(amount)
                                            .build()
                                    },
                                ),
                            ),
                    )
                }
            is SimDecision.AutoTapPayment ->
                one(ClientMessageType.PerformAutoTapActionsResp_097b) {
                    setPerformAutoTapActionsResp(PerformAutoTapActionsResp.newBuilder().setIndex(decision.solutionIndex))
                }
            SimDecision.KeepHand ->
                one(ClientMessageType.MulliganResp_097b) {
                    setMulliganResp(MulliganResp.newBuilder().setDecision(MulliganOption.AcceptHand))
                }
            is SimDecision.ModalChoice ->
                castingTimeOption(decision.ctoId, CastingTimeOptionType.Modal_a7b4) {
                    setChooseModalResp(ChooseModalResp.newBuilder().addAllGrpIds(decision.selectedGrpIds))
                }
            is SimDecision.ManaTypeChoices ->
                one(ClientMessageType.CastingTimeOptionsResp_097b) { setCastingTimeOptionsResp(manaTypesResp(decision)) }
            is SimDecision.OptionalCost ->
                castingTimeOption(decision.ctoId, if (decision.ctoId == 0) CastingTimeOptionType.Done else decision.type)
            is SimDecision.CastingTimeX ->
                castingTimeOption(decision.ctoId, CastingTimeOptionType.ChooseX_a7b4) {
                    setNumericInputResp(NumericInputResp.newBuilder().setNumericInputValue(decision.value))
                }
            is SimDecision.AlternateCost ->
                castingTimeOption(decision.ctoId, CastingTimeOptionType.ChooseOrCost) {
                    setSelectNResp(SelectNResp.newBuilder().addIds(decision.optionIndex))
                }
            is SimDecision.NumericInput ->
                one(ClientMessageType.NumericInputResp_097b) {
                    setNumericInputResp(NumericInputResp.newBuilder().setNumericInputValue(decision.value))
                }
            is SimDecision.CardName ->
                one(ClientMessageType.StringInputResp_097b) {
                    setStringInputResp(StringInputResp.newBuilder().setInputValue(decision.name))
                }
            is SimDecision.OptionalAction ->
                one(ClientMessageType.OptionalActionResp) {
                    setOptionalResp(
                        OptionalResp.newBuilder().setResponse(if (decision.accept) OptionResponse.AllowYes else OptionResponse.CancelNo),
                    )
                }
            is SimDecision.DeclareAttackers ->
                one(ClientMessageType.DeclareAttackersResp_097b) { setDeclareAttackersResp(attackersResp(decision, envelope)) }
            SimDecision.DeclareAllAttackers ->
                one(ClientMessageType.DeclareAttackersResp_097b) {
                    setDeclareAttackersResp(
                        DeclareAttackersResp
                            .newBuilder()
                            .setAutoDeclare(true)
                            .setAutoDeclareDamageRecipient(defaultRecipient(envelope)),
                    )
                }
            is SimDecision.DeclareBlockers ->
                one(ClientMessageType.DeclareBlockersResp_097b) {
                    setDeclareBlockersResp(
                        DeclareBlockersResp.newBuilder().apply {
                            decision.assignments.forEach { (blocker, attacker) ->
                                addSelectedBlockers(
                                    Blocker.newBuilder().setBlockerInstanceId(blocker).addSelectedAttackerInstanceIds(attacker),
                                )
                            }
                        },
                    )
                }
            is SimDecision.UndeclareBlocker ->
                one(ClientMessageType.DeclareBlockersResp_097b) {
                    setDeclareBlockersResp(
                        DeclareBlockersResp
                            .newBuilder()
                            .addSelectedBlockers(Blocker.newBuilder().setBlockerInstanceId(decision.blockerInstanceId)),
                    )
                }
            SimDecision.SubmitAttackers -> one(ClientMessageType.SubmitAttackersReq)
            SimDecision.DeclareNoBlockers, SimDecision.SubmitBlockers -> one(ClientMessageType.SubmitBlockersReq)
            is SimDecision.GroupTop -> groups(topAndAwayResp(decision.instanceIds, emptyList(), surveil = false))
            is SimDecision.GroupAway ->
                groups(
                    topAndAwayResp(
                        keepIds = decision.allInstanceIds - decision.awayInstanceIds.toSet(),
                        awayIds = decision.awayInstanceIds,
                        surveil = decision.context == GroupingContext.Surveil,
                    ),
                )
            is SimDecision.GroupRows -> groups(groupRowsResp(decision))
            is SimDecision.AssignDamage ->
                one(ClientMessageType.AssignDamageResp_097b) { setAssignDamageResp(assignDamageResp(decision)) }
            is SimDecision.Order ->
                one(ClientMessageType.OrderResp_097b) {
                    setOrderResp(OrderResp.newBuilder().addAllIds(decision.orderedInstanceIds).setOrdering(OrderingType.OrderAsIndicated))
                }
            is SimDecision.Distribution ->
                one(ClientMessageType.DistributionResp_097b) {
                    setDistributionResp(
                        DistributionResp.newBuilder().apply {
                            decision.amountsByInstanceId.forEach { (instanceId, amount) ->
                                addDistributions(Distribution.newBuilder().setInstanceId(instanceId).setAmount(amount))
                            }
                        },
                    )
                }
            is SimDecision.Search ->
                one(ClientMessageType.SearchResp_097b) { setSearchResp(SearchResp.newBuilder().addAllItemsFound(decision.itemsFound)) }
            is SimDecision.GroupedSearch -> searchedGroups(listOf(decision))
            is SimDecision.GroupedSearchAcrossGroups -> searchedGroups(decision.rows)
            SimDecision.GroupedSearchFindNothing -> searchedGroups(emptyList())
            is SimDecision.SelectReplacement ->
                one(ClientMessageType.SelectReplacementResp_097b) {
                    setSelectReplacementResp(SelectReplacementResp.newBuilder().setReplacement(decision.replacement))
                }
            SimDecision.CancelAction -> listOf(cancelMessage(envelope.gsId))
        }
    }

    fun message(
        type: ClientMessageType,
        envelope: ResponseEnvelope,
        configure: ClientToGREMessage.Builder.() -> Unit = {},
    ): ClientToGREMessage =
        ClientToGREMessage
            .newBuilder()
            .setType(type)
            .setGameStateId(envelope.gsId)
            .setRespId(envelope.respId)
            .setSystemSeatId(envelope.seat)
            .apply(configure)
            .build()

    private fun targetMessages(
        targetGroups: TargetGroupSelections,
        action: SelectAction,
        envelope: ResponseEnvelope,
    ): List<ClientToGREMessage> =
        targetGroups.map { (targetIdx, instanceIds) ->
            message(ClientMessageType.SelectTargetsResp_097b, envelope) {
                setSelectTargetsResp(
                    SelectTargetsResp.newBuilder().setTarget(
                        TargetSelection.newBuilder().setTargetIdx(targetIdx).addAllTargets(
                            instanceIds.map {
                                Target
                                    .newBuilder()
                                    .setTargetInstanceId(it)
                                    .setLegalAction(action)
                                    .build()
                            },
                        ),
                    ),
                )
            }
        }

    /** One [action]; [holdPriority] keeps priority after it (protocol: Priority.action-hold). */
    private fun performActionResp(
        action: Action,
        holdPriority: Boolean = false,
    ): PerformActionResp.Builder =
        PerformActionResp.newBuilder().addActions(action).apply {
            if (holdPriority) autoPassPriority = AutoPassPriority.No_a099
        }

    private fun castingTimeOptionResp(
        ctoId: Int,
        type: CastingTimeOptionType,
    ): CastingTimeOptionResp.Builder = CastingTimeOptionResp.newBuilder().setCtoId(ctoId).setCastingTimeOptionType(type)

    private fun manaTypesResp(decision: SimDecision.ManaTypeChoices): CastingTimeOptionsResp.Builder =
        CastingTimeOptionsResp.newBuilder().apply {
            decision.choicesByCtoId.forEach { (ctoId, color) ->
                addCastingTimeOptionResps(
                    castingTimeOptionResp(ctoId, CastingTimeOptionType.ManaType)
                        .setSelectManaTypeResp(SelectManaTypeResp.newBuilder().setManaColor(color)),
                )
            }
        }

    /**
     * A cancel names the game state only. Arena answers a `CancelActionReq` that carries a
     * `respId` with `IllegalRequest` and sends the request again (protocol: PayCostsReq).
     */
    private fun cancelMessage(gsId: Int): ClientToGREMessage =
        ClientToGREMessage
            .newBuilder()
            .setType(ClientMessageType.CancelActionReq_097b)
            .setGameStateId(gsId)
            .setCancelActionReq(CancelActionReq.getDefaultInstance())
            .build()

    private fun group(
        ids: List<Int>,
        zone: ZoneType,
        subZone: SubZoneType,
    ): Group.Builder =
        Group
            .newBuilder()
            .addAllIds(ids)
            .setZoneType(zone)
            .setSubZoneType(subZone)

    private fun topAndAwayResp(
        keepIds: List<Int>,
        awayIds: List<Int>,
        surveil: Boolean,
    ): GroupResp =
        GroupResp
            .newBuilder()
            .addGroups(group(keepIds, ZoneType.Library, SubZoneType.Top))
            .addGroups(
                if (surveil) {
                    group(awayIds, ZoneType.Graveyard, SubZoneType.None_a455)
                } else {
                    group(awayIds, ZoneType.Library, SubZoneType.Bottom)
                },
            ).setGroupType(GroupType.Ordered)
            .build()

    /** One row per group specification, in order; an empty row carries its labels and no ids. */
    private fun groupRowsResp(decision: SimDecision.GroupRows): GroupResp =
        GroupResp
            .newBuilder()
            .apply {
                decision.rows.forEach { row -> addGroups(group(row.instanceIds, row.zoneType, row.subZoneType)) }
            }.setGroupType(decision.groupType)
            .build()

    /** One group row per searched group naming the cards found there; no rows is finding nothing. */
    private fun searchFromGroupsResp(rows: List<SimDecision.GroupedSearch>): SearchFromGroupsResp.Builder =
        SearchFromGroupsResp.newBuilder().apply {
            rows.forEach {
                addGroups(
                    Group
                        .newBuilder()
                        .setGroupId(it.groupId)
                        .setMaxSelect(it.maxSelect)
                        .addAllIds(it.itemsFound),
                )
            }
        }

    private fun assignDamageResp(decision: SimDecision.AssignDamage): AssignDamageResp.Builder =
        AssignDamageResp.newBuilder().apply {
            decision.assigners.forEach { assigner ->
                addAssigners(
                    DamageAssigner
                        .newBuilder()
                        .setInstanceId(assigner.instanceId)
                        .setTotalDamage(assigner.totalDamage)
                        .apply {
                            assigner.assignments.forEach { assignment ->
                                addAssignments(
                                    DamageAssignment
                                        .newBuilder()
                                        .setInstanceId(assignment.instanceId)
                                        .setMinDamage(assignment.minDamage)
                                        .setMaxDamage(assignment.maxDamage)
                                        .setAssignedDamage(assignment.assignedDamage),
                                )
                            }
                        },
                )
            }
        }

    private fun defaultRecipient(envelope: ResponseEnvelope): DamageRecipient =
        DamageRecipient
            .newBuilder()
            .setType(DamageRecType.Player_a0e5)
            .setPlayerSystemSeatId(checkNotNull(envelope.opponentSeat) { "An attack must name whom it attacks" })
            .build()

    private fun attackersResp(
        decision: SimDecision.DeclareAttackers,
        envelope: ResponseEnvelope,
    ): DeclareAttackersResp =
        DeclareAttackersResp
            .newBuilder()
            .apply {
                decision.attackerInstanceIds.forEach { attackerId ->
                    addSelectedAttackers(
                        Attacker
                            .newBuilder()
                            .setAttackerInstanceId(attackerId)
                            .setSelectedDamageRecipient(decision.recipients[attackerId] ?: defaultRecipient(envelope)),
                    )
                }
            }.build()
}
