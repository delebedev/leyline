package leyline.bridge.handoff

import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.SeatId

sealed interface DistributionTargetRef {
    data class Card(
        val id: ForgeCardId,
    ) : DistributionTargetRef

    data class Player(
        val id: SeatId,
    ) : DistributionTargetRef
}

/**
 * Exact target identity and ordering recorded before a divided allocation prompt.
 *
 * [sourceIsCard] names the source by its card (a spell, or the card whose effect divides a
 * prevention shield) instead of its ability on the stack. A [duringResolution] division
 * happens while an effect applies, so it cannot be cancelled or undone. A division that is not
 * [cancellable] belongs to a triggered ability, which must go on the stack. [maxPerTarget] caps a
 * target's share, such as a shield share at the damage its recipient takes.
 */
data class DistributionWindowValue(
    val kind: DistributionRouteKind,
    val targets: List<DistributionTargetRef>,
    val amount: Int,
    val minPerTarget: Int,
    val sourceForgeCardId: Int,
    val sourceForgeAbilityId: Int,
    val sourceIsCard: Boolean,
    val duringResolution: Boolean = false,
    val cancellable: Boolean = !duringResolution,
    val maxPerTarget: Map<DistributionTargetRef, Int>? = null,
) {
    init {
        require(targets.isNotEmpty()) { "Distribution requires a target" }
        require(minPerTarget >= 0) { "Distribution requires a non-negative minimum" }
        require(amount.toLong() >= minPerTarget.toLong() * targets.size) {
            "Distribution amount must cover the minimum for every target"
        }
        require(targets.distinct().size == targets.size) { "Distribution targets must be distinct" }
        require(maxPerTarget == null || (maxPerTarget.keys == targets.toSet() && maxPerTarget.values.sum() > amount)) {
            "A capped distribution must cap every target and leave a choice"
        }
    }

    fun maxFor(target: DistributionTargetRef): Int = maxPerTarget?.getValue(target) ?: amount

    /** An even split in target order; a share above its cap passes to the next targets with room. */
    fun fallback(): DistributionInteractionResult {
        val base = amount / targets.size
        val remainder = amount % targets.size
        val shares =
            targets
                .mapIndexed { index, target ->
                    target to
                        minOf(
                            maxFor(target),
                            base +
                                if (index <
                                    remainder
                                ) {
                                    1
                                } else {
                                    0
                                },
                        )
                }.toMap()
                .toMutableMap()
        var left = amount - shares.values.sum()
        for (target in targets) {
            val extra = minOf(left, maxFor(target) - shares.getValue(target))
            shares[target] = shares.getValue(target) + extra
            left -= extra
        }
        return DistributionInteractionResult(shares, timedOut = true)
    }
}

data class DistributionInteractionResult(
    val amounts: Map<DistributionTargetRef, Int>,
    val timedOut: Boolean = false,
    val cancelled: Boolean = false,
)

class DistributionInteractionTimeoutException : RuntimeException("Distribution interaction timed out")

interface DistributionInteractionRuntime {
    fun awaitDistribution(
        window: DistributionWindowValue,
        timeoutMs: Long?,
    ): DistributionInteractionResult
}

data class PublishedDistributionInteraction(
    val interactionId: String,
    val gameStateId: Int,
    val kind: DistributionRouteKind,
)
