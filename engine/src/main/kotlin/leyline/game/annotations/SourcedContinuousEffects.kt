package leyline.game.annotations

import leyline.bridge.types.EffectId
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.GrpId
import leyline.bridge.types.InstanceId
import leyline.game.codes.DetailKeys
import leyline.game.event.GameEvent
import leyline.game.mapping.ZoneIds
import leyline.game.state.SourcedContinuousLayer
import leyline.game.state.SourcedContinuousLayer.Layer
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo

/** Projects Forge's active continuous layers, retaining each contribution's identity until it ends. */
internal object SourcedContinuousEffects {
    data class Result(
        val transient: List<AnnotationInfo>,
        val persistent: List<AnnotationInfo>,
        val destroyed: List<Int>,
        val statTargets: Set<Int>,
        val controlledCards: Set<ForgeCardId>,
        val activeEffectIds: Set<Int>,
        val releasedControlCards: Set<ForgeCardId> = emptySet(),
        val targetSpecOwners: Map<Pair<Int, Int>, Int> = emptyMap(),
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
        val statTargets = mutableSetOf<Int>()
        val controlledCards = mutableSetOf<ForgeCardId>()
        val activeEffectIds = mutableSetOf<Int>()
        val transient = retire(ctx, previous.filterValues { it in destroyed }, previousRows, statTargets, controlledCards)
        val activeControllers = active.mapNotNullTo(mutableSetOf()) { (key) -> key.target.takeIf { key.layer == Layer.Controller } }
        val releasedControlCards = controlledCards - activeControllers
        val persistent = mutableListOf<AnnotationInfo>()
        val controlChanges =
            ctx.events
                .filterIsInstance<GameEvent.ControllerChanged>()
                .map { it.cardId }
                .toMutableSet()

        val resolutions = ctx.events.filterIsInstance<GameEvent.SpellResolved>().associateBy { it.abilityForgeId }
        for (observed in active) {
            val (key, source) = observed
            val allocation = planner.getOrAlloc(key)
            activeEffectIds += allocation.effectId
            if (!allocation.created) continue
            if (key.layer == Layer.Controller) controlledCards += key.target
            val id = EffectId(allocation.effectId)
            val target = ctx.frameIds.cardIid(key.target)
            val resolution = resolutions[source.resolvingAbilityId]
            val staticSource = if (key.staticId != 0L) ctx.frameIds.cardIid(source.card) else null
            val stack = if (staticSource == null) resolvingInstance(ctx, source, resolvingSpells) else null
            if (stack != null) ctx.effects.sourcedLayerStackInstances[id.value] = stack
            val sourceObject =
                if (source.resolvingAbilityId == null) {
                    stack
                } else {
                    resolution?.sourceInstanceIdAtCast ?: source.originalInstanceId
                }
            val ability = resolution?.abilityGrpId?.takeIf { it != 0 }?.let(::GrpId) ?: source.abilityGrpId
            transient += AnnotationBuilder.layeredEffectCreated(id, staticSource ?: stack)
            val changed = key.layer == Layer.Controller && controlChanges.remove(key.target)
            if (changed && stack != null) transient += AnnotationBuilder.controllerChanged(stack, target)
            if (key.layer.isStat) statTargets += target.value
            persistent += persistentRow(observed, target, id, staticSource ?: sourceObject, ability)
        }
        return Result(
            transient,
            persistent,
            destroyed,
            statTargets,
            controlledCards,
            activeEffectIds,
            releasedControlCards,
            targetSpecOwners(ctx, active),
        )
    }

    private fun retire(
        ctx: AnnotationContext,
        ended: Map<SourcedContinuousLayer.Key, Int>,
        previousRows: Collection<AnnotationInfo>,
        statTargets: MutableSet<Int>,
        controlledCards: MutableSet<ForgeCardId>,
    ): MutableList<AnnotationInfo> {
        val transient = mutableListOf<AnnotationInfo>()
        if (ended.isEmpty()) return transient
        val oldRows = previousRows.associateBy { it.detailInt(DetailKeys.EFFECT_ID) }
        val endedAnimations = linkedMapOf<InstanceId, InstanceId>()
        for ((key, id) in ended) {
            if (key.layer == Layer.Controller) controlledCards += key.target
            val oldRow = oldRows[id]
            val source = ctx.effects.sourcedLayerStackInstances.remove(id)
            val staticSource = oldRow?.affectorId?.takeIf { key.staticId != 0L && it != 0 }?.let(::InstanceId)
            transient += AnnotationBuilder.layeredEffectDestroyed(EffectId(id), staticSource ?: source)
            retiringAnimationSource(ctx, key, oldRow, source)?.let { (stack, card) -> endedAnimations[stack] = card }
            if (key.layer.isStat) statTargets.addAll(oldRow?.affectedIdsList.orEmpty())
        }
        for ((stack, card) in endedAnimations) {
            if (stack !in ctx.effects.sourcedLayerStackInstances.values) {
                transient += AnnotationBuilder.abilityInstanceDeleted(stack, card)
            }
        }
        return transient
    }

    private fun retiringAnimationSource(
        ctx: AnnotationContext,
        key: SourcedContinuousLayer.Key,
        row: AnnotationInfo?,
        stack: InstanceId?,
    ): Pair<InstanceId, InstanceId>? {
        if (stack == null || row == null || key.layer != Layer.Type) return null
        if (!row.detailsList.any { it.key == DetailKeys.TEMPORARY_CARD_TYPE } ||
            row.detailInt(DetailKeys.SOURCE_ABILITY_GRPID) == 0
        ) {
            return null
        }
        if (key.target !in
            ctx.snap.zones[ZoneIds.BATTLEFIELD]
                ?.contents
                .orEmpty()
        ) {
            return null
        }
        if (row.affectedIdsList.singleOrNull() != ctx.frameIds.cardIid(key.target).value) return null
        if (row.affectorId !in ctx.frameIds.battlefieldInstanceIds(ctx.snap)) return null
        return stack to InstanceId(row.affectorId)
    }

    /** The submitted stack group can remain as one standing single-target relationship. */
    private fun targetSpecOwners(
        ctx: AnnotationContext,
        active: List<SourcedContinuousLayer>,
    ): Map<Pair<Int, Int>, Int> {
        val ids =
            ctx.effects.sourcedLayers
                .freeze()
                .active
        return buildMap {
            for ((key, source) in active) {
                if (key.layer != Layer.Type || !source.keepsTargetWhileTapped) continue
                val stack = ctx.effects.sourcedLayerStackInstances[ids.getValue(key)] ?: continue
                val parent = source.originalInstanceId ?: continue
                val target = ctx.frameIds.cardIid(key.target)
                put(stack.value to target.value, parent.value)
            }
        }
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
            Layer.Name -> AnnotationBuilder.modifiedNameLayeredEffect(target, id, source)
            Layer.Color -> AnnotationBuilder.modifiedColorLayeredEffect(target, id, source, observed.key.setColors)
            Layer.Controller -> AnnotationBuilder.controllerChangedEffect(source ?: InstanceId(0), target, id, ability)
            Layer.Power, Layer.Toughness, Layer.BaseStats ->
                AnnotationBuilder.statLayeredEffect(
                    listOf(target),
                    id,
                    modifiesPower = observed.key.layer != Layer.Toughness,
                    modifiesToughness = observed.key.layer != Layer.Power,
                    source,
                    ability,
                )
        }

    private val Layer.isStat: Boolean
        get() = this == Layer.Power || this == Layer.Toughness || this == Layer.BaseStats
}
