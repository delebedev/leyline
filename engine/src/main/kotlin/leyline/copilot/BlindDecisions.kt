package leyline.copilot

import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.ManaRequirement

/**
 * Answers built from the request alone, for a consult whose board cannot be trusted. Each answer
 * is legal from the request and commits nothing beyond the decision in front of the seat:
 *
 * - priority: pass;
 * - attackers: the request's `mustAttack` creatures, one per step, at the opponent, then submit
 *   once the request allows it; nothing when the request reports requirements without naming a
 *   creature, a required creature cannot attack the opponent, or attacking costs mana;
 * - blockers: no blocks, unless the request has block requirements or committed blocks;
 * - mulligan: keep;
 * - an order, a damage assignment the engine prefilled in full, a scry or surveil that keeps every card on
 *   top: the request's own arrangement;
 * - a distribution, effect-cost payment, selection or search with exactly one legal answer: that
 *   answer.
 *
 * Every other family (targets, mana payments, modes, casting-time options, numbers, names,
 * optional actions, replacement choices) has no blind answer: each pick there is a strategic
 * commitment the request alone cannot justify. Every answer passes [PromptDecisionValidator].
 */
internal object BlindDecisions {
    fun decide(prompt: GREToClientMessage): SimDecision? = candidate(prompt)?.takeIf { PromptDecisionValidator.isValid(prompt, it) }

    @Suppress("CyclomaticComplexMethod") // One row per family keeps the blind set explicit.
    private fun candidate(prompt: GREToClientMessage): SimDecision? =
        when (prompt.type) {
            GREMessageType.ActionsAvailableReq_695e -> SimDecision.PassPriority
            GREMessageType.DeclareAttackersReq_695e -> requiredAttackersStep(prompt)
            GREMessageType.DeclareBlockersReq_695e ->
                SimDecision.DeclareNoBlockers.takeIf {
                    CombatDeclarationDiff.committedBlocks(prompt.declareBlockersReq).isEmpty()
                }
            GREMessageType.MulliganReq_aa0d -> SimDecision.KeepHand
            GREMessageType.OrderReq_695e -> DefaultDecisions.order(prompt)
            GREMessageType.AssignDamageReq_695e -> DefaultDecisions.assignDamage(prompt).takeIf { isPrefilled(prompt) }
            GREMessageType.GroupReq_695e -> DefaultDecisions.group(prompt)
            GREMessageType.DistributionReq_695e -> DefaultDecisions.forcedDistribution(prompt)
            GREMessageType.PayCostsReq_695e -> DefaultDecisions.forcedEffectCost(prompt)
            GREMessageType.SelectNreq ->
                prompt.selectNReq
                    .takeIf { it.idsCount > 0 && it.idsCount == it.minSel }
                    ?.let { SimDecision.SelectN(it.idsList.toList()) }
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
        return CombatDeclarationDiff.attackerStep(CombatDeclarationDiff.committedAttackers(req), required)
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
