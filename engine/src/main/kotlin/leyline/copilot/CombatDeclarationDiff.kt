package leyline.copilot

import wotc.mtgo.gre.external.messaging.Messages.BlockWarningType
import wotc.mtgo.gre.external.messaging.Messages.DamageRecType
import wotc.mtgo.gre.external.messaging.Messages.DamageRecipient
import wotc.mtgo.gre.external.messaging.Messages.DeclareAttackersReq
import wotc.mtgo.gre.external.messaging.Messages.DeclareBlockersReq

internal val DamageRecipient.recipientId: Int?
    get() =
        when (type) {
            DamageRecType.Player_a0e5 -> playerSystemSeatId
            DamageRecType.PlanesWalker -> planeswalkerInstanceId
            else -> null
        }

/**
 * Both declaration lists can contain the same offer. Keep the engine's complete recipient.
 * The row of a creature that must attack offers only the recipients that meet its requirement,
 * so its wider `qualifiedAttackers` row does not count.
 */
internal fun DeclareAttackersReq.offeredRecipients(attackerId: Int): List<DamageRecipient> {
    val rows = attackersList.filter { it.attackerInstanceId == attackerId }
    val required = rows.filter { it.mustAttack && it.legalDamageRecipientsCount > 0 }
    return required
        .ifEmpty { rows + qualifiedAttackersList.filter { it.attackerInstanceId == attackerId } }
        .flatMap { it.legalDamageRecipientsList }
        .distinct()
}

