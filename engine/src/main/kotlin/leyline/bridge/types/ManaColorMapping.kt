package leyline.bridge.types

import forge.card.ColorSet
import forge.card.mana.ManaCost
import forge.card.mana.ManaCostShard
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

/**
 * Single source of truth for Forge mana representation → client [ManaColor] mapping.
 *
 * Two entry points:
 * - [fromShard] — [ManaCostShard] enum (used by card cost derivation)
 * - [fromProduced] — string like "W", "G", "Any" (used by mana ability / action mapping)
 *
 * Also provides [deriveManaCost] for converting a Forge [forge.card.mana.ManaCost]
 * into the `List<Pair<ManaColor, Int>>` format used by [leyline.game.data.CardData].
 */
object ManaColorMapping {
    private val WUBRG_SHARDS =
        listOf(
            ManaCostShard.WHITE,
            ManaCostShard.BLUE,
            ManaCostShard.BLACK,
            ManaCostShard.RED,
            ManaCostShard.GREEN,
        )

    /** ManaCostShard → proto ManaColor. Only simple shards mapped; hybrids skipped. */
    val SHARD_MAP: Map<ManaCostShard, ManaColor> =
        mapOf(
            ManaCostShard.WHITE to ManaColor.White_afc9,
            ManaCostShard.BLUE to ManaColor.Blue_afc9,
            ManaCostShard.BLACK to ManaColor.Black_afc9,
            ManaCostShard.RED to ManaColor.Red_afc9,
            ManaCostShard.GREEN to ManaColor.Green_afc9,
            ManaCostShard.COLORLESS to ManaColor.Colorless_afc9,
            ManaCostShard.S to ManaColor.Snow_afc9,
            ManaCostShard.X to ManaColor.X,
        )

    /** Map Forge's produced-mana string (e.g. "G", "W", "Any") to proto ManaColor. */
    fun fromProduced(produced: String): ManaColor? =
        when (produced.uppercase().trim()) {
            "W" -> ManaColor.White_afc9
            "U" -> ManaColor.Blue_afc9
            "B" -> ManaColor.Black_afc9
            "R" -> ManaColor.Red_afc9
            "G" -> ManaColor.Green_afc9
            "C" -> ManaColor.Colorless_afc9
            "ANY" -> ManaColor.Generic
            else -> null
        }

    /** Two-colour hybrid shard → its two colours, in the symbol's printed order. */
    private val TWO_COLOR_HYBRID_MAP: Map<ManaCostShard, List<ManaColor>> =
        mapOf(
            ManaCostShard.WU to listOf(ManaColor.White_afc9, ManaColor.Blue_afc9),
            ManaCostShard.WB to listOf(ManaColor.White_afc9, ManaColor.Black_afc9),
            ManaCostShard.UB to listOf(ManaColor.Blue_afc9, ManaColor.Black_afc9),
            ManaCostShard.UR to listOf(ManaColor.Blue_afc9, ManaColor.Red_afc9),
            ManaCostShard.BR to listOf(ManaColor.Black_afc9, ManaColor.Red_afc9),
            ManaCostShard.BG to listOf(ManaColor.Black_afc9, ManaColor.Green_afc9),
            ManaCostShard.RW to listOf(ManaColor.Red_afc9, ManaColor.White_afc9),
            ManaCostShard.RG to listOf(ManaColor.Red_afc9, ManaColor.Green_afc9),
            ManaCostShard.GW to listOf(ManaColor.Green_afc9, ManaColor.White_afc9),
            ManaCostShard.GU to listOf(ManaColor.Green_afc9, ManaColor.Blue_afc9),
        )

    /** Map a [ManaCostShard] to proto ManaColor, or null if unmapped (hybrid, etc.). */
    fun fromShard(shard: ManaCostShard): ManaColor? = SHARD_MAP[shard]

    /** The two colours of a two-colour hybrid shard such as `{B/G}`, or null for any other shard. */
    fun fromTwoColorHybridShard(shard: ManaCostShard): List<ManaColor>? = TWO_COLOR_HYBRID_MAP[shard]

    /**
     * A Phyrexian shard's colours in the symbol's printed order followed by [ManaColor.Phyrexian_afc9]:
     * `{B/P}` is Black, Phyrexian and `{G/W/P}` is Green, White, Phyrexian. Null for any other shard.
     */
    fun fromPhyrexianShard(shard: ManaCostShard): List<ManaColor>? {
        if (!shard.isPhyrexian) return null
        return shard.toShortString().split("/").map { part ->
            if (part == "P") ManaColor.Phyrexian_afc9 else fromProduced(part)?.takeIf { it != ManaColor.Generic } ?: return null
        }
    }

