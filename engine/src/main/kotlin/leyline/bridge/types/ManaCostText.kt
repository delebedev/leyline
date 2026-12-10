package leyline.bridge.types

import forge.card.mana.ManaCostShard

object ManaCostText {
    fun clientText(cost: List<Pair<ManaCostShard, Int>>): String =
        cost.joinToString(separator = "") { (shard, count) ->
            when {
                shard == ManaCostShard.GENERIC -> "o$count"
                shard.toShortString().length == 1 -> "o${shard.toShortString()}".repeat(count)
                else -> "o(${shard.toShortString()})".repeat(count)
            }
        }
}
