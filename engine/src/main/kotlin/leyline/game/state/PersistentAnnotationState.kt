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
    /** Original stack identity for each live spell-created exile permission effect. */
    val exilePlaySourceIds: Map<ForgeCardId, InstanceId> = emptyMap(),
    /** Installed layered keyword grant rows omitted from the last public projection. */
    val suppressedKeywordGrantIds: Set<Int> = emptySet(),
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
