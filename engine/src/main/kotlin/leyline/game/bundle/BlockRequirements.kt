package leyline.game.bundle

import forge.game.card.Card
import forge.game.combat.Combat
import forge.game.combat.CombatUtil
import forge.game.player.Player
import forge.game.staticability.StaticAbilityMustBlock
import leyline.bridge.coord.addAcceptedBlocks
import leyline.bridge.coord.copyInSameGame
import wotc.mtgo.gre.external.messaging.Messages.BlockWarningType

/**
 * Which of [defender]'s creatures must block, and whom, for a declaration Forge accepts.
 *
 * Forge judges a block on the combat that holds it, so this puts the [selection] of (attacker,
 * blocker) pairs on a copy of [combat] and asks there. Whether the declaration stands is
 * `CombatUtil.validateBlocks`, the check that refuses it on submission; nothing is unmet while
 * that accepts it. Which attacker meets a creature's requirement is found by adding the block
 * and asking Forge again.
 */
internal class BlockRequirements(
    combat: Combat,
    private val defender: Player,
    private val selection: List<Pair<Card, Card>>,
) {
    /** A creature named by a block warning: the attacker to block, or the creature that must block. */
    data class Warning(
        val card: Card,
        val type: BlockWarningType,
    )

    private val declared = combat.copyInSameGame()

    /** Whether any creature must block; the other questions walk the whole board, so ask only then. */
    private val present = CombatUtil.validateBlocks(declared, defender) != null

    /** Blocks that Forge does not let the declaration hold; submitting them is refused as well. */
    private val refused = declared.addAcceptedBlocks(selection).map { (_, blocker) -> blocker }

    private val creatures = defender.creaturesInPlay

    /** Creatures whose requirement the declaration does not meet. */
    private val unmet: Set<Card> =
        if (CombatUtil.validateBlocks(declared, defender) == null) {
            refused.filterTo(mutableSetOf(), ::owesAttacker)
        } else {
            creatures.filterTo(mutableSetOf()) { mustStillBlock(it) || it in refused && owesAttacker(it) }
        }

    /** Whether [card] has to block: it still must, or it would have to if it did not block as declared. */
    fun mustBlock(card: Card): Boolean {
        if (card in unmet) return true
        if (!present || declared.getAttackersBlockedBy(card).isEmpty()) return false
        return without(card) { owesAttacker(card) || mustStillBlock(card) }
    }

    /**
     * What the declaration still misses. An attacker any one of several creatures may block is
     * named once, as is one only a single creature must block. When every one of several
     * creatures must block an attacker, each of them is named too, and so is a creature that
     * may block any attacker.
     */
    fun warnings(): List<Warning> {
        val options = unmet.associateWith { card -> declared.attackers.filter { isMetBy(card, it) } }
        val attackers =
            options.values.flatten().distinct().map { attacker ->
                Warning(attacker, attackerWarning(attacker, options.filterValues { attacker in it }.keys.toList()))
            }
        val byAll = attackers.filter { it.type == BlockWarningType.MustBeBlockedByAll }.mapTo(mutableSetOf()) { it.card }
        return attackers +
            options.filterValues { met -> met.isEmpty() || met.any { it in byAll } }.keys.map { Warning(it, BlockWarningType.MustBlock) }
    }

    /**
     * [attacker] binds every one of [blockers] when the last still owes it a block after one other
     * creature blocks it, and after all the others do. A creature told to block it says nothing
     * about the rest.
     */
    private fun attackerWarning(
        attacker: Card,
        blockers: List<Card>,
    ): BlockWarningType {
        val bound = blockers.filter { attacker !in it.mustBlockCards }
        val last = bound.lastOrNull() ?: return BlockWarningType.MustBeBlocked
        val others = bound.dropLast(1).filter { declared.getAttackersBlockedBy(it).isEmpty() }
        val one = if (declared.getBlockers(attacker).isEmpty()) others.take(1) else emptyList()
        val byAll =
            listOf(one, others).all { joining ->
                joining.forEach { declared.addBlocker(attacker, it) }
                (!declared.getBlockers(attacker).isEmpty() && isMetBy(last, attacker)).also {
                    joining.forEach { declared.removeBlockAssignment(attacker, it) }
                }
            }
        return if (byAll) BlockWarningType.MustBeBlockedByAll else BlockWarningType.MustBeBlocked
    }

    /** Whether blocking [attacker] is what Forge asks of [card], rather than any block at all. */
    private fun isMetBy(
        card: Card,
        attacker: Card,
    ): Boolean =
        without(card) {
            if (!owes(card, attacker) || !CombatUtil.canBlock(attacker, card, declared)) {
                false
            } else {
                declared.addBlocker(attacker, card)
                val met = !owes(card, attacker)
                declared.removeBlockAssignment(attacker, card)
                met
            }
        }

    /** Whether [card] owes a block that [attacker] could be: to some attacker, or to this one it was told to block. */
    private fun owes(
        card: Card,
        attacker: Card,
    ): Boolean = owesAttacker(card) || attacker in card.mustBlockCards && mustStillBlock(card)

    /** Whether some attacker requires [card] to block it, as Forge asks before it lets a creature block another. */
    private fun owesAttacker(card: Card): Boolean = CombatUtil.mustBlockAnAttacker(card, declared, null)

    private fun mustStillBlock(card: Card): Boolean =
        card.mustBlockCards.any { mustStillBlock(card, it) } || mustBlockAnAttacker(card) || mustBlockAnything(card)

    /** The "must still block" part of `validateBlocks`: [card] was told to block [attacker], and enough others can join. */
    private fun mustStillBlock(
        card: Card,
        attacker: Card,
    ): Boolean {
        val blocked = declared.getAttackersBlockedBy(card)
        if (attacker !in card.mustBlockCards || attacker in blocked || !declared.isAttacking(attacker)) return false
        if (!CombatUtil.canBlock(attacker, card) || CombatUtil.getBlockCost(card.game, card, attacker) != null) return false
        val free = freeBlockers()
        return (CombatUtil.canBlockMoreCreatures(card, blocked) || card in free) &&
            free.count { it != card && CombatUtil.canBlock(attacker, it) } >= minimumBlockers(attacker) - 1
    }

    /** Forge reads the free blockers only for a creature told to block a particular attacker. */
    private fun mustBlockAnAttacker(card: Card): Boolean =
        CombatUtil.mustBlockAnAttacker(card, declared, if (card.mustBlockCards.isEmpty()) emptyList() else freeBlockers())

    /** The "blocks each combat if able" part of `validateBlocks`. */
    private fun mustBlockAnything(card: Card): Boolean =
        declared.getAttackersBlockedBy(card).isEmpty() &&
            StaticAbilityMustBlock.blocksEachCombatIfAble(card) &&
            declared.attackers.any {
                CombatUtil.getBlockCost(card.game, card, it) == null &&
                    CombatUtil.canBlock(it, card, declared) &&
                    (
                        minimumBlockers(it) <= 1 ||
                            CombatUtil.canBeBlocked(it, freeBlockers() + declared.getBlockers(it), declared)
                    )
            }

    /** Creatures whose block can still change; a different set for each state of [declared]. */
    private fun freeBlockers(): List<Card> = CombatUtil.findFreeBlockers(creatures, declared)

    private fun minimumBlockers(attacker: Card): Int = CombatUtil.getMinNumBlockersForAttacker(attacker, defender)

    private fun <T> without(
        card: Card,
        ask: () -> T,
    ): T {
        val blocked = declared.getAttackersBlockedBy(card).toList()
        blocked.forEach { declared.removeBlockAssignment(it, card) }
        return ask().also { blocked.forEach { declared.addBlocker(it, card) } }
    }
}
