package leyline.copilot

import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.ChooseStartingPlayerResp
import wotc.mtgo.gre.external.messaging.Messages.ClientMessageType
import wotc.mtgo.gre.external.messaging.Messages.ClientToGREMessage
import wotc.mtgo.gre.external.messaging.Messages.Distribution
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.TeamType
import java.util.Locale

/** Resolves an instance id to a display-ready [EntityRef]. Bridge-backed live; faked in tests. */
internal fun interface EntityResolver {
    fun resolve(instanceId: Int): EntityRef
}

/**
 * Realizes one [SimDecision] into the Copilot proposal: readable fields here, native
 * responses from [SimDecisionEncoder]. A refused decision is explicitly
 * unrealizable and never carries deliverable bytes.
 */
internal object CopilotProposalRealizer {
    fun unrealizable(
        promptType: GREMessageType,
        seat: Int,
        reason: String,
    ): CopilotProposal =
        CopilotProposal(
            intent = "unrealizable",
            promptType = promptType.name,
            seat = seat,
            reason = reason,
        )

    fun chooseStartingPlayer(
        promptType: GREMessageType,
        seat: Int,
        gsId: Int = 0,
        respId: Int = 0,
    ): CopilotProposal =
        withResponses(
            CopilotProposal(intent = "choose_starting_player", promptType = promptType.name, seat = seat),
            listOf(
                SimDecisionEncoder.message(ClientMessageType.ChooseStartingPlayerResp_097b, ResponseEnvelope(seat, gsId, respId)) {
                    setChooseStartingPlayerResp(
                        ChooseStartingPlayerResp
                            .newBuilder()
                            .setTeamType(TeamType.Individual)
                            .setSystemSeatId(seat)
                            .setTeamId(seat),
                    )
                },
            ),
        )

    fun realize(
        decision: SimDecision,
        promptType: GREMessageType,
        seat: Int,
        resolve: EntityResolver = EntityResolver { instanceId -> EntityRef(instanceId) },
        gsId: Int = 0,
        respId: Int = 0,
        opponentSeat: Int? = null,
    ): CopilotProposal =
        refusal(decision, opponentSeat)?.let { unrealizable(promptType, seat, it) }
            ?: withResponses(
                describe(decision, promptType, seat, resolve),
                SimDecisionEncoder.encode(decision, ResponseEnvelope(seat, gsId, respId, opponentSeat)),
            )

    /** Why [decision] is never proposed, though it has an encoding; null for every other decision. */
    private fun refusal(
        decision: SimDecision,
        opponentSeat: Int?,
    ): String? =
        when {
            decision is SimDecision.DeclareAttackers &&
                opponentSeat == null &&
                !decision.recipients.keys.containsAll(decision.attackerInstanceIds) -> "attack names no defender"
            // Only simclient's own strategy attacks with everything; a proposal lists its attackers.
            decision == SimDecision.DeclareAllAttackers -> "declare-all-attackers names no attackers to propose"
            // The answer would carry a type that does not match its row.
            decision is SimDecision.OptionalCost && decision.ctoId != 0 && decision.type !in SimDecision.OptionalCost.TYPES ->
                "optional cost row ${decision.ctoId} has type ${decision.type}, not an optional cost"
            else -> null
        }

