package leyline.game.annotations

import forge.game.card.Card
import forge.game.keyword.Keyword
import forge.game.player.Player

/**
 * Snapshot-time Forge reads for each [SeatDesignation]: the keyword whose permanents publish the
 * count, what the count measures, and whether Forge has given the player the designation.
 * Forge owns the rules; the count is recomputed here only because the count row carries it.
 */
object SeatDesignationRules {
    fun keyword(designation: SeatDesignation): Keyword =
        when (designation) {
            SeatDesignation.CITYS_BLESSING -> Keyword.ASCEND
            SeatDesignation.ENDURING_STORY -> Keyword.STORIED
        }

    fun isHeldBy(
        designation: SeatDesignation,
        player: Player,
    ): Boolean =
        when (designation) {
            SeatDesignation.CITYS_BLESSING -> player.hasBlessing()
            SeatDesignation.ENDURING_STORY -> player.hasEnduringStory()
        }

    /** Every designation [player] holds. */
    fun designationsOf(player: Player): Set<SeatDesignation> = SeatDesignation.entries.filterTo(linkedSetOf()) { isHeldBy(it, player) }

    /** The count row's `value`: permanents [player] controls that [designation] counts. */
    fun countFor(
        designation: SeatDesignation,
        player: Player,
        battlefield: List<Card>,
    ): Int = battlefield.count { it.controller == player && !it.isPhasedOut && counts(designation, it) }

    private fun counts(
        designation: SeatDesignation,
        card: Card,
    ): Boolean =
        when (designation) {
            SeatDesignation.CITYS_BLESSING -> true
            SeatDesignation.ENDURING_STORY -> card.isHistoric
        }
}
