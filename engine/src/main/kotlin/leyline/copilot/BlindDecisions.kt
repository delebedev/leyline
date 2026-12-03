package leyline.copilot

import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage

/**
 * Answers built from the request alone, for a consult whose board cannot be trusted. Each answer
 * is legal from the request and commits nothing beyond the decision in front of the seat:
 *
 * - priority: pass;
 * - attackers: the request's `mustAttack` creatures, one per step, then submit; nothing when the
 *   request reports requirements without naming a creature;
 * - blockers: no blocks, unless the request has block requirements or committed blocks;
 * - mulligan: keep;
 * - an order, an engine-prefilled damage assignment, a scry or surveil that keeps every card on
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
            GREMessageType.AssignDamageReq_695e -> DefaultDecisions.assignDamage(prompt)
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
        if (required.isNotEmpty() && req.manaCostCount > 0) return null
        return CombatDeclarationDiff.attackerStep(CombatDeclarationDiff.committedAttackers(req), required)
    }
}
