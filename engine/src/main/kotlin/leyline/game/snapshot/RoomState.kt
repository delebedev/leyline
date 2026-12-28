package leyline.game.snapshot

import forge.card.CardStateName
import forge.game.card.Card
import leyline.game.data.CardRepository

/** A Room keeps the parent definition. Only the exposed title and printed rows vary. */
data class RoomState(
    val titleId: Int,
    val locked: Map<Door, List<Int>>,
) {
    enum class Door { Left, Right }

    companion object {
        fun capture(
            card: Card,
            parentId: Int,
            cards: CardRepository,
        ): RoomState? {
            val parent = cards.findByGrpId(parentId) ?: return null
            val locked = mutableMapOf<Door, List<Int>>()
            var title = if (card.unlockedRooms.isEmpty()) 0 else parent.titleId
            for (door in Door.entries) {
                val side = if (door == Door.Left) CardStateName.LeftSplit else CardStateName.RightSplit
                val name = card.getState(side)?.name ?: return null
                val faceId = cards.findLinkedFaceByName(parentId, name) ?: return null
                val face = cards.findByGrpId(faceId) ?: return null
                if (side !in card.unlockedRooms) {
                    locked[door] = face.abilityIds.map { it.first }
                } else if (card.unlockedRooms.size == 1) {
                    title = face.titleId
                }
            }
            return RoomState(title, locked)
        }
    }
}
