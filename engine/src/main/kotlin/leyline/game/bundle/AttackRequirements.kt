package leyline.game.bundle

import forge.game.GameEntity
import forge.game.card.Card
import forge.game.combat.AttackConstraints

/**
 * Which creatures must attack, and whom, for an attack Forge accepts.
 *
 * Forge scores an attack by the requirements it breaks and accepts one that breaks no more
 * than its best legal attack does. A creature counts as required here only when that best
 * attack meets a requirement of it, so one that cannot attack, or could only by paying a
 * cost, is not named. This is the comparison Forge's `CombatExplainer` words for its own
 * players.
 */
internal class AttackRequirements(
    private val constraints: AttackConstraints,
    private val selection: Map<Card, GameEntity>,
) {
    private val best: Map<Card, GameEntity> = constraints.legalAttackers.left

    /** Creatures that must attack because one that does attack brings them along, and do not yet. */
    private val broughtAlong: Set<Card> = unmetCompanions(selection) - unmetCompanions(best)

    fun mustAttack(card: Card): Boolean = card in broughtAlong || ownViolations(card, null) > ownViolations(card, best[card])

    /** Whether attacking [defender] meets as much of what [card] is required to attack as the best attack does. */
    fun isMetBy(
        card: Card,
        defender: GameEntity,
    ): Boolean = ownViolations(card, defender) <= ownViolations(card, best[card])

    /** Creatures whose requirement the current selection breaks and the best attack meets. */
    fun unmet(): List<Card> =
        constraints.requirements.keys.filter { card ->
            card in broughtAlong || ownViolations(card, selection[card]) > ownViolations(card, best[card])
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
