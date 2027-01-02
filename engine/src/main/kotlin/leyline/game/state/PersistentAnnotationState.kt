package leyline.game.state

import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.InstanceId
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo

/** Immutable persistent-annotation history owned by [ProjectionState]. */
data class PersistentAnnotationState(
    val activeAnnotations: Map<Int, AnnotationInfo>,
    val nextAnnotationId: Int,
    val nextPersistentId: Int,
    val nextCounterIdentity: Int = PersistentAnnotationStore.INITIAL_COUNTER_IDENTITY,
    val imprintDisplayIds: Set<Int> = emptySet(),
    val timedQualificationSources: TimedQualificationSources = TimedQualificationSources(),
    /** Installed layered grant rows omitted from the last public projection. */
    val suppressedGrantIds: Set<Int> = emptySet(),
) {
    companion object {
        val INITIAL: PersistentAnnotationState =
            PersistentAnnotationState(
                activeAnnotations = emptyMap(),
                nextAnnotationId = PersistentAnnotationStore.INITIAL_ANNOTATION_ID,
                nextPersistentId = PersistentAnnotationStore.INITIAL_PERSISTENT_ANNOTATION_ID,
            )
    }
}

data class TimedQualificationSources(
    /** Original source instance for each live Forge effect. */
    val effects: Map<ForgeCardId, InstanceId> = emptyMap(),
    /** Original battlefield parent per pending Forge trigger execution. */
    val triggerParents: Map<Int, InstanceId> = emptyMap(),
)
