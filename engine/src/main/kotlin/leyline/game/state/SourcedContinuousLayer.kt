package leyline.game.state

import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.GrpId
import leyline.bridge.types.InstanceId

/** One Forge layer on one battlefield incarnation. Multiple layers can come from one resolution. */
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
    )

    enum class Layer { Type, Subtype, Power, Toughness, Controller }

    data class Source(
        val card: ForgeCardId,
        val originalInstanceId: InstanceId?,
        val resolvingAbilityId: Int?,
        val abilityGrpId: GrpId?,
        val keepsTargetWhileTapped: Boolean,
    )
}
