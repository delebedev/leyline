package leyline.bridge.types

import forge.card.ColorSet
import wotc.mtgo.gre.external.messaging.Messages.CardType
import wotc.mtgo.gre.external.messaging.Messages.StaticList
import wotc.mtgo.gre.external.messaging.Messages.SubType

/** Arena static-list ids used by enum-domain SelectN prompts. */
object StaticChoiceIds {
    private val cardTypeByKey: Map<String, Int> =
        CardType
            .values()
            .filter { it.name != "UNRECOGNIZED" && it.number > 0 }
            .associate { normalize(it.name.substringBefore('_')) to it.number }

    private val subtypeByKey: Map<String, Int> =
        SubType
            .values()
            .asSequence()
            .filter { it.name != "UNRECOGNIZED" }
            .filter { it.number > 0 }
            .filterNot { it.name.startsWith("PlaceholderSubType") }
            .associateBy(
                keySelector = { normalize(it.name.substringBefore('_')) },
                valueTransform = { it.number },
            )

    fun colorIdForMask(mask: Byte): Int? = WubrgColorMapping.staticIdForMagicMask(mask)

    fun colorIdForName(name: String): Int? = WubrgColorMapping.staticIdForName(name)

    /** The list a color choice among [options] uses: Colors when all five are offered, else CardColors. */
    fun colorListFor(options: ColorSet): StaticList = if (options.isAllColors) StaticList.Colors else StaticList.CardColors

    fun parityIdForName(name: String): Int? =
        when (normalize(name)) {
            "even", "evens" -> 0
            "odd", "odds" -> 1
            else -> null
        }

    fun parityIdsForNames(labels: List<String>): List<Int>? {
        if (labels.size != 2) return null
        val ids = labels.map { parityIdForName(it) ?: return null }
        return ids.takeIf { it.toSet().size == 2 }
    }

    fun subtypeIdFor(typeName: String): Int? = subtypeByKey[normalize(typeName)]

    fun cardTypeIdFor(typeName: String): Int? = cardTypeByKey[normalize(typeName)]

    private fun normalize(value: String): String = value.filter { it.isLetterOrDigit() }.lowercase()
}
