package leyline.game.annotations

import leyline.bridge.types.EffectId
import leyline.bridge.types.GrpId
import leyline.bridge.types.InstanceId
import leyline.game.event.GameEvent
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo

internal object PermanentCopyEffects {
    data class Changes(
        val transient: List<AnnotationInfo>,
        val persistent: List<AnnotationInfo>,
        val destroyed: List<Int>,
    )

    fun diff(ctx: AnnotationContext): Changes {
        val lifecycle = ctx.effects.permanentCopies
        val live = mutableSetOf<Pair<Int, Long>>()
        val transient = mutableListOf<AnnotationInfo>()
        val persistent = mutableListOf<AnnotationInfo>()
        for (bound in ctx.snap.boundCards.values) {
            val copy = bound.snapshot.permanentCopy ?: continue
            val affected = ctx.frameIds.cardIid(bound.forgeCardId)
            val key = affected.value to copy.timestamp
            live.add(key)
            val allocation = lifecycle.getOrAlloc(key)
            if (!allocation.created) continue
            val effectId = EffectId(allocation.effectId)
            val resolution =
                ctx.events.filterIsInstance<GameEvent.SpellResolved>().lastOrNull {
                    it.cardId == copy.sourceCardId &&
                        !it.hasFizzled &&
                        (it.rootAbilityForgeId == copy.rootAbilityId || it.abilityForgeId == copy.rootAbilityId)
                }
            val source =
                resolution?.sourceInstanceIdAtCast
                    ?: ctx.snap.boundCards[copy.sourceCardId]
                        ?.snapshot
                        ?.takeIf { it.isOnBattlefield && !it.isFaceDown }
                        ?.let { ctx.frameIds.cardIid(copy.sourceCardId) }
            val resolvingIid = resolution?.let { InstanceId(ctx.stackAbilityIid(it.abilityForgeId, it.cardId)) }
            val sourceAbility = resolution?.abilityGrpId?.takeIf { it > 0 }?.let(::GrpId)
            transient.add(AnnotationBuilder.layeredEffectCreated(effectId, resolvingIid ?: source))
            persistent.add(AnnotationBuilder.copiedObject(affected, source, copy.copiedGrpId, effectId, sourceAbility))
        }
        val destroyed = lifecycle.releaseMissing(live)
        for (id in destroyed) transient.add(AnnotationBuilder.layeredEffectDestroyed(EffectId(id)))
        return Changes(transient, persistent, destroyed)
    }
}
