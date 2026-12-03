package leyline.bridge.handoff

import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.SeatId
import wotc.mtgo.gre.external.messaging.Messages.GroupingContext

data class GroupingCandidateValue(
    val originalOptionIndex: Int,
    val forgeCardId: ForgeCardId,
)

data class GroupingSourceValue(
    val hostCardId: ForgeCardId?,
    val forgeAbilityId: Int,
    val abilityOnStack: Boolean,
)

/** The kind of two-pile split, which selects the pile request's prompt and face-down marking. */
enum class PileSplit {
    /** Both piles face up, no more specific prompt. */
    Ordinary,

    /** All permanents a player controls. */
    PlayerPermanents,

    /** Pile 1 face down, pile 2 face up. */
    FaceDownAndFaceUp,
}

/** Immutable materialization input for one Scry, Surveil or two-pile grouping window. */
data class GroupingWindowValue(
    val context: GroupingContext,
    val candidates: List<GroupingCandidateValue>,
    val source: GroupingSourceValue?,
    val defaultOptionIndex: Int,
    val singleCardChoice: Boolean,
    val pileSplit: PileSplit = PileSplit.Ordinary,
)

data class PublishedGroupingInteraction(
    val interactionId: String,
    val gameStateId: Int,
    val context: GroupingContext,
)

data class GroupingArrangementValue(
    val seatId: SeatId,
    val context: GroupingContext,
    val topIds: List<Int>,
    val awayIds: List<Int>,
)
