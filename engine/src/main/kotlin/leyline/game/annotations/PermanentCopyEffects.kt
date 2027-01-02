package leyline.game.annotations

import leyline.bridge.types.EffectId
import leyline.bridge.types.GrpId
import leyline.bridge.types.InstanceId
import leyline.game.event.GameEvent
import leyline.game.snapshot.PermanentCopy
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo

internal object PermanentCopyEffects {
    // uint32 system affector 4294967293, not a card or resolving stack instance.
    private val entryReplacementAffector = InstanceId(-3)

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
            val origin = copy.origin
            val attribution =
                when (origin) {
                    PermanentCopy.Origin.EntryReplacement -> Attribution(entryReplacementAffector, entryReplacementAffector, null)
                    is PermanentCopy.Origin.ResolvingAbility -> resolvingAttribution(ctx, origin)
                }
            transient.add(AnnotationBuilder.layeredEffectCreated(effectId, attribution.creationSource))
            persistent.add(
                AnnotationBuilder.copiedObject(affected, attribution.source, copy.copiedGrpId, effectId, attribution.ability),
            )
        }
        val destroyed = lifecycle.releaseMissing(live)
        for (id in destroyed) transient.add(AnnotationBuilder.layeredEffectDestroyed(EffectId(id)))
        return Changes(transient, persistent, destroyed)
    }

    private data class Attribution(
        val creationSource: InstanceId?,
        val source: InstanceId?,
        val ability: GrpId?,
    )

    private fun resolvingAttribution(
        ctx: AnnotationContext,
        origin: PermanentCopy.Origin.ResolvingAbility,
    ): Attribution {
        val resolution =
            ctx.events.filterIsInstance<GameEvent.SpellResolved>().lastOrNull { resolved ->
                resolved.cardId == origin.cardId &&
                    !resolved.hasFizzled &&
                    (
                        origin.rootId == resolved.rootAbilityForgeId ||
                            origin.rootId == resolved.abilityForgeId ||
                            origin.rootId == resolved.stackAbilityForgeId
                    )
            }
        // A triggered subability can match the wrapped trait; the published stack object is the wrapper.
        val resolvingIid = resolution?.let { InstanceId(ctx.stackAbilityIid(it.abilityForgeId, it.cardId)) }
        val lineage = resolvingIid?.let { ctx.editor.annotations.abilityAtFrameStart(it.value) }
        val source =
            resolution?.sourceInstanceIdAtCast
                ?: lineage?.sourceIidAtCreate?.let(::InstanceId)
                ?: ctx.snap.boundCards[origin.cardId]
                    ?.snapshot
                    ?.takeIf { it.isOnBattlefield && !it.isFaceDown }
                    ?.let { ctx.frameIds.cardIid(origin.cardId) }
        val ability = resolution?.abilityGrpId?.takeIf { it > 0 }?.let(::GrpId)
        return Attribution(resolvingIid ?: source, source, ability)
    }
}