    /** The proposal's readable fields for [decision]; its messages come from [SimDecisionEncoder]. */
    @Suppress("CyclomaticComplexMethod", "LongMethod") // One row per decision type.
    private fun describe(
        decision: SimDecision,
        promptType: GREMessageType,
        seat: Int,
        resolve: EntityResolver,
    ): CopilotProposal {
        fun proposal(intent: String) = CopilotProposal(intent = intent, promptType = promptType.name, seat = seat)

        fun naming(
            intent: String,
            instanceIds: List<Int>,
        ) = proposal(intent).copy(targets = instanceIds.map(resolve::resolve), responseIds = instanceIds)

        fun targets(
            intent: String,
            targetGroups: TargetGroupSelections,
        ) = naming(intent, targetGroups.values.flatten())
            .copy(targetGroups = targetGroups.mapKeys { (targetIdx, _) -> targetIdx.toString() })

        return when (decision) {
            is SimDecision.PerformAction ->
                fromAction(decision.action, promptType, seat, resolve).copy(holdPriority = true.takeIf { decision.holdPriority })
            SimDecision.PassPriority -> proposal("pass")
            is SimDecision.SelectTargets -> targets("target", decision.targetGroups)
            is SimDecision.UnselectTargets -> targets("untarget", decision.targetGroups)
            SimDecision.SubmitTargets -> proposal("submit_targets")
            is SimDecision.SelectN -> naming("select_n", decision.selectedInstanceIds)
            is SimDecision.SelectCounters -> naming("select_counters", decision.selections.map { it.instanceId }.distinct())
            is SimDecision.EffectCost -> naming("pay_cost", decision.selectedInstanceIds)
            is SimDecision.GatherCounters ->
                naming("gather_counters", decision.amountsByInstanceId.keys.toList()).copy(
                    distribution =
                        decision.amountsByInstanceId.map { (instanceId, amount) -> DistributionAmount(instanceId, amount) },
                )
            is SimDecision.AutoTapPayment -> proposal("auto_tap").copy(ctoId = decision.solutionIndex)
            SimDecision.KeepHand -> proposal("keep_hand")
            is SimDecision.ModalChoice ->
                proposal("modal").copy(
                    ctoId = decision.ctoId,
                    modalGrpIds = decision.selectedGrpIds,
                    responseIds = decision.selectedGrpIds,
                )
            is SimDecision.ManaTypeChoices ->
                proposal("mana_type").copy(
                    manaTypes = decision.choicesByCtoId.map { (ctoId, color) -> ManaTypeChoice(ctoId, color.name) },
                    responseIds = decision.choicesByCtoId.map { it.first },
                )
            is SimDecision.OptionalCost ->
                proposal("optional_cost").copy(ctoId = decision.ctoId, responseIds = listOf(decision.ctoId))
            is SimDecision.CastingTimeX ->
                proposal("numeric").copy(ctoId = decision.ctoId, numericValue = decision.value, responseIds = listOf(decision.value))
            is SimDecision.AlternateCost ->
                proposal("alternate_cost").copy(ctoId = decision.ctoId, responseIds = listOf(decision.optionIndex))
            is SimDecision.NumericInput ->
                proposal("numeric").copy(numericValue = decision.value, responseIds = listOf(decision.value))
            is SimDecision.CardName -> proposal("card_name").copy(cardName = decision.name)
            is SimDecision.OptionalAction -> proposal("optional_action").copy(accept = decision.accept)
            is SimDecision.DeclareAttackers ->
                naming("attack", decision.attackerInstanceIds).copy(
                    attackRecipients =
                        decision.recipients.map { (attackerId, recipient) ->
                            AttackRecipient(attackerId, checkNotNull(recipient.recipientId))
                        },
                )
            SimDecision.DeclareAllAttackers -> proposal("attack")
            is SimDecision.DeclareBlockers ->
                proposal("block").copy(
                    blocks =
                        decision.assignments.entries.map { (blocker, attacker) ->
                            BlockAssignment(resolve.resolve(blocker), resolve.resolve(attacker))
                        },
                    responseIds = decision.assignments.keys.toList(),
                )
            SimDecision.DeclareNoBlockers -> proposal("block")
            is SimDecision.UndeclareBlocker -> naming("unblock", listOf(decision.blockerInstanceId))
            SimDecision.SubmitAttackers -> proposal("submit_attackers")
            SimDecision.SubmitBlockers -> proposal("submit_blockers")
            is SimDecision.GroupTop -> proposal("group").copy(responseIds = decision.instanceIds)
            is SimDecision.GroupRows ->
                proposal("group").copy(
                    responseIds =
                        decision.rows
                            .getOrNull(decision.choiceRow)
                            ?.instanceIds
                            .orEmpty(),
                )
            is SimDecision.GroupAway -> proposal("group").copy(responseIds = decision.awayInstanceIds)
            is SimDecision.AssignDamage -> proposal("assign_damage").copy(responseIds = decision.assigners.map { it.instanceId })
            is SimDecision.Order -> proposal("order").copy(responseIds = decision.orderedInstanceIds)
            is SimDecision.Distribution ->
                proposal("distribute").copy(
                    distribution =
                        decision.amountsByInstanceId.map { (instanceId, amount) -> DistributionAmount(instanceId, amount) },
                    responseIds = decision.amountsByInstanceId.keys.toList(),
                )
            is SimDecision.Search -> proposal("search").copy(responseIds = decision.itemsFound)
            is SimDecision.GroupedSearch -> proposal("search").copy(responseIds = decision.itemsFound)
            is SimDecision.GroupedSearchAcrossGroups ->
                proposal("search").copy(responseIds = decision.rows.flatMap { it.itemsFound })
            SimDecision.GroupedSearchFindNothing -> proposal("search")
            is SimDecision.SelectReplacement ->
                proposal("select_replacement").copy(
                    replacementEffectId = decision.replacement.replacementEffectId.takeIf { it != 0 },
                )
            SimDecision.CancelAction -> proposal("cancel")
        }
    }

    private fun withResponses(
        proposal: CopilotProposal,
        responses: List<ClientToGREMessage>,
    ): CopilotProposal =
        proposal.copy(
            responses = hexMessages(responses),
            groupAssignments =
                responses
                    .flatMap { it.groupResp.groupsList }
                    .map { GroupAssignment(it.zoneType.number, it.subZoneType.number, it.idsList) },
            combatDamageAssignments = responses.combatDamageAssignments(),
        )

    /** Hex-encoded messages, preserved in protocol delivery order. */
    private fun hexMessages(msgs: List<ClientToGREMessage>): List<String> =
        msgs.map { msg -> msg.toByteArray().joinToString("") { "%02x".format(Locale.ROOT, it) } }
}

/** The proposal for performing one offered [action]. */
private fun fromAction(
    action: Action,
    promptType: GREMessageType,
    seat: Int,
    resolve: EntityResolver,
): CopilotProposal {
    val intent =
        when {
            action.actionType == ActionType.Play_add3 -> "play_land"
            action.actionType == ActionType.CastAdventure -> "cast_adventure"
            action.actionType == ActionType.CastOmen -> "cast_omen"
            action.actionType == ActionType.Cast && action.alternativeGrpId != 0 -> "cast_mdfc"
            action.actionType == ActionType.Cast -> "cast"
            action.actionType == ActionType.Activate_add3 -> "activate"
            else -> "perform"
        }
    return CopilotProposal(intent = intent, promptType = promptType.name, seat = seat).copy(
        card = resolve.resolve(action.instanceId),
        abilityGrpId = action.abilityGrpId.takeIf { it != 0 },
        alternativeGrpId = action.alternativeGrpId.takeIf { it != 0 },
        responseIds = listOf(action.instanceId),
    )
}

private fun List<ClientToGREMessage>.combatDamageAssignments(): List<CombatDamageAssignment> =
    flatMap { it.assignDamageResp.assignersList }
        .map { assigner ->
            CombatDamageAssignment(
                assignerId = assigner.instanceId,
                recipients =
                    assigner.assignmentsList.map { assignment ->
                        CombatDamageRecipient(
                            recipientId = assignment.instanceId,
                            amount = assignment.assignedDamage,
                        )
                    },
            )
        }
