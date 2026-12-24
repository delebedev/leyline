package leyline.game.bundle

import forge.game.card.Card
import forge.game.combat.Combat
import forge.game.combat.CombatUtil
import forge.game.player.Player
import leyline.bridge.coord.addAcceptedBlocks
import leyline.bridge.coord.copyInSameGame
import wotc.mtgo.gre.external.messaging.Messages.BlockWarningType

/**
 * Which of [defender]'s creatures must block, and whom, for a declaration Forge accepts.
 *
 * Forge judges a block on the combat that holds it, so this puts the [selection] of (attacker,
 * blocker) pairs on a copy of [combat] and asks there. As on submission, the declaration stands
 * when Forge lets the combat hold every selected block and `CombatUtil.validateBlocks` accepts
 * the result; nothing is unmet then. Which attacker meets a creature's requirement is found by
 * adding the block and asking Forge again.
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

    /** Whether [card] has to block: it still must, blocks an attacker it was told to, or would have to if it did not block. */
    fun mustBlock(card: Card): Boolean {
        if (card in unmet) return true
        val blocked = declared.getAttackersBlockedBy(card)
        if (!present || blocked.isEmpty()) return false
        if (card.mustBlockCards.any { it in blocked }) return true
        return without(card) { owesAttacker(card) || mustStillBlock(card) }
    }

    /**
     * What the declaration still misses. An attacker any one of several creatures may block is
     * named once, as is one only a single creature must block. When every one of several
     * creatures must block an attacker, each of them is named too, and so is a creature that
     * may block any attacker.
     */
    fun warnings(): List<Warning> {
        val options =
            unmet.associateWith { card ->
                (declared.attackers - declared.getAttackersBlockedBy(card)).filter { isMetBy(card, it) }
            }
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
     * creature blocks it, and after all the others do. The last is never one told to block it,
     * which says nothing about the rest.
     */
    private fun attackerWarning(
        attacker: Card,
        blockers: List<Card>,
    ): BlockWarningType {
        val last = blockers.lastOrNull { attacker !in it.mustBlockCards } ?: return BlockWarningType.MustBeBlocked
        val others = (blockers - last).filter { declared.getAttackersBlockedBy(it).isEmpty() }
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

    private fun mustStillBlock(card: Card): Boolean = CombatUtil.validateBlockRequirements(declared, defender, listOf(card)) != null

    private fun <T> without(
        card: Card,
        ask: () -> T,
    ): T {
        val blocked = declared.getAttackersBlockedBy(card).toList()
        blocked.forEach { declared.removeBlockAssignment(it, card) }
        return ask().also { blocked.forEach { declared.addBlocker(it, card) } }
    }
}
