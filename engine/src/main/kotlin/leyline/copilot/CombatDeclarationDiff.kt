package leyline.copilot

import wotc.mtgo.gre.external.messaging.Messages.DeclareAttackersReq
import wotc.mtgo.gre.external.messaging.Messages.DeclareBlockersReq

/**
 * One step of iterative combat declaration: compare the committed set the
 * prompt reflects against the AI's desired set and emit the next client
 * message. Attackers are added one at a time and never removed; blockers send
 * the complete desired map once. Both rules exist because a fresh AI consult
 * against the intermediate combat can reinterpret its own accepted selection.
 *
 * The committed state is read from the prompt itself (stateless): a committed
 * attacker carries `selectedDamageRecipient`; a committed blocker carries
 * `selectedAttackerInstanceIds`. The engine echoes a fresh prompt after the
 * declaration, and that accepted echo is submitted without another AI choice.
 */
internal object CombatDeclarationDiff {
    /** AI-desired attackers restricted to the instanceIds qualified by this prompt. */
    fun qualifiedDesiredAttackers(
        req: DeclareAttackersReq,
        desired: Set<Int>,
    ): Set<Int> {
        val qualified = req.qualifiedAttackersList.mapTo(mutableSetOf()) { it.attackerInstanceId }
        return desired.filterTo(linkedSetOf()) { it in qualified }
    }

    /**
     * The declaration to converge on: every creature the prompt marks
     * `mustAttack` (CR 508.1d), then the AI's qualified choices. The consult
     * game can lack the effect behind the requirement, so the AI may leave such
     * a creature out; the server refuses to submit without it. Required
     * creatures come first because the first request offers rows only for them.
     */
    fun plannedAttackers(
        req: DeclareAttackersReq,
        desired: Set<Int>,
    ): Set<Int> = requiredAttackers(req) + qualifiedDesiredAttackers(req, desired)

    /** Creatures the prompt requires to attack. */
    fun requiredAttackers(req: DeclareAttackersReq): Set<Int> =
        req.attackersList.filter { it.mustAttack }.mapTo(linkedSetOf()) { it.attackerInstanceId }

    /** Committed attacker instanceIds as reflected by the (re-)prompt. */
    fun committedAttackers(req: DeclareAttackersReq): Set<Int> =
        req.attackersList
            .filter { it.hasSelectedDamageRecipient() }
            .map { it.attackerInstanceId }
            .toSet()

    /** Committed blocker→attacker assignments as reflected by the (re-)prompt. */
    fun committedBlocks(req: DeclareBlockersReq): Map<Int, Int> =
        req.blockersList
            .filter { it.selectedAttackerInstanceIdsCount > 0 }
            .associate { it.blockerInstanceId to it.selectedAttackerInstanceIdsList.first() }

    /** AI-desired blocks restricted to each blocker's choices in this prompt. */
    fun qualifiedDesiredBlocks(
        req: DeclareBlockersReq,
        desired: Map<Int, Int>,
    ): Map<Int, Int> {
        val qualified =
            req.blockersList.associate { blocker ->
                blocker.blockerInstanceId to
                    (blocker.attackerInstanceIdsList + blocker.selectedAttackerInstanceIdsList).toSet()
            }
        return desired.filterTo(linkedMapOf()) { (blocker, attacker) -> attacker in qualified[blocker].orEmpty() }
    }

    /**
     * Next attacker-declaration step: declare one desired attacker the prompt
     * has not committed, or Submit once every desired attacker is committed.
     * A committed attacker the AI no longer wants stays declared, so the walk
     * only grows and always reaches Submit.
     */
    fun attackerStep(
        committed: Set<Int>,
        desired: Set<Int>,
    ): SimDecision = (desired - committed).firstOrNull()?.let { SimDecision.DeclareAttackers(listOf(it)) } ?: SimDecision.SubmitAttackers

    /** Send the complete blocker plan once, then submit its accepted echo. */
    fun blockerStep(
        committed: Map<Int, Int>,
        desired: Map<Int, Int>,
    ): SimDecision {
        if (committed.isNotEmpty()) return SimDecision.SubmitBlockers
        return desired.takeIf { it.isNotEmpty() }?.let(SimDecision::DeclareBlockers) ?: SimDecision.SubmitBlockers
    }
}
