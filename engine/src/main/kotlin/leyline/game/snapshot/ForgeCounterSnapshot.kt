package leyline.game.snapshot

import forge.game.GameEntity
import forge.game.card.CounterEnumType
import forge.game.card.CounterKeywordType
import leyline.game.codes.CounterTypes

/** Standing totals for counter types outside the native GRE enum. */
data class ForgeCounterSnapshot(
    val key: String,
    val name: String,
    val count: Int,
) {
    companion object {
        fun capture(entity: GameEntity): List<ForgeCounterSnapshot> =
            entity.counters
                .entrySet()
                .mapNotNull { entry ->
                    val type = entry.element
                    val name = CounterTypes.forgeName(type)
                    if (CounterTypes.counterTypeId(name) != 0) return@mapNotNull null
                    val key =
                        when (type) {
                            is CounterEnumType -> "enum:$name"
                            is CounterKeywordType -> "keyword:${type.keyword().original()}"
                            else -> "custom:$name"
                        }
                    ForgeCounterSnapshot(key, type.name, entry.count)
                }.sortedBy { it.key }
    }
}
