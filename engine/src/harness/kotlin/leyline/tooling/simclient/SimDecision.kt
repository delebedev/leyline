package leyline.tooling.simclient

import leyline.copilot.ResponseEnvelope
import leyline.copilot.SimDecision
import leyline.copilot.SimDecisionEncoder
import leyline.tooling.headless.MatchFlowHarness
import org.slf4j.LoggerFactory
import wotc.mtgo.gre.external.messaging.Messages.ClientToGREMessage
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.OrderingType

internal sealed interface SimPromptResponseValue {
    val kind: String

    data class Decision(
        val decision: SimDecision,
    ) : SimPromptResponseValue {
        override val kind: String get() = decision.kind
    }

    data object RetirePrompt : SimPromptResponseValue {
        override val kind: String = "retire-prompt"
    }

    data object WaitForEngine : SimPromptResponseValue {
        override val kind: String = "wait-for-engine"
    }

    data object Terminal : SimPromptResponseValue {
        override val kind: String = "terminal"
    }
}

internal fun SimPromptResponseValue.auditDigest(prompt: ActivePrompt? = null): String =
    when (this) {
        is SimPromptResponseValue.Decision -> decision.auditDigest(prompt)
        SimPromptResponseValue.RetirePrompt,
        SimPromptResponseValue.WaitForEngine,
        SimPromptResponseValue.Terminal,
        -> kind
    }

internal fun SimDecision.auditDigest(prompt: ActivePrompt? = null): String =
    when (this) {
        is SimDecision.PerformAction ->
            listOf(
                "perform:${action.actionType.name}",
                "iid=${action.instanceId}",
                "grp=${action.grpId}",
                "ability=${action.abilityGrpId}",
                "alt=${action.alternativeGrpId}",
            ).joinToString(":")
        is SimDecision.SelectTargets ->
            "select-targets:" +
                targetGroups.entries
                    .sortedBy { it.key }
                    .joinToString("+") { (idx, ids) ->
                        "$idx=${ids.sorted().joinToString(",")}"
                    }
        is SimDecision.UnselectTargets -> "unselect-targets:${targetInstanceIds.sorted().joinToString("+")}"
        SimDecision.SubmitTargets -> "submit-targets"
        is SimDecision.SelectN ->
            "select-n:${selectedInstanceIds.sorted().joinToString("+")}" +
                if (useArbitrary == OrderingType.None_a754) "" else ":${useArbitrary.name}"
        is SimDecision.Order -> "order:${orderedInstanceIds.joinToString("+")}"
        is SimDecision.Search -> "search:${itemsFound.sorted().joinToString("+")}"
        is SimDecision.GroupedSearch -> "grouped-search:$groupId:${itemsFound.sorted().joinToString("+")}"
        is SimDecision.GroupedSearchAcrossGroups ->
            "grouped-search-across:" + rows.joinToString("+") { "${it.groupId}=${it.itemsFound.sorted().joinToString(",")}" }
        SimDecision.GroupedSearchFindNothing -> "grouped-search-find-nothing"
        is SimDecision.SelectReplacement ->
            "select-replacement:${replacement.affectedObject}:${replacement.abilityGrpId}:${replacement.replacementEffectId}"
        is SimDecision.EffectCost -> "effect-cost:${selectedInstanceIds.sorted().joinToString("+")}"
        is SimDecision.SelectCounters ->
            "select-counters:${selections.joinToString("+") { "${it.instanceId}/${it.counterType.name}x${it.count}" }}"
        is SimDecision.GatherCounters ->
            "gather-counters:${amountsByInstanceId.entries.joinToString("+") { "${it.key}=${it.value}" }}"
        is SimDecision.AutoTapPayment -> "auto-tap-payment:$solutionIndex"
        SimDecision.KeepHand -> "keep-hand"
        is SimDecision.GroupTop -> "group-top:${instanceIds.joinToString("+")}"
        is SimDecision.GroupRows -> "group-rows:" + rows.joinToString("|") { it.instanceIds.joinToString("+") }
        is SimDecision.GroupAway -> "group-away:${awayInstanceIds.sorted().joinToString("+")}:context=${context.name}"
        is SimDecision.OptionalAction -> "optional-action:${if (accept) "yes" else "no"}"
        is SimDecision.OptionalCost -> "optional-cost:$ctoId"
        is SimDecision.CastingTimeX -> "casting-time-x:$ctoId=$value"
        is SimDecision.AlternateCost -> "alternate-cost:$ctoId/$optionIndex"
        is SimDecision.ModalChoice -> "modal-choice:${selectedGrpIds.sorted().joinToString("+")}"
        is SimDecision.ManaTypeChoices -> "mana-type:${choicesByCtoId.joinToString("+") { (ctoId, color) -> "$ctoId=$color" }}"
        is SimDecision.NumericInput -> "numeric-input:$value"
        is SimDecision.CardName -> "card-name:$name"
        is SimDecision.Distribution ->
            "distribution:${amountsByInstanceId.entries.joinToString("+") { "${it.key}=${it.value}" }}"
        is SimDecision.AssignDamage -> {
            val assignmentDigest =
                assigners
                    .sortedBy { it.instanceId }
                    .joinToString("+") { assigner ->
                        "${assigner.instanceId}=${assigner.assignments.sortedBy { it.instanceId }}"
                    }
            "assign-damage:$assignmentDigest"
        }
        SimDecision.DeclareAllAttackers -> {
            val attackerIds =
                prompt
                    ?.msg
                    ?.declareAttackersReq
                    ?.attackersList
                    .orEmpty()
                    .map { it.attackerInstanceId }
                    .distinct()
                    .sorted()
                    .joinToString("+")
            "declare-attackers:$attackerIds"
        }
        is SimDecision.DeclareAttackers -> "declare-attackers:${attackerInstanceIds.sorted().joinToString("+")}"
        is SimDecision.DeclareBlockers -> {
            val assignmentDigest =
                assignments.entries
                    .sortedBy { it.key }
                    .joinToString("+") { "${it.key}->${it.value}" }
            "declare-blockers:$assignmentDigest"
        }
        SimDecision.DeclareNoBlockers -> "declare-blockers:"
        is SimDecision.UndeclareBlocker -> "undeclare-blocker:$blockerInstanceId"
        SimDecision.SubmitAttackers -> "submit-attackers"
        SimDecision.SubmitBlockers -> "submit-blockers"
        SimDecision.CancelAction -> "cancel-action"
        SimDecision.PassPriority -> "pass-priority"
    }

