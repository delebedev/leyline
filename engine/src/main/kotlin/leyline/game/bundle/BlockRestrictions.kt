package leyline.game.bundle

import forge.game.card.Card
import forge.game.combat.CombatUtil
import forge.game.player.Player
import forge.game.staticability.StaticAbilityBlockRestrict
import leyline.game.bundle.BlockRequirements.Warning
import wotc.mtgo.gre.external.messaging.Messages.BlockWarningType

/**
 * Which restrictions on [defender]'s blockers as a group a declaration with [blockers] breaks: a
 * creature that can't block without others, and a limit on how many creatures may block. Forge
 * answers for both. How many creatures an attacker needs is asked per attacker instead.
 */
internal class BlockRestrictions(
    private val defender: Player,
    private val blockers: List<Card>,
) {
    private val limit = StaticAbilityBlockRestrict.blockRestrictNum(defender)

    /** Whether any restriction applies to [creatures], the ones that could block, broken or not. */
    fun present(creatures: List<Card>): Boolean = limit < Int.MAX_VALUE || creatures.any { !mayBlockWith(it, listOf(it)) }

    /**
     * What the declaration breaks: each creature that needs other blockers, then each creature
     * over the limit. No warning type stands for the limit, so those carry the empty one.
     */
    fun warnings(): List<Warning> {
        // A team's block is judged as a whole once all its players have declared (CR 805.10d).
        val judgedAlone = !defender.game.rules.hasSharedTeamTurns()
        val needOthers = blockers.filter { judgedAlone && !mayBlockWith(it, blockers) }
        return needOthers.map { Warning(it, BlockWarningType.CannotBlockAlone) } +
            blockers.drop(limit).map { Warning(it, BlockWarningType.None_a071) }
    }

    private fun mayBlockWith(
        card: Card,
        others: List<Card>,
    ): Boolean = CombatUtil.validateBlockRestriction(card, others) == null
}
