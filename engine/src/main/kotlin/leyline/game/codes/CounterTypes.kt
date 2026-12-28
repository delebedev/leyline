package leyline.game.codes

import forge.game.card.CounterEnumType
import wotc.mtgo.gre.external.messaging.Messages.CounterType
import forge.game.card.CounterType as ForgeCounterType

/** Forge → proto [CounterType] name resolution. */
object CounterTypes {
    /** Enum-backed types use their constant name; keyword types use their title. */
    fun forgeName(type: ForgeCounterType): String = if (type is CounterEnumType) type.name else type.getName()

    private val forgeNameToProtoNumber: Map<String, Int> by lazy {
        val map = mutableMapOf<String, Int>()
        for (ct in CounterType.entries) {
            if (ct == CounterType.UNRECOGNIZED) continue
            val base = ct.name.removeSuffix("_a40e").uppercase()
            map[base] = ct.number
        }
        // Forge display names that differ from proto enum names
        map["+1/+1"] = CounterType.P1P1.number
        map["-1/-1"] = CounterType.M1M1.number
        map["LOYAL"] = CounterType.Loyalty_a40e.number
        map["PROM"] = CounterType.Promotion.number
        map
    }

    /** Resolve a Forge counter name to its proto [CounterType] number. Unknown names return 0. */
    fun counterTypeId(forgeName: String): Int =
        forgeNameToProtoNumber[forgeName.uppercase()]
            // Keyword counters carry the keyword title, such as "First Strike" for FirstStrike.
            ?: forgeNameToProtoNumber[forgeName.replace(" ", "").uppercase()]
            ?: 0
}