/**
 * One step of iterative combat declaration: compare the committed set the
 * prompt reflects against the AI's desired set and emit the next client
 * message. Attackers are added one at a time and never removed; blockers send
 * the complete desired map once, then add the blocks the request still
 * requires one at a time. Declared blocks are taken back only toward a
 * supplied plan ([correctionStep]) or when they break a restriction
 * ([blockToWithdraw]). The adding rules exist because a fresh AI consult against
 * the intermediate combat can reinterpret its own accepted selection.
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

    /** Each attacker's defender in the echoed declaration. */
    fun committedRecipients(req: DeclareAttackersReq): Map<Int, DamageRecipient> =
        req.attackersList
            .filter { it.hasSelectedDamageRecipient() }
            .associate { it.attackerInstanceId to it.selectedDamageRecipient }

    fun committedAttackers(req: DeclareAttackersReq): Set<Int> = committedRecipients(req).keys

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

    /** Warnings that name an attacker to block. */
    private val ATTACKER_WARNINGS = setOf(BlockWarningType.MustBeBlocked, BlockWarningType.MustBeBlockedByAll)

    /** Warnings of a block that is missing; the others are of blocks that may not stand together. */
    private val REQUIREMENT_WARNINGS = ATTACKER_WARNINGS + BlockWarningType.MustBlock

    /** Whether the prompt warns that the engine would refuse the declaration, whatever the reason. */
    fun warnsOfRefusal(req: DeclareBlockersReq): Boolean = req.blockWarningsCount > 0

    /**
     * Blocks the prompt still requires: one per unassigned row marked
     * `mustBlock`, blocking the attacker [desired] names for it when the row
     * offers that attacker, otherwise an attacker the prompt warns must be
     * blocked that no other block covers yet, otherwise any warned attacker,
     * otherwise the row's first attacker. Rows offering the fewest uncovered
     * warned attackers choose first, so a row with one choice does not lose it
     * to a row with several. The consult game can lack the effect behind the
     * requirement, and the server refuses to submit while one can still be
     * met. Once a block satisfies a requirement, the echo clears `mustBlock`
     * from the rows it no longer binds, so this map shrinks as blocks are
     * declared.
     */
    fun requiredBlocks(
        req: DeclareBlockersReq,
        desired: Map<Int, Int> = emptyMap(),
    ): Map<Int, Int> {
        val mustBeBlocked =
            req.blockWarningsList.filter { it.type in ATTACKER_WARNINGS }.mapTo(mutableSetOf()) { it.instanceId }
        val covered = committedBlocks(req).values.toMutableSet()
        val rows = req.blockersList.filter { it.mustBlock && it.selectedAttackerInstanceIdsCount == 0 && it.attackerInstanceIdsCount > 0 }
        val choices = linkedMapOf<Int, Int>()
        for (row in rows.sortedBy { row -> row.attackerInstanceIdsList.count { it in mustBeBlocked && it !in covered } }) {
            val offered = row.attackerInstanceIdsList
            val attacker =
                desired[row.blockerInstanceId]?.takeIf { it in offered }
                    ?: offered.firstOrNull { it in mustBeBlocked && it !in covered }
                    ?: offered.firstOrNull { it in mustBeBlocked }
                    ?: offered.first()
            choices[row.blockerInstanceId] = attacker
            covered += attacker
        }
        return choices
    }

    /**
     * The plan to send: [desired], plus a block on each attacker the prompt warns must be
     * blocked that [desired] leaves unblocked, by the first undeclared `mustBlock` row that
     * offers it. Without it, the plan can take the rows that could meet the requirement.
     */
    fun plannedBlocks(
        req: DeclareBlockersReq,
        desired: Map<Int, Int>,
    ): Map<Int, Int> {
        val planned = LinkedHashMap(desired)
        val committed = committedBlocks(req)
        val unblocked =
            req.blockWarningsList
                .filter { it.type in ATTACKER_WARNINGS }
                .map { it.instanceId }
                .filter { it !in planned.values && it !in committed.values }
        for (attacker in unblocked) {
            req.blockersList
                .firstOrNull {
                    it.mustBlock &&
                        it.selectedAttackerInstanceIdsCount == 0 &&
                        it.blockerInstanceId !in planned &&
                        attacker in it.attackerInstanceIdsList
                }?.let { planned[it.blockerInstanceId] = attacker }
        }
        return planned
    }

    /** Blockers whose committed block the prompt marks `mustBlock`. */
    fun committedRequiredBlockers(req: DeclareBlockersReq): Set<Int> =
        req.blockersList
            .filter { it.mustBlock && it.selectedAttackerInstanceIdsCount > 0 }
            .mapTo(mutableSetOf()) { it.blockerInstanceId }

    /**
     * Next step that brings the [committed] blocks to a supplied [plan]: take back one block the
     * plan does not hold, then declare what is missing. Null once they agree.
     */
    fun correctionStep(
        committed: Map<Int, Int>,
        plan: Map<Int, Int>,
    ): SimDecision? =
        committed.entries.firstOrNull { plan[it.key] != it.value }?.let { SimDecision.UndeclareBlocker(it.key) }
            ?: (plan - committed.keys).takeIf { it.isNotEmpty() }?.let { SimDecision.DeclareBlockers(it) }

    /** Whether the prompt warns that the declared blocks break a restriction, which taking one back can mend. */
    fun breaksRestriction(req: DeclareBlockersReq): Boolean = req.blockWarningsList.any { it.type !in REQUIREMENT_WARNINGS }

    /**
     * The next block to take back from a declaration that [breaksRestriction]: one a warning names,
     * itself or by its attacker, otherwise any. A block the prompt requires stays.
     */
    fun blockToWithdraw(req: DeclareBlockersReq): Int? {
        if (!breaksRestriction(req)) return null
        val named = req.blockWarningsList.filter { it.type !in REQUIREMENT_WARNINGS }.mapTo(mutableSetOf()) { it.instanceId }
        val open = committedBlocks(req) - committedRequiredBlockers(req)
        return (open.entries.firstOrNull { it.key in named || it.value in named } ?: open.entries.firstOrNull())?.key
    }

    /**
     * Next blocker-declaration step: send the complete desired plan once, then
     * declare one [required] block at a time, then submit. This step
     * never reconsiders a committed block, so on its own it always reaches Submit.
     */
    fun blockerStep(
        committed: Map<Int, Int>,
        desired: Map<Int, Int>,
        required: Map<Int, Int> = emptyMap(),
    ): SimDecision {
        if (committed.isEmpty() && desired.isNotEmpty()) return SimDecision.DeclareBlockers(desired)
        return required.entries.firstOrNull()?.let { SimDecision.DeclareBlockers(mapOf(it.key to it.value)) } ?: SimDecision.SubmitBlockers
    }
}