    fun fromOrTwoGenericShard(shard: ManaCostShard): ManaColor? {
        if (!shard.isOr2Generic() || !shard.isMonoColor) return null
        return when {
            shard.isWhite -> ManaColor.White_afc9
            shard.isBlue -> ManaColor.Blue_afc9
            shard.isBlack -> ManaColor.Black_afc9
            shard.isRed -> ManaColor.Red_afc9
            shard.isGreen -> ManaColor.Green_afc9
            else -> null
        }
    }

    fun monoColorShard(color: ManaColor): ManaCostShard? =
        when {
            color == ManaColor.White_afc9 -> ManaCostShard.WHITE
            color == ManaColor.Blue_afc9 -> ManaCostShard.BLUE
            color == ManaColor.Black_afc9 -> ManaCostShard.BLACK
            color == ManaColor.Red_afc9 -> ManaCostShard.RED
            color == ManaColor.Green_afc9 -> ManaCostShard.GREEN
            else -> null
        }

    /** The colour a payer of [colors] pays [shard] with: a hybrid symbol takes the payer's first colour among its own. */
    fun paymentWireColor(
        shard: ManaCostShard,
        colors: ColorSet? = null,
    ): ManaColor =
        when {
            shard == ManaCostShard.WHITE -> ManaColor.White_afc9
            shard == ManaCostShard.BLUE -> ManaColor.Blue_afc9
            shard == ManaCostShard.BLACK -> ManaColor.Black_afc9
            shard == ManaCostShard.RED -> ManaColor.Red_afc9
            shard == ManaCostShard.GREEN -> ManaColor.Green_afc9
            else -> {
                val mask = shard.colorMask.toInt() and (colors?.color?.toInt() ?: 0)
                WUBRG_SHARDS.firstOrNull { it.colorMask.toInt() and mask != 0 }?.let(::paymentWireColor) ?: ManaColor.Colorless_afc9
            }
        }

    /** The symbols of [cost] counted, generic first, then in cost order: what a mana-source payment window shows. */
    fun paymentShardCounts(cost: ManaCost): List<Pair<ManaCostShard, Int>> =
        buildList {
            if (cost.genericCost > 0) add(ManaCostShard.GENERIC to cost.genericCost)
            cost.groupingBy { it }.eachCount().forEach { (shard, count) -> add(shard to count) }
        }

    /** The Forge cost of a window's [shardCounts]. */
    fun manaCostOf(shardCounts: List<Pair<ManaCostShard, Int>>): ManaCost =
        shardCounts
            .flatMap { (shard, count) -> if (shard == ManaCostShard.GENERIC) listOf("$count") else List(count) { shard.toShortString() } }
            .joinToString(" ")
            .let { if (it.isEmpty()) ManaCost.NO_COST else ManaCost(it) }

    /** The symbol whose requirement shows [colors]: the inverse of [requirementColors]. */
    fun shardForRequirement(colors: List<ManaColor>): ManaCostShard? =
        if (colors == listOf(ManaColor.Generic)) {
            ManaCostShard.GENERIC
        } else {
            ManaCostShard.entries.firstOrNull { it != ManaCostShard.GENERIC && requirementColors(it) == colors }
        }

    /** The client colours of one requirement for [shard], as a cast's payment shows it. */
    fun requirementColors(shard: ManaCostShard): List<ManaColor> =
        when {
            shard == ManaCostShard.GENERIC -> listOf(ManaColor.Generic)
            else ->
                fromTwoColorHybridShard(shard)
                    ?: fromPhyrexianShard(shard)
                    ?: fromOrTwoGenericShard(shard)?.let { listOf(ManaColor.TwoGeneric, it) }
                    ?: listOfNotNull(fromShard(shard))
        }

    fun colorCounts(cost: ManaCost): Map<ManaColor, Int> =
        buildMap {
            for (shard in cost) {
                val color = fromShard(shard) ?: continue
                put(color, getOrDefault(color, 0) + 1)
            }
        }

    fun deriveManaCostWithGenericLast(cost: ManaCost): List<Pair<ManaColor, Int>> {
        val result = colorCounts(cost).map { (color, count) -> color to count }.toMutableList()
        val generic = cost.genericCost
        if (generic > 0) result.add(ManaColor.Generic to generic)
        return result
    }

    /**
     * Derive `(ManaColor, count)` pairs from a Forge [ManaCost].
     * Shared by [PuzzleCardRegistrar] and test `CardDataDeriver`.
     */
    fun deriveManaCost(cost: ManaCost?): List<Pair<ManaColor, Int>> {
        if (cost == null || cost.isNoCost) return emptyList()
        val counts = mutableMapOf<ManaColor, Int>()
        val generic = cost.genericCost
        if (generic > 0) counts[ManaColor.Generic] = generic
        for ((color, count) in colorCounts(cost)) {
            counts.merge(color, count, Int::plus)
        }
        return counts.toList()
    }
}
