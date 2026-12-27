package leyline.bridge.coord

import forge.card.mana.ManaCostShard
import forge.game.mana.ManaCostBeingPaid
import leyline.bridge.types.ManaColorMapping
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

/**
 * The player's per-symbol answers to `ManaType` rows applied to a cost: each two-generic hybrid symbol becomes its
 * colour or two generic, each Phyrexian symbol a chosen colour or 2 life. The payment and the check that a combination can
 * be paid apply them the same way.
 */
internal object HybridManaChoices {
    data class LifePayment(
        val amount: Int = 0,
        val phyrexianCount: Int = 0,
        val explicit: Boolean = false,
    )

    /** Choices for one Forge shard, in the order shown to the player. */
    fun options(
        shard: ManaCostShard,
        lifeForBlack: Boolean,
    ): List<ManaColor>? {
        ManaColorMapping.fromOrTwoGenericShard(shard)?.let { return listOf(ManaColor.TwoGeneric, it) }
        ManaColorMapping.fromPhyrexianShard(shard)?.let { return if (shard.isMonoColor) it.asReversed() else it }
        return if (lifeForBlack && shard == ManaCostShard.BLACK) listOf(ManaColor.Phyrexian_afc9, ManaColor.Black_afc9) else null
    }

    /** Rewrites [toPay]'s choice symbols by [choices], in payment order, and returns the life the choices pay. */
    fun apply(
        toPay: ManaCostBeingPaid,
        choices: List<ManaColor>,
        lifeForBlack: Boolean,
    ): LifePayment {
        val shards =
            toPay.getUnpaidShards().mapNotNull { shard ->
                options(shard, lifeForBlack)?.let { shard to it }
            }
        var life = 0
        var phyrexianCount = 0
        for ((index, entry) in shards.withIndex()) {
            val (shard, options) = entry
            val choice =
                choices.getOrNull(index)?.takeIf { it in options }
                    ?: options.first { ManaColorMapping.monoColorShard(it) != null }
            toPay.decreaseShard(shard, 1)
            when {
                choice == ManaColor.Phyrexian_afc9 && (shard.isPhyrexian || lifeForBlack && shard == ManaCostShard.BLACK) -> {
                    life += 2
                    if (shard.isPhyrexian) phyrexianCount++
                }
                choice == ManaColor.TwoGeneric && shard.isOr2Generic -> toPay.increaseGenericMana(2)
                else -> ManaColorMapping.monoColorShard(choice)?.let { toPay.increaseShard(it, 1) }
            }
        }
        return LifePayment(life, phyrexianCount, shards.any { ManaColor.Phyrexian_afc9 in it.second })
    }
}