internal enum class SimSubmitResult {
    Submitted,
    NoPending,
    NotSubmitted,
}

internal data class SimPromptResponse(
    val value: SimPromptResponseValue,
    val markHandled: Boolean = true,
    val markAllHandledOfType: GREMessageType? = null,
    val aarActionFingerprint: String? = null,
) {
    constructor(
        decision: SimDecision,
        markHandled: Boolean = true,
        markAllHandledOfType: GREMessageType? = null,
        aarActionFingerprint: String? = null,
    ) : this(
        value = SimPromptResponseValue.Decision(decision),
        markHandled = markHandled,
        markAllHandledOfType = markAllHandledOfType,
        aarActionFingerprint = aarActionFingerprint,
    )
}

/**
 * Delivers a whole [SimDecision] to the running match. [SimDecisionEncoder] writes the messages, the
 * same ones a copilot proposal carries; this class only chooses how the harness paces them.
 */
internal class SimDecisionSubmitter(
    private val harness: MatchFlowHarness,
    /** Called when an optional-cost answer threw and priority was passed in its place. */
    private val onOptionalCostFallback: (Throwable) -> Unit = {},
) {
    fun submit(value: SimPromptResponseValue): SimSubmitResult =
        when (value) {
            is SimPromptResponseValue.Decision -> submitDecision(value.decision)
            SimPromptResponseValue.RetirePrompt,
            SimPromptResponseValue.WaitForEngine,
            SimPromptResponseValue.Terminal,
            -> SimSubmitResult.NotSubmitted
        }

    private fun submitDecision(decision: SimDecision): SimSubmitResult {
        when (decision) {
            // The harness keeps the opening hand before a policy runs, and the server admits no later mulligan answer.
            SimDecision.KeepHand -> return SimSubmitResult.NotSubmitted
            // Leyline sends no SelectCountersReq and has no handler for its answer.
            is SimDecision.SelectCounters -> return SimSubmitResult.NotSubmitted
            is SimDecision.PerformAction -> {
                if (!harness.hasPendingAction()) return SimSubmitResult.NoPending
                submitEncoded(decision)
            }
            SimDecision.PassPriority ->
                when {
                    harness.hasPendingAction() -> harness.passPriority(encode(decision).single())
                    // Done in a mana-source payment: Forge pays the rest.
                    harness.hasManaSourcePayment() -> harness.submitPaymentResponse(encode(decision).single())
                    else -> return SimSubmitResult.NoPending
                }
            is SimDecision.AutoTapPayment -> harness.submitPaymentResponse(encode(decision).single())
            is SimDecision.SelectTargets ->
                harness.submitTargetSelection(encode(decision), encode(SimDecision.SubmitTargets).single())
            is SimDecision.UnselectTargets -> harness.submitTargetSelection(encode(decision), done = null)
            SimDecision.SubmitTargets -> harness.submitTargetSelection(emptyList(), encode(decision).single())
            is SimDecision.DeclareAttackers,
            SimDecision.DeclareAllAttackers,
            -> harness.submitDeclaration(encode(decision).single(), encode(SimDecision.SubmitAttackers).single())
            is SimDecision.DeclareBlockers ->
                harness.submitDeclaration(encode(decision).single(), encode(SimDecision.SubmitBlockers).single())
            SimDecision.DeclareNoBlockers -> harness.submitNoBlockers(encode(decision).single())
            is SimDecision.OptionalCost -> submitOptionalCost(decision)
            else -> submitEncoded(decision)
        }
        return SimSubmitResult.Submitted
    }

    private fun submitOptionalCost(decision: SimDecision.OptionalCost) {
        runCatching { submitEncoded(decision) }
            .onFailure {
                log.warn(
                    "respondCastingTimeOptions: ctoId={} failed ({}), falling back to passPriority",
                    decision.ctoId,
                    it::class.simpleName,
                )
                onOptionalCostFallback(it)
                harness.passPriority()
            }
    }

    private fun submitEncoded(decision: SimDecision) = encode(decision).forEach(harness::submitGameplayResponse)

    /** The harness stamps the ids of the request it answers at the moment it sends. */
    private fun encode(decision: SimDecision): List<ClientToGREMessage> =
        SimDecisionEncoder.encode(
            decision,
            ResponseEnvelope(
                harness.seatId.value,
                opponentSeat =
                    when (decision) {
                        is SimDecision.DeclareAttackers, SimDecision.DeclareAllAttackers -> harness.defaultOpponentSeat()
                        else -> null
                    },
            ),
        )

    private companion object {
        val log = LoggerFactory.getLogger(SimDecisionSubmitter::class.java)
    }
}
