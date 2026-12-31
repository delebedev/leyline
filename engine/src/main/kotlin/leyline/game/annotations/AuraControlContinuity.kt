package leyline.game.annotations

import leyline.bridge.types.ForgeCardId
import leyline.game.event.AttachmentTarget
import leyline.game.event.GameEvent
import leyline.game.state.AnnotationProjectionState
import leyline.game.state.EffectProjectionFacts.ControlAura
import leyline.game.state.SourcedContinuousLayer

/** Reconciles already-emitted control rows when a spell and a control Aura overlap. */
data class AuraControlContinuity(
    val active: List<ControlAura> = emptyList(),
    val retiredLegacyTargets: Set<ForgeCardId> = emptySet(),
    val quietReturns: Set<ForgeCardId> = emptySet(),
) {
    fun sourceOf(
        target: ForgeCardId,
        events: List<GameEvent>,
        resolvingCard: ForgeCardId?,
    ): ControlAura? =
        active.singleOrNull { aura ->
            aura.target == target &&
                (
                    aura.source == resolvingCard ||
                        events.any {
                            it is GameEvent.CardAttached && it.cardId == aura.source && it.target == AttachmentTarget.Permanent(target)
                        }
                )
        }

    companion object {
        internal fun observe(
            ctx: AnnotationContext,
            journal: AnnotationProjectionState.Planner,
        ): AuraControlContinuity {
            val active = ctx.effectFacts.controlAuras
            val previous = journal.overlappingControlAuras()
            if (active.isEmpty() && previous.isEmpty()) return AuraControlContinuity()

            val activeSpellTargets =
                ctx.effectFacts.sourcedLayers.mapNotNullTo(mutableSetOf()) { (key) ->
                    key.target.takeIf { key.layer == SourcedContinuousLayer.Layer.Controller }
                }
            journal.replaceOverlappingControlAuras(active.filterTo(mutableSetOf()) { it in previous || it.target in activeSpellTargets })
            val stopped = previous - active.toSet()
            val retiredLegacyTargets =
                journal.legacyControlLayers().filterValues { it.aura?.let(stopped::contains) == true }.keys
            val returnedToOwner =
                ctx.events
                    .filterIsInstance<GameEvent.ControllerChanged>()
                    .filter { ctx.snap.objects[it.cardId]?.owner == it.newControllerSeatId }
                    .mapTo(mutableSetOf()) { it.cardId }
            val quietReturns = stopped.mapTo(mutableSetOf()) { it.target }.intersect(returnedToOwner) - active.map { it.target }.toSet()
            return AuraControlContinuity(active, retiredLegacyTargets, quietReturns)
        }
    }
}
