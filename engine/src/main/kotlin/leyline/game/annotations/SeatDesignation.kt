package leyline.game.annotations

import leyline.game.mapping.PromptIds

/**
 * A designation a player gets from a seat-owned count and keeps for the rest of the game,
 * as the plain values the projection publishes.
 *
 * Which keyword publishes the count, what it counts and whether a player holds the
 * designation are read from Forge by [SeatDesignationRules] when the snapshot is taken.
 */
enum class SeatDesignation(
    /** `AbilityWordName` of the count row. */
    val abilityWordName: String,
    val threshold: Int,
    val designationType: Int,
    val promptMessage: Int,
    /** Integer detail added to the count row while the player holds the designation. */
    val countDetail: String,
) {
    /** CR 702.131: ten or more permanents give the city's blessing. */
    CITYS_BLESSING(
        abilityWordName = "Ascend",
        threshold = 10,
        designationType = AnnotationConstants.DESIGNATION_TYPE_CITYS_BLESSING,
        promptMessage = PromptIds.CITYS_BLESSING,
        countDetail = "City's Blessing",
    ),

    /** CR 702.195: three or more artifacts, legendaries and/or Sagas give an enduring story. */
    ENDURING_STORY(
        abilityWordName = "Storied",
        threshold = 3,
        designationType = AnnotationConstants.DESIGNATION_TYPE_ENDURING_STORY,
        promptMessage = PromptIds.ENDURING_STORY,
        countDetail = "Enduring Story",
    ),
    ;

    companion object {
        val designationTypes: Set<Int> = entries.mapTo(hashSetOf()) { it.designationType }
        val abilityWordNames: Set<String> = entries.mapTo(hashSetOf()) { it.abilityWordName }
    }
}
