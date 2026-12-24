package leyline.copilot

import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AllowCancel
import wotc.mtgo.gre.external.messaging.Messages.DamageRecType
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.ManaRequirement

/**
 * Answers built from the request alone, for a consult whose board cannot be trusted. Each answer
 * is legal from the request and commits nothing beyond the decision in front of the seat:
 *
 * - priority: pass;
 * - attackers: the request's `mustAttack` creatures, one per step, at the only player offered, then
 *   submit once the request allows it; nothing when the request reports requirements without naming a
 *   creature, a required creature is offered no player or several, or attacking costs mana;
 * - blockers: the blocks the request marks `mustBlock`, one per step, then submit once none is
 *   left; no blocks when the request has no requirements; nothing when it reports requirements
 *   without marking a blocker, blocking costs mana, or it holds a block it does not require;
 * - mulligan: keep;
 * - an order, a damage assignment the engine prefilled in full, a scry or surveil that keeps every card on
 *   top: the request's own arrangement;
 * - a distribution, effect-cost payment, selection, counter selection or search with exactly one
 *   legal answer: that answer. A counter selection the request lets the seat decline has two.
 *
 * Every other family (targets, mana payments, modes, casting-time options, numbers, names,
 * optional actions, replacement choices, opening-hand actions) has no blind answer: each pick there is a strategic
 * commitment the request alone cannot justify. Every answer passes [PromptDecisionValidator].
 */
internal object BlindDecisions {
    fun decide(prompt: GREToClientMessage): SimDecision? = candidate(prompt)?.takeIf { PromptDecisionValidator.isValid(prompt, it) }

    @Suppress("CyclomaticComplexMethod") // One row per family keeps the blind set explicit.
    private fun candidate(prompt: GREToClientMessage): SimDecision? =
        when (prompt.type) {
            // Which opening-hand action is a battlefield put, taken by default, is not in the request.
            GREMessageType.ActionsAvailableReq_695e ->
                SimDecision.PassPriority.takeUnless {
                    prompt.actionsAvailableReq.actionsList.any { it.actionType == ActionType.OpeningHandAction }
                }
            GREMessageType.DeclareAttackersReq_695e -> requiredAttackersStep(prompt)
            GREMessageType.DeclareBlockersReq_695e -> requiredBlocksStep(prompt)
            GREMessageType.MulliganReq_aa0d -> SimDecision.KeepHand
            GREMessageType.OrderReq_695e -> DefaultDecisions.order(prompt)
            GREMessageType.AssignDamageReq_695e -> DefaultDecisions.assignDamage(prompt).takeIf { isPrefilled(prompt) }
            GREMessageType.GroupReq_695e -> DefaultDecisions.group(prompt)
            GREMessageType.DistributionReq_695e -> DefaultDecisions.forcedDistribution(prompt)
            GREMessageType.PayCostsReq_695e -> DefaultDecisions.forcedGatherCounters(prompt) ?: DefaultDecisions.forcedEffectCost(prompt)
            GREMessageType.SelectNreq ->
                prompt.selectNReq
                    .takeIf { it.idsCount > 0 && it.idsCount == it.minSel }
                    ?.let { SimDecision.SelectN(it.idsList.toList()) }
            GREMessageType.SelectCountersReq_695e ->
                DefaultDecisions.minimumCounters(prompt)?.takeIf {
                    prompt.allowCancel in setOf(AllowCancel.None_a526, AllowCancel.No_a526) &&
                        prompt.selectCountersReq.counterPairsList.sumOf { pair -> pair.count } == prompt.selectCountersReq.minSel
                }
            GREMessageType.SearchReq_695e ->
                prompt.searchReq
                    .takeIf { it.itemsSoughtCount > 0 && it.itemsSoughtCount == it.minFind }
                    ?.let { SimDecision.Search(it.itemsSoughtList.toList()) }
            else -> null
        }

    private fun requiredAttackersStep(prompt: GREToClientMessage): SimDecision? {
        val req = prompt.declareAttackersReq
        val required = CombatDeclarationDiff.requiredAttackers(req)
        if (req.hasRequirements && required.isEmpty()) return null
        // A declaration that costs mana to attack spends more than the decision itself.
        // Every request carries an empty entry; only a filled one is a cost.
        if (required.isNotEmpty() && req.manaCostList.any { it != ManaRequirement.getDefaultInstance() }) return null
        val step = CombatDeclarationDiff.attackerStep(CombatDeclarationDiff.committedAttackers(req), required)
        if (step !is SimDecision.DeclareAttackers) return step
        return step.copy(
            recipients =
                step.attackerInstanceIds.associateWith { attacker ->
                    val offered = req.offeredRecipients(attacker)
                    offered.singleOrNull { it.type == DamageRecType.Player_a0e5 } ?: offered.singleOrNull() ?: return null
                },
        )
    }

    private fun requiredBlocksStep(prompt: GREToClientMessage): SimDecision? {
        val req = prompt.declareBlockersReq
        val committed = CombatDeclarationDiff.committedBlocks(req)
        // A committed block the request does not require came from a plan the request alone cannot judge.
        if (!CombatDeclarationDiff.committedRequiredBlockers(req).containsAll(committed.keys)) return null
        val required = CombatDeclarationDiff.requiredBlocks(req)
        if (required.isEmpty() && committed.isEmpty()) return SimDecision.DeclareNoBlockers
        // A declaration that costs mana to block spends more than the decision itself.
        if (req.manaCostList.any { it != ManaRequirement.getDefaultInstance() }) return null
        return CombatDeclarationDiff.blockerStep(committed, emptyMap(), required)
    }

    /** Whether every assigner's damage is already assigned in full, within each assignment's bounds. */
    private fun isPrefilled(prompt: GREToClientMessage): Boolean =
        prompt.assignDamageReq.damageAssignersCount > 0 &&
            prompt.assignDamageReq.damageAssignersList.all { assigner ->
                assigner.assignmentsList.sumOf { it.assignedDamage } == assigner.totalDamage &&
                    assigner.assignmentsList.all { assignment ->
                        val max = assignment.maxDamage.takeIf { it > 0 } ?: assigner.totalDamage
                        assignment.assignedDamage in assignment.minDamage..max
                    }
            }
}
