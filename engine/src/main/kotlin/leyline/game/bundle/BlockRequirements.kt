package leyline.game.bundle

import forge.game.Game
import forge.game.GameObject
import forge.game.IEntityMap
import forge.game.card.Card
import forge.game.combat.Combat
import forge.game.combat.CombatUtil
import forge.game.player.Player
import forge.game.staticability.StaticAbilityMustBlock
import leyline.bridge.coord.addAcceptedBlocks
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

    private val declared = Combat(combat, SameGame(defender.game))

    /** Whether any creature must block; the other questions walk the whole board, so ask only then. */
    private val present = CombatUtil.validateBlocks(declared, defender) != null
    private val accepted: Boolean

    init {
        declared.addAcceptedBlocks(selection)
        accepted = CombatUtil.validateBlocks(declared, defender) == null
    }

    private val creatures = defender.creaturesInPlay

    /** Creatures whose requirement the declaration does not meet. */
    private val unmet: Set<Card> = if (accepted) emptySet() else creatures.filterTo(mutableSetOf(), ::mustStillBlock)

    /** Whether [card] has to block: it still must, or it would have to if it did not block as declared. */
    fun mustBlock(card: Card): Boolean {
        if (card in unmet) return true
        if (!present || declared.getAttackersBlockedBy(card).isEmpty()) return false
        return without(card) { mustStillBlock(card) }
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
        val anyOne = attackers.filter { it.type == BlockWarningType.MustBeBlocked }.mapTo(mutableSetOf()) { it.card }
        return attackers +
            options.filterValues { met -> met.none { it in anyOne } }.keys.map { Warning(it, BlockWarningType.MustBlock) }
    }

    private fun attackerWarning(
        attacker: Card,
        blockers: List<Card>,
    ): BlockWarningType {
        val last = blockers.last()
        val others = blockers.dropLast(1).filter { declared.getAttackersBlockedBy(it).isEmpty() }
        others.forEach { declared.addBlocker(attacker, it) }
        val everyOne = !declared.getBlockers(attacker).isEmpty() && mustBlockAnAttacker(last)
        others.forEach { declared.removeBlockAssignment(attacker, it) }
        return if (everyOne) BlockWarningType.MustBeBlockedByAll else BlockWarningType.MustBeBlocked
    }

    /** Whether blocking [attacker] is what Forge asks of [card], rather than any block at all. */
    private fun isMetBy(
        card: Card,
        attacker: Card,
    ): Boolean =
        without(card) {
            if (mustStillBlock(card, attacker)) {
                true
            } else if (!mustBlockAnAttacker(card) || !CombatUtil.canBlock(attacker, card, declared)) {
                false
            } else {
                declared.addBlocker(attacker, card)
                val met = !mustBlockAnAttacker(card)
                declared.removeBlockAssignment(attacker, card)
                met
            }
        }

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
            (free + declared.getBlockers(attacker)).distinct().count { it != card && CombatUtil.canBlock(attacker, it) } >=
            minimumBlockers(attacker) - 1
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

    /** Copies a combat within its own game. */
    private class SameGame(
        private val game: Game,
    ) : IEntityMap {
        override fun getGame(): Game = game

        override fun map(o: GameObject?): GameObject? = o
    }
}
