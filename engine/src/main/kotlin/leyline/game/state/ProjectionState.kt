package leyline.game.state

import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.InstanceId
import leyline.bridge.types.SeatId
import leyline.game.bundle.LogicalSequencePlanner
import leyline.game.bundle.LogicalSequenceState
import leyline.game.snapshot.EmblemSnapshot
import leyline.game.snapshot.GsmSnapshot
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage

/**
 * Complete protocol history for one match projection.
 *
 * Forge owns rules state. This value owns only history created by projection:
 * client identities, lifecycle journals, prior visible state, and cursors.
 * A compile attempt edits a private [Editor] and returns its frozen value.
 */
data class ProjectionState(
    val revision: Long = 0,
    val identities: InstanceIdRegistry.State = InstanceIdRegistry.initialState(),
    val effects: SyntheticEffectProjection = SyntheticEffectProjection.initial(),
    val revealProxies: RevealProxyTracker.State = RevealProxyTracker.State(emptyMap()),
    val opponentKnowledge: OpponentKnowledgeTracker.State = OpponentKnowledgeTracker.State(emptyMap()),
    val annotations: AnnotationProjectionState = AnnotationProjectionState(),
    val limboInstanceIds: Set<Int> = emptySet(),
    val protoZones: Map<Int, Int> = emptyMap(),
    val persistentAnnotations: PersistentAnnotationState = PersistentAnnotationState.INITIAL,
    val delayedTriggerHolders: Map<Int, HolderRecord> = emptyMap(),
    val transientTransferObjectIds: Set<InstanceId> = emptySet(),
    val tokenGrpIds: Map<Int, Int> = emptyMap(),
    val emblemLineage: Map<ForgeCardId, EmblemSnapshot> = emptyMap(),
    /** Instance ID of the spell or ability each token was created by, fixed when the token first appears. */
    val tokenParentInstanceIds: Map<ForgeCardId, Int> = emptyMap(),
    /** Cards shown on the stack only for a prompt while Forge holds them in no zone. */
    val promptOnlyCards: Set<ForgeCardId> = emptySet(),
    val viewerCursors: Map<SeatId, ViewerProjectionCursor> = emptyMap(),
    val sequence: LogicalSequenceState = LogicalSequenceState(),
) {
    fun editor(): Editor = Editor(this)

    class Editor internal constructor(
        private val prior: ProjectionState,
    ) {
        val identities = InstanceIdRegistry.Planner(prior.identities)
        val effects = SyntheticEffectProjection.Planner(prior.effects)
        val revealProxies = RevealProxyTracker.Planner(prior.revealProxies)
        val annotations = AnnotationProjectionState.Planner(prior.annotations)

        var opponentKnowledge: OpponentKnowledgeTracker.State = prior.opponentKnowledge
        val limboInstanceIds = prior.limboInstanceIds.toMutableSet()
        val protoZones = prior.protoZones.toMutableMap()
        var persistentAnnotations: PersistentAnnotationState = prior.persistentAnnotations
        val delayedTriggerHolders = prior.delayedTriggerHolders.toMutableMap()
        var transientTransferObjectIds = prior.transientTransferObjectIds
        val tokenGrpIds = prior.tokenGrpIds.toMutableMap()
        val emblemLineage = prior.emblemLineage.toMutableMap()
        val tokenParentInstanceIds = prior.tokenParentInstanceIds.toMutableMap()
        var promptOnlyCards: Set<ForgeCardId> = prior.promptOnlyCards
        val viewerCursors = prior.viewerCursors.toMutableMap()
        private val sequence = LogicalSequencePlanner(prior.sequence)

        fun resetIdentitiesForRedraw(forgeCardIds: Set<ForgeCardId>): List<InstanceId> = identities.retire(forgeCardIds)

        fun freeze(): ProjectionState =
            ProjectionState(
                revision = prior.revision + 1,
                identities = identities.freeze(),
                effects = effects.freeze(),
                revealProxies = revealProxies.freeze(),
                opponentKnowledge = opponentKnowledge,
                annotations = annotations.freeze(),
                limboInstanceIds = limboInstanceIds.toSet(),
                protoZones = protoZones.toMap(),
                persistentAnnotations =
                    persistentAnnotations.copy(
                        activeAnnotations = persistentAnnotations.activeAnnotations.toMap(),
                        imprintDisplayIds = persistentAnnotations.imprintDisplayIds.toSet(),
                        timedQualificationSources =
                            persistentAnnotations.timedQualificationSources.let {
                                TimedQualificationSources(it.effects.toMap(), it.triggerParents.toMap())
                            },
                        suppressedGrantIds = persistentAnnotations.suppressedGrantIds.toSet(),
                    ),
                delayedTriggerHolders = delayedTriggerHolders.toMap(),
                transientTransferObjectIds = transientTransferObjectIds.toSet(),
                tokenGrpIds = tokenGrpIds.toMap(),
                emblemLineage = emblemLineage.toMap(),
                tokenParentInstanceIds = tokenParentInstanceIds.toMap(),
                promptOnlyCards = promptOnlyCards,
                viewerCursors = viewerCursors.toMap(),
                sequence = sequence.snapshot(),
            )
    }

    companion object {
        fun initial(
            startInstanceId: Int = 100,
            sequence: LogicalSequenceState = LogicalSequenceState(),
        ): ProjectionState =
            ProjectionState(
                identities = InstanceIdRegistry.initialState(startInstanceId),
                sequence = sequence,
            )
    }
}

/** Viewer-specific committed state and one-shot submitted-target annotation state. */
data class ViewerProjectionCursor(
    val previousSnapshot: GsmSnapshot? = null,
    val fullState: GameStateMessage? = null,
    val pendingSubmittedTargets: PendingSubmittedTargets? = null,
)

enum class ProjectionViewerRole {
    Player,
    Observer,
    SeatObserver,

    ;

    val seesSeatPrivateCards: Boolean get() = this != Observer
}

/** Stable output feed and projection perspective for one registered viewer. */
data class ProjectionViewer(
    val seatId: SeatId,
    val role: ProjectionViewerRole,
)

data class PendingSubmittedTargets(
    val spellInstanceId: InstanceId,
    val casterSeatId: SeatId,
    val version: Long,
    /**
     * False while the ability is held only because its mode request staged it: the state
     * that consumes the hold announces no submitted targets until a target request sets this.
     */
    val targetsSubmitted: Boolean = true,
)

/** Shell work acknowledged only after the matching state transition installs. */
data class ProjectionAcknowledgements(
    val consumedEarthbendResolutionVersions: Set<Long> = emptySet(),
    val promptFacts: PromptFactConsumption = PromptFactConsumption(),
)

/** One tentative projection result. Installing it is one compare-and-set operation. */
data class ProjectionTransition(
    val expectedRevision: Long,
    val nextState: ProjectionState,
    val acknowledgements: ProjectionAcknowledgements = ProjectionAcknowledgements(),
)

class StaleProjectionTransitionException : IllegalStateException("Projection transition is stale; retry from the immutable frame input")
