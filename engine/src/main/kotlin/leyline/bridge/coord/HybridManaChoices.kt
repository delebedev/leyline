package leyline.bridge.coord

import forge.card.mana.ManaCostShard
import forge.game.cost.CostPayLife
import forge.game.mana.ManaCostBeingPaid
import forge.game.player.Player
import forge.game.spellability.SpellAbility
import leyline.bridge.handoff.HybridManaAnswer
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

    /**
     * Whether [player] can pay [amount] life for symbols of [ability]'s mana cost and still pay the life its cost names.
     * Forge pays the mana cost first and does not give that life back when a later part cannot be paid.
     */
    fun canPayLife(
        ability: SpellAbility,
        player: Player,
        amount: Int,
    ): Boolean {
        if (amount == 0) return true
        val named =
            ability.payCosts
                ?.costParts
                .orEmpty()
                .filterIsInstance<CostPayLife>()
                .sumOf { it.getAbilityAmount(ability) }
        return player.canPayLife(amount + named, false, ability)
    }

    /** Rewrites only answered symbols. A missing occurrence never falls back to a different symbol. */
    fun apply(
        toPay: ManaCostBeingPaid,
        choices: List<HybridManaAnswer>,
        lifeForBlack: Boolean,
    ): LifePayment? {
        val answers = choices.map { (key, choice) -> ManaCostShard.valueOf(key) to choice }
        val symbols = answers.groupingBy { it.first }.eachCount()
        if (symbols.any { (shard, count) -> toPay.getUnpaidShards(shard) < count }) return null
        if (answers.any { (shard, choice) -> choice !in options(shard, lifeForBlack).orEmpty() }) return null

        // Remove all matched occurrences before putting any replacements into the same cost.
        for ((shard, count) in symbols) toPay.decreaseShard(shard, count)

        var life = 0
        var phyrexianCount = 0
        for ((shard, choice) in answers) {
            when {
                choice == ManaColor.Phyrexian_afc9 -> {
                    life += 2
                    if (shard.isPhyrexian) phyrexianCount++
                }
                choice == ManaColor.TwoGeneric -> toPay.increaseGenericMana(2)
                else -> ManaColorMapping.monoColorShard(choice)?.let { toPay.increaseShard(it, 1) }
            }
        }
        return LifePayment(life, phyrexianCount, symbols.keys.any { it.isPhyrexian || it == ManaCostShard.BLACK })
    }
}
