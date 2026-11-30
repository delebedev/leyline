package leyline.game.annotations

import forge.game.card.Card
import forge.game.keyword.Keyword
import forge.game.player.Player

/**
 * A designation a player gets from a seat-owned count and keeps for the rest of the game.
 *
 * Each row names the keyword whose permanents publish the count, what the count measures,
 * and the designation Forge records on the player once the count reaches [threshold].
 * Forge owns the rules; the count is recomputed here only because the count row carries it.
 */
enum class SeatDesignation(
    val keyword: Keyword,
    val abilityWordName: String,
    val threshold: Int,
    val designationType: Int,
    val promptMessage: Int,
    /** Integer detail added to the count row while the player holds the designation. */
    val countDetail: String,
    private val counts: (Card) -> Boolean,
    private val heldBy: (Player) -> Boolean,
) {
    /** CR 702.131: ten or more permanents give the city's blessing. */
    CITYS_BLESSING(
        keyword = Keyword.ASCEND,
        abilityWordName = "Ascend",
        threshold = 10,
        designationType = AnnotationConstants.DESIGNATION_TYPE_CITYS_BLESSING,
        promptMessage = 126,
        countDetail = "City's Blessing",
        counts = { true },
        heldBy = Player::hasBlessing,
    ),

    /** CR 702.195: three or more artifacts, legendaries and/or Sagas give an enduring story. */
    ENDURING_STORY(
        keyword = Keyword.STORIED,
        abilityWordName = "Storied",
        threshold = 3,
        designationType = AnnotationConstants.DESIGNATION_TYPE_ENDURING_STORY,
        promptMessage = 186,
        countDetail = "Enduring Story",
        counts = Card::isHistoric,
        heldBy = Player::hasEnduringStory,
    ),
    ;

    fun isHeldBy(player: Player): Boolean = heldBy(player)

    /** The count row's `value`: permanents [player] controls that this designation counts. */
    fun countFor(
        player: Player,
        battlefield: List<Card>,
    ): Int = battlefield.count { it.controller == player && !it.isPhasedOut && counts(it) }

    companion object {
        val designationTypes: Set<Int> = entries.mapTo(hashSetOf()) { it.designationType }
        val abilityWordNames: Set<String> = entries.mapTo(hashSetOf()) { it.abilityWordName }

        fun heldBy(player: Player): Set<SeatDesignation> = entries.filterTo(linkedSetOf()) { it.isHeldBy(player) }
    }
}
