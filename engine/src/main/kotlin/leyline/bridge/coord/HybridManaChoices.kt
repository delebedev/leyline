package leyline.bridge.coord

import forge.card.mana.ManaCostShard
import forge.game.mana.ManaCostBeingPaid
import leyline.bridge.types.ManaColorMapping
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

/**
 * The player's per-symbol answers to `ManaType` rows applied to a cost: each two-generic hybrid symbol becomes its
 * colour or two generic, each Phyrexian symbol its colour or 2 life. The payment and the check that a combination can
 * be paid apply them the same way.
 */
internal object HybridManaChoices {
    data class LifePayment(
        val amount: Int = 0,
        val phyrexianCount: Int = 0,
        val explicit: Boolean = false,
    ) {
        operator fun plus(other: LifePayment) =
            LifePayment(amount + other.amount, phyrexianCount + other.phyrexianCount, explicit || other.explicit)
    }

    /** Rewrites [toPay]'s choice symbols by [choices], in payment order, and returns the life the choices pay. */
    fun apply(
        toPay: ManaCostBeingPaid,
        choices: List<ManaColor>,
        lifeForBlack: Boolean,
    ): LifePayment {
        val shards =
            toPay.getUnpaidShards().filter {
                it.isOr2Generic || it.isPhyrexian && it.isMonoColor || (it == ManaCostShard.BLACK && lifeForBlack)
            }
        var life = 0
        var phyrexianCount = 0
        for ((index, shard) in shards.withIndex()) {
            val coloredChoice = colorForTwoGenericShard(shard) ?: ManaColorMapping.paymentWireColor(shard)
            val choice = choices.getOrNull(index) ?: coloredChoice
            toPay.decreaseShard(shard, 1)
            when {
                choice == ManaColor.Phyrexian_afc9 && (shard.isPhyrexian || lifeForBlack && shard == ManaCostShard.BLACK) -> {
                    life += 2
                    if (shard.isPhyrexian) phyrexianCount++
                }
                choice == ManaColor.TwoGeneric && shard.isOr2Generic -> toPay.increaseGenericMana(2)
                else -> monoColorShard(choice)?.let { toPay.increaseShard(it, 1) }
            }
        }
        return LifePayment(life, phyrexianCount, shards.any { it.isPhyrexian || lifeForBlack && it == ManaCostShard.BLACK })
    }

    /** Puts answers given in prompt row order into payment order. */
    fun inPaymentOrder(
        promptChoices: List<ManaColor>,
        promptColors: List<ManaColor>,
        paymentColors: List<ManaColor>,
    ): List<ManaColor> {
        val used = BooleanArray(promptChoices.size)
        return paymentColors.map { paymentColor ->
            val promptIndex = promptColors.indices.firstOrNull { index -> !used[index] && promptColors[index] == paymentColor }
            if (promptIndex == null) {
                paymentColor
            } else {
                used[promptIndex] = true
                promptChoices.getOrNull(promptIndex) ?: paymentColor
            }
        }
    }

    private fun colorForTwoGenericShard(shard: ManaCostShard): ManaColor? {
        if (!shard.isMonoColor) return null
        return when {
            shard.isWhite -> ManaColor.White_afc9
            shard.isBlue -> ManaColor.Blue_afc9
            shard.isBlack -> ManaColor.Black_afc9
            shard.isRed -> ManaColor.Red_afc9
            shard.isGreen -> ManaColor.Green_afc9
            else -> null
        }
    }

    private fun monoColorShard(color: ManaColor): ManaCostShard? =
        when {
            color == ManaColor.White_afc9 -> ManaCostShard.WHITE
            color == ManaColor.Blue_afc9 -> ManaCostShard.BLUE
            color == ManaColor.Black_afc9 -> ManaCostShard.BLACK
            color == ManaColor.Red_afc9 -> ManaCostShard.RED
            color == ManaColor.Green_afc9 -> ManaCostShard.GREEN
            else -> null
        }
}
