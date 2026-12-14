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
    val productionBeforePaymentByOriginalInstanceId: Map<Int, GameEvent.ManaAbilityActivated>,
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
            if (sacrifices.isEmpty()) return SacrificeManaPlan(emptyMap(), emptyMap())
            val sacrificesBySource =
                events
                    .withIndex()
                    .mapNotNull { (index, event) -> (event as? GameEvent.CardSacrificed)?.let { IndexedValue(index, it) } }
                    .groupBy { it.value.cardId }
            val claims = mutableMapOf<Int, SacrificeManaClaim>()
            val productionBeforePayment = mutableMapOf<Int, GameEvent.ManaAbilityActivated>()
            for ((source, sourceTransfers) in sacrifices.groupBy { it.forgeCardId }) {
                val sourceEvents = sacrificesBySource[source].orEmpty()
                // Collapsed snapshots can hide a transfer. Pair only unambiguous source lifetimes.
                if (sourceTransfers.size != sourceEvents.size) continue
                for ((ordinal, transfer) in sourceTransfers.withIndex()) {
                    val sacrifice = sourceEvents[ordinal]
                    val end = sourceEvents.getOrNull(ordinal + 1)?.index ?: events.size
                    val activation = activationAfter(sacrifice, end, events) ?: continue
                    val claim = claim(activation, end, events)
                    if (claim != null) {
                        claims[transfer.origId] = claim
                    } else if (activation.value.sacrificeTapsSource != null) {
                        productionBeforePayment[transfer.origId] = activation.value
                    }
                }
            }
            return SacrificeManaPlan(claims, productionBeforePayment)
        }

        private fun activationAfter(
            sacrifice: IndexedValue<GameEvent.CardSacrificed>,
            nextSacrifice: Int,
            events: List<GameEvent>,
        ): IndexedValue<GameEvent.ManaAbilityActivated>? {
            val source = sacrifice.value.cardId
            if (sacrifice.value.sourceCardId != source || !sacrifice.value.costPayment) return null
            return (sacrifice.index + 1 until nextSacrifice).firstNotNullOfOrNull { index ->
                val event = events[index] as? GameEvent.ManaAbilityActivated
                event?.takeIf { it.cardId == source }?.let { IndexedValue(index, it) }
            }
        }

        private fun claim(
            activation: IndexedValue<GameEvent.ManaAbilityActivated>,
            nextSacrifice: Int,
            events: List<GameEvent>,
        ): SacrificeManaClaim? {
            val source = activation.value.cardId
            val consumer = activation.value.paymentConsumer ?: return null
            val castIndex =
                (activation.index + 1 until nextSacrifice).firstOrNull { index ->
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
