package leyline.game.annotations

import leyline.bridge.types.ForgeCardId
import leyline.game.event.AttachmentTarget
import leyline.game.event.GameEvent
import leyline.game.state.AnnotationProjectionState
import leyline.game.state.EffectProjectionFacts.LegacyControlObservation
import leyline.game.state.SourcedContinuousLayer

/** Reconciles already-emitted control rows when a temporary spell and an earlier projection path overlap. */
data class LegacyControlContinuity(
    val active: List<LegacyControlObservation> = emptyList(),
    val introduced: List<LegacyControlObservation> = emptyList(),
    val retiredLegacyTargets: Set<ForgeCardId> = emptySet(),
    val quietReturns: Set<ForgeCardId> = emptySet(),
) {
    fun sourceOf(
        change: GameEvent.ControllerChanged,
        events: List<GameEvent>,
        resolvingCard: ForgeCardId?,
    ): LegacyControlObservation? =
        active.singleOrNull { observation ->
            observation.target == change.cardId &&
                (
                    observation.source == resolvingCard ||
                        events.any {
                            it is GameEvent.CardAttached &&
                                it.cardId == observation.source &&
                                it.target == AttachmentTarget.Permanent(change.cardId)
                        }
                )
        } ?: introduced.singleOrNull {
            it.target == change.cardId && it.initialController == change.newControllerSeatId
        }

    companion object {
        internal fun observe(
            ctx: AnnotationContext,
            journal: AnnotationProjectionState.Planner,
        ): LegacyControlContinuity {
            val active = ctx.effectFacts.legacyControlObservations
            val previous = journal.legacyControlObservations()
            if (active.isEmpty() && previous.isEmpty()) return LegacyControlContinuity()

            val activeSpellTargets =
                ctx.effectFacts.sourcedLayers.mapNotNullTo(mutableSetOf()) { (key) ->
                    key.target.takeIf { key.layer == SourcedContinuousLayer.Layer.Controller }
                }
            val current = active.associateWith { previous[it] == true || it.target in activeSpellTargets }
            journal.replaceLegacyControlObservations(current)
            val stopped = previous.filterValues { it }.keys - current.keys
            val retiredLegacyTargets =
                journal.legacyControlLayers().filterValues { it.observation?.let(stopped::contains) == true }.keys
            val returnedToOwner =
                ctx.events
                    .filterIsInstance<GameEvent.ControllerChanged>()
                    .filter { ctx.snap.objects[it.cardId]?.owner == it.newControllerSeatId }
                    .mapTo(mutableSetOf()) { it.cardId }
            val quietReturns = stopped.mapTo(mutableSetOf()) { it.target }.intersect(returnedToOwner) - active.map { it.target }.toSet()
            return LegacyControlContinuity(active, active.filterNot(previous::containsKey), retiredLegacyTargets, quietReturns)
        }
    }
}
