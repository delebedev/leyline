package leyline.game.annotations

import leyline.bridge.types.EffectId
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.GrpId
import leyline.bridge.types.InstanceId
import leyline.game.codes.DetailKeys
import leyline.game.event.GameEvent
import leyline.game.state.SourcedContinuousLayer
import leyline.game.state.SourcedContinuousLayer.Layer
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo

/** Projects resolved effects from Forge's active layers, with separate IDs for type, stats and control. */
internal object SourcedContinuousEffects {
    data class Result(
        val transient: List<AnnotationInfo>,
        val persistent: List<AnnotationInfo>,
        val destroyed: List<Int>,
        val statTargets: Set<Int>,
        val controlledCards: Set<ForgeCardId>,
        val typeEffectIds: Set<Int>,
    )

    fun diff(
        ctx: AnnotationContext,
        resolvingSpells: Map<ForgeCardId, InstanceId>,
        previousRows: Collection<AnnotationInfo>,
    ): Result {
        val planner = ctx.effects.sourcedLayers
        val previous = planner.freeze().active
        val active = ctx.effectFacts.sourcedLayers
        if (previous.isEmpty() && active.isEmpty()) return Result(emptyList(), emptyList(), emptyList(), emptySet(), emptySet(), emptySet())
        val destroyed = planner.releaseMissing(active.mapTo(mutableSetOf()) { it.key })
        val oldRows = if (destroyed.isEmpty()) emptyMap() else previousRows.associateBy { it.detailInt(DetailKeys.EFFECT_ID) }
        val transient = mutableListOf<AnnotationInfo>()
        val persistent = mutableListOf<AnnotationInfo>()
        val statTargets = mutableSetOf<Int>()
        val controlledCards = mutableSetOf<ForgeCardId>()
        val typeEffectIds = mutableSetOf<Int>()
        val controlChanges =
            ctx.events
                .filterIsInstance<GameEvent.ControllerChanged>()
                .map { it.cardId }
                .toMutableSet()
        for ((key, id) in previous) {
            if (id !in destroyed) continue
            if (key.layer == Layer.Controller) controlledCards += key.target
            val oldRow = oldRows[id]
            val source = ctx.effects.sourcedLayerStackInstances.remove(id)
            transient += AnnotationBuilder.layeredEffectDestroyed(EffectId(id), source)
            if (key.layer.isStat) statTargets.addAll(oldRow?.affectedIdsList.orEmpty())
        }

        val resolutions = ctx.events.filterIsInstance<GameEvent.SpellResolved>().associateBy { it.abilityForgeId }
        for (observed in active) {
            val (key, source) = observed
            val allocation = planner.getOrAlloc(key)
            if (key.layer == Layer.Type || key.layer == Layer.Subtype) typeEffectIds += allocation.effectId
            if (!allocation.created) continue
            if (key.layer == Layer.Controller) controlledCards += key.target
            val id = EffectId(allocation.effectId)
            val target = ctx.frameIds.cardIid(key.target)
            val resolution = resolutions[source.resolvingAbilityId]
            val stack = resolvingInstance(ctx, source, resolvingSpells)
            if (stack != null) ctx.effects.sourcedLayerStackInstances[id.value] = stack
            val sourceObject =
                if (source.resolvingAbilityId == null) {
                    stack
                } else {
                    resolution?.sourceInstanceIdAtCast ?: source.originalInstanceId
                }
            val ability = resolution?.abilityGrpId?.takeIf { it != 0 }?.let(::GrpId) ?: source.abilityGrpId
            transient += AnnotationBuilder.layeredEffectCreated(id, stack)
            val changed = key.layer == Layer.Controller && controlChanges.remove(key.target)
            if (changed && stack != null) transient += AnnotationBuilder.controllerChanged(stack, target)
            if (key.layer.isStat) statTargets += target.value
            persistent += persistentRow(observed, target, id, sourceObject, ability)
        }
        return Result(transient, persistent, destroyed, statTargets, controlledCards, typeEffectIds)
    }

    private fun resolvingInstance(
        ctx: AnnotationContext,
        source: SourcedContinuousLayer.Source,
        resolvingSpells: Map<ForgeCardId, InstanceId>,
    ): InstanceId? =
        source.resolvingAbilityId?.let { ctx.frameIds.triggerStackAbilityIid(it) }
            ?: resolvingSpells[source.card]
            ?: source.originalInstanceId

    private fun persistentRow(
        observed: SourcedContinuousLayer,
        target: InstanceId,
        id: EffectId,
        source: InstanceId?,
        ability: GrpId?,
    ): AnnotationInfo =
        when (observed.key.layer) {
            Layer.Type, Layer.Subtype ->
                AnnotationBuilder.modifiedTypeLayeredEffect(target, id, source, ability, observed.temporaryCardTypes)
            Layer.Controller -> AnnotationBuilder.controllerChangedEffect(source ?: InstanceId(0), target, id, ability)
            Layer.Power, Layer.Toughness ->
                AnnotationBuilder.statLayeredEffect(
                    listOf(target),
                    id,
                    modifiesPower = observed.key.layer == Layer.Power,
                    modifiesToughness = observed.key.layer == Layer.Toughness,
                    source,
                    ability,
                )
        }

    private val Layer.isStat: Boolean
        get() = this == Layer.Power || this == Layer.Toughness
}
