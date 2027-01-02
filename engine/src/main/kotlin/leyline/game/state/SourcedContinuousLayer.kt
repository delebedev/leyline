package leyline.game.state

import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.GrpId
import leyline.bridge.types.InstanceId

/** One continuous contribution to one battlefield incarnation. */
data class SourcedContinuousLayer(
    val key: Key,
    val source: Source,
    val temporaryCardTypes: List<Int> = emptyList(),
) {
    data class Key(
        val target: ForgeCardId,
        val incarnation: Long,
        val timestamp: Long,
        val layer: Layer,
        val staticId: Long = 0,
        // A text change can replace a static's color operand without changing its Forge identity.
        val setColors: List<Int> = emptyList(),
    )

    enum class Layer { Type, Subtype, Power, Toughness, Controller, BaseStats, Color, Name }

    data class Source(
        val card: ForgeCardId,
        val originalInstanceId: InstanceId? = null,
        val resolvingAbilityId: Int? = null,
        val abilityGrpId: GrpId? = null,
        val keepsTargetWhileTapped: Boolean = false,
    )
}
