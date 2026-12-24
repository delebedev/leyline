package leyline.game.bundle

import forge.game.GameEntity
import forge.game.card.Card
import forge.game.combat.AttackConstraints
import forge.game.combat.CombatUtil

/**
 * Which creatures must attack, and whom, for an attack Forge accepts.
 *
 * Forge scores an attack by the requirements it breaks and accepts one that breaks no more
 * than its best legal attack does. A creature counts as required here only when that best
 * attack meets a requirement of it, so one that cannot attack, or could only by paying a
 * cost, is not named. This is the comparison Forge's `CombatExplainer` words for its own
 * players.
 *
 * Several attacks can be equally good, such as either of two creatures that must attack when
 * only one may. Forge returns one of them, so a creature is not named when an attack without
 * it, or with another creature in its place, is as good: the player may leave it at home.
 */
internal class AttackRequirements(
    private val constraints: AttackConstraints,
    private val selection: Map<Card, GameEntity>,
) {
    private val legal = constraints.legalAttackers
    private val best: Map<Card, GameEntity> = legal.left

    /**
     * Creatures that must attack because one that does attack brings them along, and do not yet.
     * An attack at the attacker maximum brings nobody along, so a creature the attack can do
     * without on the way to that maximum is left out.
     */
    private val broughtAlong: Set<Card> =
        (unmetCompanions(selection) - unmetCompanions(best)).filterNotTo(mutableSetOf(), ::canBeFilledWithout)

    /** Creatures whose own requirement every best attack meets. */
    private val required: Set<Card> =
        best.keys.filterTo(mutableSetOf()) { ownViolations(it, null) > ownViolations(it, best[it]) && !canBeReplaced(it) }

    fun mustAttack(card: Card): Boolean = card in broughtAlong || card in required

    /** Whether attacking [defender] meets as much of what [card] is required to attack as the best attack does. */
    fun isMetBy(
        card: Card,
        defender: GameEntity,
    ): Boolean = ownViolations(card, defender) <= ownViolations(card, best[card])

    /** Creatures whose requirement the current selection breaks and the best attack meets. */
    fun unmet(): List<Card> =
        constraints.requirements.keys.filter { card ->
            card in broughtAlong || card in required && ownViolations(card, selection[card]) > ownViolations(card, best[card])
        }

    /** Whether an equally good attack leaves [card] out, or has another creature in its place. */
    private fun canBeReplaced(card: Card): Boolean {
        val others = best - card
        return isAsGood(others) ||
            constraints.requirements.keys.any { other ->
                other !in best && freeDefenders(other).any { isAsGood(others + (other to it)) }
            }
    }

    /** Whether other creatures can legally join the selection up to the attacker maximum, leaving [card] at home. */
    private fun canBeFilledWithout(card: Card): Boolean {
        val max = constraints.globalRestrictions.max ?: return false
        var attack = selection
        while (attack.size < max) {
            attack = constraints.requirements.keys
                .asSequence()
                .filter { it != card && it !in attack }
                .flatMap { other -> freeDefenders(other).asSequence().map { attack + (other to it) } }
                .firstOrNull { constraints.countViolations(it) >= 0 } ?: return false
        }
        return true
    }

    private fun isAsGood(attack: Map<Card, GameEntity>): Boolean = constraints.countViolations(attack) in 0..legal.right

    /** The defenders [card] can attack without paying a cost. */
    private fun freeDefenders(card: Card): List<GameEntity> =
        card.game.combat.defenders.filter {
            CombatUtil.canAttack(card, it) && CombatUtil.getAttackCost(card.game, card, it) == null
        }

    private fun ownViolations(
        card: Card,
        defender: GameEntity?,
    ): Int = constraints.requirements[card]?.countOwnViolations(defender) ?: 0

    private fun unmetCompanions(attack: Map<Card, GameEntity>): Set<Card> =
        attack.entries
            .flatMap { (card, defender) ->
                constraints.requirements[card]
                    ?.getViolatedCausesToAttack(defender, attack)
                    ?.keySet()
                    .orEmpty()
            }.toSet()
}
