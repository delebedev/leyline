package leyline.game.annotations

import leyline.game.event.GameEvent

/** Payment units owned by one sacrifice transfer, addressed in the ordered frame events. */
internal data class SacrificeManaClaim(
    val castEventIndex: Int,
    val unitIndices: Set<Int>,
)

/** Assigns cast payment units to the self-sacrificing activation that produced them. */
internal class SacrificeManaPlan private constructor(
    val byOriginalInstanceId: Map<Int, SacrificeManaClaim>,
) {
    val claimedUnitsByCastEvent: Map<Int, Set<Int>> =
        byOriginalInstanceId.values
            .groupBy { it.castEventIndex }
            .mapValues { (_, claims) -> claims.flatMapTo(mutableSetOf()) { it.unitIndices } }

    companion object {
        fun from(
            transfers: List<AppliedTransfer>,
            events: List<GameEvent>,
        ): SacrificeManaPlan {
            val sacrifices = transfers.filter { it.category == TransferCategory.Sacrifice && it.forgeCardId != null }
            if (sacrifices.isEmpty()) return SacrificeManaPlan(emptyMap())
            val sacrificesBySource =
                events
                    .withIndex()
                    .mapNotNull { (index, event) -> (event as? GameEvent.CardSacrificed)?.let { IndexedValue(index, it) } }
                    .groupBy { it.value.cardId }
            return SacrificeManaPlan(
                buildMap {
                    for ((source, sourceTransfers) in sacrifices.groupBy { it.forgeCardId }) {
                        val sourceEvents = sacrificesBySource[source].orEmpty()
                        // Collapsed snapshots can hide a transfer. Pair only unambiguous source lifetimes.
                        if (sourceTransfers.size != sourceEvents.size) continue
                        for ((ordinal, transfer) in sourceTransfers.withIndex()) {
                            val nextSacrifice = sourceEvents.getOrNull(ordinal + 1)?.index ?: events.size
                            val claim = claim(sourceEvents[ordinal], nextSacrifice, events)
                            if (claim != null) put(transfer.origId, claim)
                        }
                    }
                },
            )
        }

        private fun claim(
            sacrifice: IndexedValue<GameEvent.CardSacrificed>,
            nextSacrifice: Int,
            events: List<GameEvent>,
        ): SacrificeManaClaim? {
            val source = sacrifice.value.cardId
            if (sacrifice.value.sourceCardId != source || !sacrifice.value.costPayment) return null
            val activationIndex =
                (sacrifice.index + 1 until nextSacrifice).firstOrNull { index ->
                    val event = events[index]
                    event is GameEvent.ManaAbilityActivated && event.cardId == source
                } ?: return null
            val activation = events[activationIndex] as GameEvent.ManaAbilityActivated
            val consumer = activation.paymentConsumer ?: return null
            val castIndex =
                (activationIndex + 1 until nextSacrifice).firstOrNull { index ->
                    val event = events[index]
                    event is GameEvent.SpellCast &&
                        !event.isTrigger &&
                        event.cardId == consumer.cardId &&
                        event.rootAbilityForgeId == consumer.rootAbilityForgeId
                } ?: return null
            val cast = events[castIndex] as GameEvent.SpellCast
            val paidUnits =
                cast.manaPayments
                    .withIndex()
                    .filter { (_, unit) -> !unit.fromPool && unit.sourceCardId == source }
                    .mapTo(mutableSetOf()) { it.index }
            return paidUnits.takeUnless { it.isEmpty() }?.let { SacrificeManaClaim(castIndex, it) }
        }
    }
}
