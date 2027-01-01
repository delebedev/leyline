package leyline.game.mapping

import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.InstanceId
import leyline.bridge.types.SeatId
import leyline.bridge.types.StackAbilityKey
import leyline.game.annotations.AnnotationBuilder
import leyline.game.annotations.AnnotationContext
import leyline.game.annotations.AnnotationFrameFinalizer
import leyline.game.annotations.AnnotationOrderEnforcer
import leyline.game.annotations.AppliedTransfer
import leyline.game.annotations.FinalizedAnnotationFrame
import leyline.game.annotations.TransferAnnotations
import leyline.game.annotations.TransferCategory
import leyline.game.bundle.GsmFrame
import leyline.game.codes.DetailKeys
import leyline.game.event.GameEvent
import leyline.game.snapshot.CardSnapshot
import leyline.game.snapshot.GsmSnapshot
import leyline.game.snapshot.StackEntry
import leyline.game.snapshot.ZoneSnapshot
import leyline.game.state.InstanceIdRegistry
import leyline.game.state.PendingSubmittedTargets
import leyline.game.state.ProjectionAcknowledgements
import leyline.game.state.ProjectionOutput
import leyline.game.state.ProjectionState
import leyline.game.state.ProjectionTransition
import leyline.game.state.ProjectionViewerRole
import leyline.game.state.ViewerProjectionCursor
import leyline.game.state.ZoneHandoff
import leyline.game.state.ZoneHandoffProjection
import leyline.game.state.ZoneProjectionLifecycle
import wotc.mtgo.gre.external.messaging.Messages.ActionsAvailableReq
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GameObjectInfo
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.GameStateType
import wotc.mtgo.gre.external.messaging.Messages.GameStateUpdate
import wotc.mtgo.gre.external.messaging.Messages.Step
import wotc.mtgo.gre.external.messaging.Messages.Visibility
import wotc.mtgo.gre.external.messaging.Messages.ZoneInfo
import wotc.mtgo.gre.external.messaging.Messages.ZoneType

/** Finalizes one viewer's state projection as one tentative value transition. */
@Suppress("LargeClass") // Shared planning and per-view rendering are one cohesive projection lifecycle.
object StateProjectionCompiler {
    data class Result(
        val gsm: GameStateMessage,
        val projectionSnapshot: GsmSnapshot,
        val output: ProjectionOutput,
        val transition: ProjectionTransition,
        val objectRefreshInstanceIds: Set<Int>,
    )

    data class ViewerInput(
        val input: StateFrameInput,
        val intent: ViewerProjectionIntent = ViewerProjectionIntent.EMPTY,
        val actions: ActionsAvailableReq? = null,
        val decisionPending: Boolean = actions != null,
        val role: ProjectionViewerRole = ProjectionViewerRole.Player,
    )

    data class ViewerResult(
        val seatId: SeatId,
        val result: Result,
    )

    data class FoldResult(
        val viewers: List<ViewerResult>,
        val transition: ProjectionTransition,
    )

    fun compileOneViewer(
        environment: StateProjectionEnvironment,
        input: StateFrameInput,
        prior: ProjectionState,
        intent: ViewerProjectionIntent = ViewerProjectionIntent.EMPTY,
    ): Result = compileViewers(environment, prior, listOf(ViewerInput(input, intent))).viewers.single().result

    internal fun compileOneViewerWithActions(
        environment: StateProjectionEnvironment,
        input: StateFrameInput,
        prior: ProjectionState,
        intent: ViewerProjectionIntent = ViewerProjectionIntent.EMPTY,
        actions: ActionsAvailableReq,
    ): Result = compileViewers(environment, prior, listOf(ViewerInput(input, intent, actions))).viewers.single().result

    @Suppress("LongMethod") // Shared projection stages run in one transaction.
    fun compileViewers(
        environment: StateProjectionEnvironment,
        prior: ProjectionState,
        requested: List<ViewerInput>,
    ): FoldResult {
        require(requested.isNotEmpty()) { "Projection requires at least one viewer" }
        require(requested.map { it.input.viewingSeatId }.distinct().size == requested.size) { "Viewer seats must be unique" }
        val viewers = holdStagedActivations(prior, requested)
        val editor = prior.editor()
        val canonical =
            viewers.firstOrNull { viewer ->
                viewer.intent.supplements.any { it is ProjectionSupplement.SubmitPendingTargets }
            } ?: viewers.first()
        releaseEndedPromptOnlyCards(prior, viewers, canonical.input.snapshot.zones, editor)
        val stagedCanonical = stagePreStackAbilities(canonical.input, canonical.intent.supplements)
        aliasAdmittedStackAbilities(stagedCanonical, editor)
        val planned = StateMapper.planSharedDraft(stagedCanonical, environment, editor)
        projectPrivateCardPrompt(
            planned.gsm,
            stagedCanonical.snapshot,
            canonical.input.viewingSeatId,
            canonical.intent.privateCardPrompt,
            environment,
            editor,
        )
        val plannedOrder =
            projectOrder(
                planned.gsm,
                planned.projectionSnapshot,
                canonical.input.viewingSeatId,
                canonical.intent.orderPrompt,
                environment,
                editor,
            )
        val selectedOptions = projectSelectedCastOptions(canonical.intent.supplements, planned, editor)
        val supplementAnnotations = projectSupplements(canonical.input, prior, canonical.intent.supplements, planned, editor)
        val sagaIds =
            stagedCanonical.snapshot.objects
                .filterValues { it.isSaga }
                .keys
                .map { planned.idResolver.cardIid(it).value }
                .toSet()
        val finalized =
            finalizeAnnotations(
                plannedOrder.gsm.annotationsList + supplementAnnotations,
                plannedOrder.gsm.persistentAnnotationsList,
                supplementAnnotations.resolutionSourceOwners,
                sagaIds,
                planned.firstAnnotationId,
                stagedCanonical.previousSnapshot?.let { GsmFrame.from(it).step },
                editor.annotations,
            )
        val shared =
            planned.copy(
                gsm =
                    planned.gsm
                        .toBuilder()
                        .clearAnnotations()
                        .addAllPersistentAnnotations(selectedOptions)
                        .addAllAnnotations(finalized.annotations)
                        .build(),
                output =
                    planned.output.copy(
                        idReallocations = planned.output.idReallocations + plannedOrder.idReallocations,
                    ),
            )
        editor.persistentAnnotations =
            editor.persistentAnnotations.copy(
                nextAnnotationId = finalized.nextId,
            )

        val projected =
            viewers.map { viewer ->
                renderViewer(
                    viewer,
                    shared,
                    plannedOrder,
                    finalized.annotations,
                    supplementAnnotations.consumedSubmittedTargets,
                    environment,
                    prior,
                    editor,
                )
            }
        // An ended stack ability keeps no surrogate key, so the next activation of the same Forge
        // ability is announced as a new instance rather than the ended one returning from Limbo.
        // Keys of entries Forge's stack still carries stay bound until Forge drops the entry.
        val liveStackKeys =
            stagedCanonical.snapshot.stack.entries.mapTo(mutableSetOf()) { entry ->
                StackAbilityKey.of(entry.forgeAbilityId, entry.forgeCardId)
            }
        editor.identities.release(
            (editor.limboInstanceIds.map(::InstanceId) + shared.output.diffDeletedInstanceIds).toSet(),
        ) { it is StackAbilityKey && it !in liveStackKeys }
        editor.promptOnlyCards =
            (
                editor.promptOnlyCards +
                    canonical.intent.supplements
                        .filterIsInstance<ProjectionSupplement.PreStackSpell>()
                        .map { it.card.snapshot.forgeCardId }
            ).filterTo(mutableSetOf()) {
                canonical.input.snapshot.zones
                    .stagesOnStack(it)
            }
        val next = editor.freeze()
        val acknowledgements = mergeAcknowledgements(projected.map { it.second })
        val transition = ProjectionTransition(prior.revision, next, acknowledgements)
        return FoldResult(
            viewers =
                projected.map { (seatId, result) ->
                    ViewerResult(seatId, result.copy(transition = transition))
                },
            transition = transition,
        )
    }

    private fun mergeAcknowledgements(results: List<Result>): ProjectionAcknowledgements =
        results.fold(ProjectionAcknowledgements()) { accumulated, result ->
            ProjectionAcknowledgements(
                consumedEarthbendResolutionVersions =
                    accumulated.consumedEarthbendResolutionVersions + result.output.consumedEarthbendResolutionVersions,
                promptFacts = accumulated.promptFacts.merge(result.output.promptFactConsumption),
            )
        }

    private fun viewerRevealAnnotations(
        annotations: List<AnnotationInfo>,
        current: GameStateMessage,
        previous: GameStateMessage?,
    ): List<AnnotationInfo> {
        val visible = current.gameObjectsList.filter { it.type == GameObjectType.RevealedCard }.mapTo(mutableSetOf()) { it.instanceId }
        val previouslyVisible =
            previous
                ?.gameObjectsList
                .orEmpty()
                .filter {
                    it.type == GameObjectType.RevealedCard
                }.mapTo(mutableSetOf()) { it.instanceId }
        val faceDownGrpIds = current.gameObjectsList.filter { it.isFacedown }.associate { it.instanceId to it.grpId }
        return annotations
            .filter { annotation ->
                when {
                    AnnotationType.RevealedCardCreated in annotation.typeList -> annotation.affectedIdsList.all { it in visible }
                    AnnotationType.RevealedCardDeleted in annotation.typeList -> annotation.affectedIdsList.all { it in previouslyVisible }
                    else -> true
                }
            }.map { annotation -> withViewerResolutionGrpId(annotation, faceDownGrpIds) }
    }

    /** A face-down spell resolves under the identity its viewer sees (protocol: ResolutionStart.grpid). */
    private fun withViewerResolutionGrpId(
        annotation: AnnotationInfo,
        faceDownGrpIds: Map<Int, Int>,
    ): AnnotationInfo {
        if (annotation.typeList.none { it == AnnotationType.ResolutionStart || it == AnnotationType.ResolutionComplete }) return annotation
        val viewed = faceDownGrpIds[annotation.affectorId] ?: return annotation
        val index = annotation.detailsList.indexOfFirst { it.key == DetailKeys.GRPID }
        if (index < 0 || annotation.detailsList[index].valueInt32List == listOf(viewed)) return annotation
        return annotation
            .toBuilder()
            .setDetails(
                index,
                annotation.detailsList[index]
                    .toBuilder()
                    .clearValueInt32()
                    .addValueInt32(viewed),
            ).build()
    }

    @Suppress("LongParameterList")
    private fun renderViewer(
        viewer: ViewerInput,
        shared: StateMapper.Draft,
        plannedOrder: OrderResult,
        finalizedAnnotations: List<AnnotationInfo>,
        submittedTargetsConsumed: Boolean,
        environment: StateProjectionEnvironment,
        prior: ProjectionState,
        editor: ProjectionState.Editor,
    ): Pair<SeatId, Result> {
        val sharedViewerState =
            StateMapper.renderViewerFullState(
                shared,
                viewer.input.viewingSeatId,
                viewer.actions,
                viewer.role.seesSeatPrivateCards,
            )
        val visibleAnnotations =
            viewerRevealAnnotations(
                finalizedAnnotations,
                sharedViewerState,
                prior.viewerCursors[SeatId(viewer.input.viewingSeatId)]?.fullState,
            )
        val viewerAnnotations =
            if (
                submittedTargetsConsumed &&
                viewer.intent.supplements.none { it is ProjectionSupplement.SubmitPendingTargets }
            ) {
                visibleAnnotations.filterNot { AnnotationType.PlayerSubmittedTargets in it.typeList }
            } else {
                visibleAnnotations
            }
        val stagedInput = stagePreStackAbilities(viewer.input, viewer.intent.supplements)
        val projected =
            StateMapper.renderViewerDraft(
                shared,
                stagedInput,
                environment,
                prior,
                editor,
                viewer.actions,
                includePrivateObjects = viewer.role.seesSeatPrivateCards,
            )
        val rendered =
            if (viewer.decisionPending) {
                projected
            } else {
                projected.copy(
                    gsm =
                        projected.gsm
                            .toBuilder()
                            .setPendingMessageCount(0)
                            .build(),
                )
            }

        fun applyViewerOverlays(
            gsm: GameStateMessage,
            snapshot: GsmSnapshot,
        ): OrderResult {
            val annotated =
                gsm
                    .toBuilder()
                    .clearAnnotations()
                    .addAllAnnotations(viewerAnnotations)
                    .build()
            val privateOverlay =
                if (viewer.role == ProjectionViewerRole.Player) {
                    projectPrivateCardPrompt(
                        annotated,
                        stagedInput.snapshot,
                        viewer.input.viewingSeatId,
                        viewer.intent.privateCardPrompt,
                        environment,
                        editor,
                    )
                } else {
                    annotated
                }
            val orderOverlay =
                if (viewer.role == ProjectionViewerRole.Player) {
                    renderPlannedOrder(
                        privateOverlay,
                        snapshot,
                        viewer.input.viewingSeatId,
                        viewer.intent.orderPrompt,
                        plannedOrder,
                        environment,
                        editor,
                    )
                } else {
                    OrderResult(privateOverlay, snapshot)
                }
            return orderOverlay.copy(
                gsm =
                    orderOverlay.gsm
                        .toBuilder()
                        .clearAnnotations()
                        .addAllAnnotations(viewerAnnotations)
                        .build(),
            )
        }
        val finalizedOrderOverlay = applyViewerOverlays(rendered.gsm, rendered.projectionSnapshot)
        val fullState =
            applyViewerOverlays(
                sharedViewerState,
                rendered.projectionSnapshot,
            ).gsm
                .toBuilder()
                .setType(GameStateType.Full)
                .setGameStateId(finalizedOrderOverlay.gsm.gameStateId)
                .clearPrevGameStateId()
                .clearAnnotations()
                .clearActions()
                .clearDiffDeletedInstanceIds()
                .setPendingMessageCount(0)
                .setUpdate(GameStateUpdate.SendAndRecord)
                .build()
        val viewerSeatId = SeatId(viewer.input.viewingSeatId)
        val priorCursor = editor.viewerCursors[viewerSeatId] ?: ViewerProjectionCursor()
        val draft =
            rendered.copy(
                gsm =
                    retirePrivateZoneObjects(finalizedOrderOverlay.gsm, fullState, priorCursor.fullState, shared.gsm) {
                        inspectedLibraryTops(shared.projectionSnapshot, editor)
                    },
                projectionSnapshot = finalizedOrderOverlay.snapshot,
                output =
                    rendered.output.copy(
                        idReallocations = rendered.output.idReallocations + finalizedOrderOverlay.idReallocations,
                    ),
            )
        editor.viewerCursors[viewerSeatId] =
            priorCursor.copy(
                previousSnapshot = draft.projectionSnapshot,
                fullState = fullState,
                pendingSubmittedTargets =
                    if (
                        submittedTargetsConsumed &&
                        viewer.intent.supplements.any { it is ProjectionSupplement.SubmitPendingTargets }
                    ) {
                        null
                    } else {
                        priorCursor.pendingSubmittedTargets ?: stagedActivationHold(viewer, editor)
                    },
            )
        return viewerSeatId to
            Result(
                gsm = draft.gsm,
                projectionSnapshot = draft.projectionSnapshot,
                output = draft.output,
                transition = ProjectionTransition(prior.revision, prior),
                objectRefreshInstanceIds = draft.objectRefreshInstanceIds,
            )
    }

    /**
     * Publish hand visibility changes, hide a library card this viewer may no longer look at
     * while another seat still may,
     * and retire inaccessible companions for this viewer.
     */
    private fun retirePrivateZoneObjects(
        gsm: GameStateMessage,
        fullState: GameStateMessage,
        priorFullState: GameStateMessage?,
        neutralState: GameStateMessage,
        inspectedLibraryIds: () -> Set<Int>,
    ): GameStateMessage {
        if (gsm.type != GameStateType.Diff || priorFullState == null) return gsm
        val currentIds = fullState.gameObjectsList.mapTo(mutableSetOf()) { it.instanceId }
        val handZones = ZoneIds.hands
        val libraryZones = ZoneIds.libraries
        val currentHandIds =
            neutralState.zonesList
                .filter { it.zoneId in handZones }
                .flatMapTo(mutableSetOf()) { it.objectInstanceIdsList }
        val priorObjects = priorFullState.gameObjectsList.associateBy { it.instanceId }
        val privateExileParents =
            neutralState.gameObjectsList
                .filter { it.zoneId == ZoneIds.EXILE && it.isFacedown && it.visibility == Visibility.Private }
                .mapTo(mutableSetOf()) { it.instanceId }
        val emittedIds = gsm.gameObjectsList.mapTo(mutableSetOf()) { it.instanceId }
        val changedHandVisibility =
            fullState.gameObjectsList.filter { current ->
                val previous = priorObjects[current.instanceId]
                current.zoneId in handZones &&
                    current.instanceId !in emittedIds &&
                    previous != null &&
                    (current.visibility != previous.visibility || current.viewersList != previous.viewersList)
            }
        val hiddenHandObjects =
            priorFullState.gameObjectsList
                .filter {
                    it.visibility in setOf(Visibility.Private, Visibility.Public) &&
                        it.zoneId in handZones &&
                        it.instanceId in currentHandIds &&
                        it.instanceId !in currentIds
                }.map { ZoneMapper.hiddenCardObject(it.instanceId, it.zoneId, SeatId(it.ownerSeatId)) }
        // protocol: IdentityAndZones.look-withdrawn
        val inspectedTops by lazy(inspectedLibraryIds)
        val withdrawnLibraryLooks =
            priorFullState.gameObjectsList
                .filter {
                    it.visibility == Visibility.Private &&
                        it.parentId == 0 &&
                        it.zoneId in libraryZones &&
                        it.instanceId in inspectedTops &&
                        it.instanceId !in currentIds
                }.map { ZoneMapper.hiddenCardObject(it.instanceId, it.zoneId, SeatId(it.ownerSeatId)) }
        val retired =
            priorFullState.gameObjectsList
                .filter {
                    (
                        (
                            it.visibility in setOf(Visibility.Private, Visibility.Public) &&
                                it.zoneId in handZones &&
                                it.parentId != 0 &&
                                it.parentId in currentHandIds
                        ) ||
                            (
                                it.visibility == Visibility.Private &&
                                    it.parentId != 0 &&
                                    it.zoneId in ZoneIds.libraries
                            ) ||
                            (
                                it.zoneId == ZoneIds.EXILE &&
                                    it.parentId in privateExileParents
                            )
                    ) &&
                        it.instanceId !in currentIds
                }.map { it.instanceId }
        return gsm
            .toBuilder()
            .addAllGameObjects(changedHandVisibility + hiddenHandObjects + withdrawnLibraryLooks)
            .clearDiffDeletedInstanceIds()
            .addAllDiffDeletedInstanceIds((gsm.diffDeletedInstanceIdsList + retired).distinct())
            .build()
    }

    /**
     * Library top cards some seat may still look at. A top card nobody may look at any more is
     * withdrawn for every seat by ZoneMapper; this covers one seat losing a look another keeps.
     */
    private fun inspectedLibraryTops(
        snapshot: GsmSnapshot,
        editor: ProjectionState.Editor,
    ): Set<Int> =
        ZoneIds.libraries
            .mapNotNull { snapshot.zones[it]?.contents?.firstOrNull() }
            .filter {
                snapshot.objects[it]
                    ?.mayLookSeatIds
                    .orEmpty()
                    .isNotEmpty()
            }.mapNotNullTo(mutableSetOf()) { editor.identities.peek(it)?.value }

    private fun leyline.game.state.PromptFactConsumption.merge(
        next: leyline.game.state.PromptFactConsumption,
    ): leyline.game.state.PromptFactConsumption =
        leyline.game.state.PromptFactConsumption(
            choiceResults = choiceResults + next.choiceResults,
            staleReveals = staleReveals + next.staleReveals,
            convokePayments = convokePayments + next.convokePayments,
            collectEvidenceCosts = collectEvidenceCosts + next.collectEvidenceCosts,
            targetSpecs = targetSpecs + next.targetSpecs,
        )

    private fun finalizeAnnotations(
        annotations: List<AnnotationInfo>,
        persistentAnnotations: List<AnnotationInfo>,
        resolutionSourceOwners: Map<Int, Int>,
        sagaInstanceIds: Set<Int>,
        firstId: Int,
        previousStep: Step?,
        journal: leyline.game.state.AnnotationProjectionState.Planner,
    ): FinalizedAnnotationFrame {
        val ordered =
            AnnotationOrderEnforcer.enforce(annotations, previousStep, resolutionSourceOwners, sagaInstanceIds, persistentAnnotations)
        return AnnotationFrameFinalizer.numberOrdered(retainResolutionMarkers(ordered, journal), firstId)
    }

    /** A prompt may start resolution in an earlier frame than its effects and completion. */
    private fun retainResolutionMarkers(
        annotations: List<AnnotationInfo>,
        journal: leyline.game.state.AnnotationProjectionState.Planner,
    ): List<AnnotationInfo> =
        annotations.filter { annotation ->
            when {
                AnnotationType.ResolutionStart in annotation.typeList -> journal.startResolution(annotation.affectorId)
                AnnotationType.ResolutionComplete in annotation.typeList -> {
                    journal.completeResolution(annotation.affectorId)
                    true
                }
                else -> true
            }
        }

    private data class SupplementAnnotations(
        val annotations: List<wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo>,
        val consumedSubmittedTargets: Boolean,
        val resolutionSourceOwners: Map<Int, Int>,
    ) : List<wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo> by annotations

    private fun projectSelectedCastOptions(
        supplements: List<ProjectionSupplement>,
        draft: StateMapper.Draft,
        editor: ProjectionState.Editor,
    ): List<wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo> {
        val rows =
            supplements.filterIsInstance<ProjectionSupplement.SelectedCastOption>().map { option ->
                AnnotationBuilder.castingTimeOption(
                    draft.idResolver.cardIid(option.sourceForgeId),
                    wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionType.CastThroughAbility,
                    leyline.bridge.types.GrpId(option.alternateCostGrpId),
                    leyline.bridge.types.GrpId(option.castAbilityGrpId),
                )
            }
        val added = mutableListOf<wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo>()
        for (row in rows) {
            val state = editor.persistentAnnotations
            if (state.activeAnnotations.values.any { it.toBuilder().clearId().build() == row }) continue
            val numbered = row.toBuilder().setId(state.nextPersistentId).build()
            editor.persistentAnnotations =
                state.copy(
                    activeAnnotations = state.activeAnnotations + (numbered.id to numbered),
                    nextPersistentId = state.nextPersistentId + 1,
                )
            added += numbered
        }
        return added
    }

    /**
     * Whether [instanceId] was on the stack before this frame and is not after it, as when a cast is rolled
     * back after its targets were submitted. Its submitted-target fact then retires unannounced, since the
     * client cannot resolve the ended id. The planned draft has already moved [editor]'s zone map to this frame,
     * where an id that ended in it maps to Limbo, so only [prior] still records the stack.
     */
    private fun leftStack(
        instanceId: InstanceId,
        prior: ProjectionState,
        editor: ProjectionState.Editor,
    ): Boolean = prior.protoZones[instanceId.value] == ZoneIds.STACK && editor.protoZones[instanceId.value] != ZoneIds.STACK

    private fun projectSupplements(
        input: StateFrameInput,
        prior: ProjectionState,
        supplements: List<ProjectionSupplement>,
        draft: StateMapper.Draft,
        editor: ProjectionState.Editor,
    ): SupplementAnnotations {
        val annotations = mutableListOf<wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo>()
        var submittedTargetsConsumed = false
        val resolutionSourceOwners = mutableMapOf<Int, Int>()
        val frameIds = draft.idResolver
        for (supplement in supplements) {
            when (supplement) {
                is ProjectionSupplement.ResolutionStarted ->
                    appendResolutionStart(supplement.entry, frameIds, editor, annotations, resolutionSourceOwners)

                is ProjectionSupplement.LibraryArrangementStarted ->
                    input.snapshot.stack.resolvingEntry?.let { entry ->
                        appendLibraryArrangementStart(supplement, entry, frameIds, editor.annotations, annotations)
                    }

                ProjectionSupplement.PhaseTransition -> {
                    val frame = GsmFrame.from(input.snapshot)
                    val announced =
                        input.snapshot.phase.continuesStepOf(input.previousSnapshot?.phase) ||
                            input.events.events.any {
                                it is GameEvent.PhaseChanged && it.phase == frame.phase.number && it.step == frame.step.number
                            }
                    // protocol: PhaseOrStepModified.one-row-per-step
                    if (!announced) {
                        annotations +=
                            AnnotationBuilder.phaseOrStepModified(
                                input.snapshot.phase.activePlayer,
                                frame.phase.number,
                                frame.step.number,
                            )
                    }
                }

                is ProjectionSupplement.PlayerSelectingTargets -> {
                    val targetInstanceId =
                        supplement.stackAbilityForgeId
                            ?.let(frameIds::triggerStackAbilityIid)
                            ?: frameIds.cardIid(supplement.sourceForgeId)
                    annotations +=
                        AnnotationBuilder.playerSelectingTargets(
                            targetInstanceId,
                            supplement.seatId,
                        )
                }

                is ProjectionSupplement.ReserveTriggeredAbility ->
                    editor.identities.getOrAlloc(StackAbilityKey.FromAbility(supplement.forgeAbilityId))

                is ProjectionSupplement.SelectedCastOption,
                is ProjectionSupplement.PreStackAbility,
                is ProjectionSupplement.PreStackSpell,
                -> Unit

                is ProjectionSupplement.SubmitPendingTargets -> {
                    check(!submittedTargetsConsumed) { "Only one submitted-target fact may be consumed per viewer frame" }
                    val expected =
                        PendingSubmittedTargets(
                            supplement.spellInstanceId,
                            supplement.seatId,
                            supplement.version,
                        )
                    val pending = prior.viewerCursors[SeatId(input.viewingSeatId)]?.pendingSubmittedTargets
                    check(pending?.copy(targetsSubmitted = true) == expected) {
                        "Submitted-target fact does not match the prior viewer cursor"
                    }
                    if (pending.targetsSubmitted && !leftStack(supplement.spellInstanceId, prior, editor)) {
                        annotations += AnnotationBuilder.playerSubmittedTargets(supplement.spellInstanceId, supplement.seatId)
                    }
                    submittedTargetsConsumed = true
                }

                is ProjectionSupplement.StaticParityChoice -> {
                    val sourceId = frameIds.cardIid(supplement.sourceForgeId)
                    val sourceGrpId =
                        input.snapshot.boundCards
                            .getValue(supplement.sourceForgeId)
                            .snapshot.grpId
                    annotations += AnnotationBuilder.resolutionStart(sourceId, leyline.bridge.types.GrpId(sourceGrpId))
                    annotations +=
                        AnnotationBuilder.selectNDecoration(
                            sourceId,
                            optionIndex = 0,
                            affectedObjectIds = supplement.evenForgeIds.map(frameIds::cardIid),
                        )
                    annotations +=
                        AnnotationBuilder.selectNDecoration(
                            sourceId,
                            optionIndex = 1,
                            affectedObjectIds = supplement.oddForgeIds.map(frameIds::cardIid),
                        )
                }
            }
        }
        return SupplementAnnotations(annotations, submittedTargetsConsumed, resolutionSourceOwners.toMap())
    }

    private fun resolutionInstanceId(
        entry: leyline.game.snapshot.StackEntry,
        frameIds: FrameIdResolver,
    ): InstanceId = AnnotationContext.stackEntryIid(entry, frameIds)

    private fun appendResolutionStart(
        entry: leyline.game.snapshot.StackEntry,
        frameIds: FrameIdResolver,
        editor: ProjectionState.Editor,
        annotations: MutableList<AnnotationInfo>,
        resolutionSourceOwners: MutableMap<Int, Int>,
    ) {
        val instanceId = resolutionInstanceId(entry, frameIds)
        val identity = editor.annotations.ability(instanceId.value)
        val unresolved =
            if (entry.isSpell) {
                editor.protoZones[instanceId.value] == ZoneIds.STACK &&
                    editor.annotations.pendingSpellResolution(entry.forgeCardId, entry.sourceCardGrpId) == null
            } else {
                identity != null
            }
        if (!unresolved) return
        val grpId = if (entry.isSpell) entry.sourceCardGrpId else identity?.abilityGrpId ?: entry.grpId
        annotations += AnnotationBuilder.resolutionStart(instanceId, leyline.bridge.types.GrpId(grpId))
        if (!entry.isSpell) resolutionSourceOwners[frameIds.cardIid(entry.forgeCardId).value] = instanceId.value
    }

    private fun appendLibraryArrangementStart(
        supplement: ProjectionSupplement.LibraryArrangementStarted,
        entry: leyline.game.snapshot.StackEntry,
        frameIds: FrameIdResolver,
        journal: leyline.game.state.AnnotationProjectionState.Planner,
        annotations: MutableList<AnnotationInfo>,
    ) {
        val source = resolutionInstanceId(entry, frameIds)
        val startsHere = annotations.any { AnnotationType.ResolutionStart in it.typeList && it.affectorId == source.value }
        if ((startsHere || journal.isResolving(source)) && journal.startLibraryArrangement(supplement.seat, supplement.kind, source)) {
            annotations += AnnotationBuilder.libraryArrangement(supplement.kind, source, supplement.seat, finished = false)
        }
    }

    private data class OrderResult(
        val gsm: GameStateMessage,
        val snapshot: GsmSnapshot,
        val idReallocations: List<InstanceIdRegistry.IdReallocation> = emptyList(),
    )

    /**
     * A card shown on the stack only for a prompt (a token choosing what to copy as it enters)
     * that every viewer's state has since deleted ends there. When Forge then puts it in a zone
     * other than the stack, it enters as a new instance, never renamed from the deleted one.
     * A copied spell Forge puts on the stack is listed again under the id its prompts used.
     */
    private fun releaseEndedPromptOnlyCards(
        prior: ProjectionState,
        viewers: List<ViewerInput>,
        zones: Map<Int, ZoneSnapshot>,
        editor: ProjectionState.Editor,
    ) {
        val ended =
            editor.promptOnlyCards.filterTo(mutableSetOf()) { card ->
                val id = editor.identities.peek(card)?.value ?: return@filterTo false
                !zones.stagesOnStack(card) &&
                    zones[leyline.game.mapping.ZoneIds.STACK]?.contents?.contains(card) != true &&
                    viewers.all { viewer ->
                        prior.viewerCursors[SeatId(viewer.input.viewingSeatId)]
                            ?.fullState
                            ?.gameObjectsList
                            ?.none { it.instanceId == id } == true
                    }
            }
        if (ended.isEmpty()) return
        editor.identities.release(ended.mapNotNullTo(mutableSetOf()) { editor.identities.peek(it) }) { it in ended }
    }

    /** A pre-stack spell is staged on the client stack only while Forge holds it in no zone but Limbo. */
    private fun Map<Int, ZoneSnapshot>.stagesOnStack(card: ForgeCardId): Boolean =
        values.none { card in it.contents && it.id != leyline.game.mapping.ZoneIds.LIMBO }

    private fun stagePreStackAbilities(
        input: StateFrameInput,
        supplements: List<ProjectionSupplement>,
    ): StateFrameInput {
        val abilities = supplements.filterIsInstance<ProjectionSupplement.PreStackAbility>()
        val spells = supplements.filterIsInstance<ProjectionSupplement.PreStackSpell>()
        val reservations = supplements.filterIsInstance<ProjectionSupplement.ReserveTriggeredAbility>()
        if (abilities.isEmpty() && spells.isEmpty() && reservations.isEmpty()) return input

        var stack = input.snapshot.stack
        var zones = input.snapshot.zones
        var boundCards = input.snapshot.boundCards
        for (spell in spells) {
            val bound = spell.card
            val card = bound.snapshot
            if (!zones.stagesOnStack(card.forgeCardId)) continue
            if (stack.entries.none { it.forgeCardId == card.forgeCardId && it.isSpell }) {
                stack =
                    stack.withTop(
                        StackEntry(
                            forgeCardId = card.forgeCardId,
                            controller = card.controller,
                            owner = card.owner,
                            grpId = card.grpId,
                            sourceCardGrpId = card.grpId,
                            isSpell = true,
                            targets = emptyList(),
                        ),
                    )
            }
            boundCards = boundCards + (card.forgeCardId to bound)
            zones =
                zones.mapValues { (_, zone) ->
                    if (card.forgeCardId in zone.contents) zone.copy(contents = zone.contents - card.forgeCardId) else zone
                }
            val stackZone = checkNotNull(zones[leyline.game.mapping.ZoneIds.STACK])
            if (card.forgeCardId !in stackZone.contents) {
                zones = zones + (stackZone.id to stackZone.copy(contents = listOf(card.forgeCardId) + stackZone.contents))
            }
        }
        for (ability in abilities) {
            val existing = stack.entries.firstOrNull { it.forgeAbilityId == ability.forgeAbilityId }
            if (existing != null) {
                // A staged ability without a catalog row (0) makes no claim about the entry's row.
                check(
                    existing.forgeCardId == ability.sourceForgeCardId &&
                        (ability.abilityGrpId == 0 || existing.grpId == ability.abilityGrpId) &&
                        existing.sourceCardGrpId == ability.sourceCardGrpId &&
                        existing.owner == ability.ownerSeatId &&
                        existing.controller == ability.controllerSeatId &&
                        existing.targets == ability.targetForgeCardIds,
                ) { "Pre-stack ability conflicts with the existing frame entry" }
                continue
            }
            stack =
                stack.withTop(
                    StackEntry(
                        forgeCardId = ability.sourceForgeCardId,
                        controller = ability.controllerSeatId,
                        owner = ability.ownerSeatId,
                        grpId = ability.abilityGrpId,
                        sourceCardGrpId = ability.sourceCardGrpId,
                        isSpell = false,
                        isActivatedAbility = ability.isActivatedAbility,
                        targets = ability.targetForgeCardIds,
                        forgeAbilityId = ability.forgeAbilityId,
                    ),
                )
        }
        for (reservation in reservations) {
            if (stack.entries.any { it.forgeAbilityId == reservation.forgeAbilityId }) continue
            input.previousSnapshot
                ?.stack
                ?.entries
                ?.singleOrNull { it.forgeAbilityId == reservation.forgeAbilityId }
                ?.let { stack = stack.withTop(it) }
        }
        return input.copy(snapshot = input.snapshot.copy(zones = zones, boundCards = boundCards, stack = stack))
    }

    /**
     * An activated ability staged for its target request stays one stack object until Forge
     * admits it: every state between its target submission and the state that announces the
     * submission (cost choices, further target requests) keeps listing it under its staged
     * instance, so the admitted ability takes that instance over in
     * [aliasAdmittedStackAbilities]. A rolled-back activation is dropped by the state that
     * consumes the submission, as [leftStack] describes.
     */
    private fun holdStagedActivations(
        prior: ProjectionState,
        viewers: List<ViewerInput>,
    ): List<ViewerInput> {
        if (viewers.any { viewer -> viewer.intent.supplements.any { it is ProjectionSupplement.SubmitPendingTargets } }) return viewers
        val held =
            viewers
                .mapNotNull { viewer ->
                    val cursor = prior.viewerCursors[SeatId(viewer.input.viewingSeatId)] ?: return@mapNotNull null
                    val pending = cursor.pendingSubmittedTargets ?: return@mapNotNull null
                    cursor.previousSnapshot?.stack?.entries?.singleOrNull { entry ->
                        entry.isActivatedAbility &&
                            !entry.isSpell &&
                            entry.forgeAbilityId != 0 &&
                            prior.identities.keyToInstanceId[StackAbilityKey.FromAbility(entry.forgeAbilityId)] ==
                            pending.spellInstanceId
                    }
                }.distinctBy { it.forgeAbilityId }
        if (held.isEmpty()) return viewers
        return viewers.map { viewer ->
            val admitted =
                viewer.input.events.events
                    .filterIsInstance<GameEvent.SpellCast>()
                    .mapTo(mutableSetOf()) { it.rootAbilityForgeId }
            val reserved = held.filter { it.forgeAbilityId !in admitted }
            if (reserved.isEmpty()) return@map viewer
            viewer.copy(
                intent =
                    ViewerProjectionIntent.of(
                        viewer.intent.supplements + reserved.map { ProjectionSupplement.ReserveTriggeredAbility(it.forgeAbilityId) },
                        viewer.intent.privateCardPrompt,
                        viewer.intent.orderPrompt,
                    ),
            )
        }
    }

    /**
     * An activation its mode request staged is held like a submitted target from that request
     * on, so a cost choice after an untargeted mode keeps it listed; no targets are announced
     * for it unless a target request submits some.
     */
    private fun stagedActivationHold(
        viewer: ViewerInput,
        editor: ProjectionState.Editor,
    ): PendingSubmittedTargets? {
        // Only the player's cursor is handed the submission that ends the hold.
        if (viewer.role != ProjectionViewerRole.Player) return null
        val staged =
            viewer.intent.supplements
                .filterIsInstance<ProjectionSupplement.PreStackAbility>()
                .singleOrNull { it.holdUntilAdmitted } ?: return null
        val instanceId =
            editor.identities.peek(StackAbilityKey.FromAbility(staged.forgeAbilityId)) ?: return null
        return PendingSubmittedTargets(instanceId, staged.controllerSeatId, version = 1, targetsSubmitted = false)
    }

    private fun aliasAdmittedStackAbilities(
        input: StateFrameInput,
        editor: ProjectionState.Editor,
    ) {
        val priorEntries =
            input.previousSnapshot
                ?.stack
                ?.entries
                .orEmpty()
        if (priorEntries.isEmpty()) return
        for (event in input.events.events.filterIsInstance<GameEvent.SpellCast>()) {
            if (!event.isAbility || event.isTrigger || event.rootAbilityForgeId == 0) continue
            val admittedForgeIds =
                listOf(event.abilityForgeId, event.stackAbilityForgeId)
                    .filter { it != 0 }
                    .toSet()
            if (admittedForgeIds.isEmpty()) continue
            val admitted =
                input.snapshot.stack.entries.singleOrNull {
                    it.forgeCardId == event.cardId && it.forgeAbilityId in admittedForgeIds
                } ?: continue
            val prior =
                priorEntries.singleOrNull { it.forgeAbilityId == event.rootAbilityForgeId } ?: continue
            if (!prior.isActivatedAbility || prior.forgeCardId != admitted.forgeCardId) continue
            if (prior.forgeAbilityId == admitted.forgeAbilityId) continue
            editor.identities.alias(
                StackAbilityKey.FromAbility(prior.forgeAbilityId),
                StackAbilityKey.FromAbility(admitted.forgeAbilityId),
            )
        }
    }

    private fun projectPrivateCardPrompt(
        gsm: GameStateMessage,
        snapshot: GsmSnapshot,
        viewingSeatId: Int,
        prompt: PrivateCardPromptProjection?,
        environment: StateProjectionEnvironment,
        editor: ProjectionState.Editor,
    ): GameStateMessage {
        prompt ?: return gsm
        prompt.sourceKey?.let(editor.identities::getOrAlloc)
        prompt.candidateForgeIds.forEach(editor.identities::getOrAlloc)
        return exposePrivateCandidates(gsm, snapshot, prompt.candidateForgeIds, viewingSeatId, environment, editor)
    }

    private fun projectOrder(
        gsm: GameStateMessage,
        snapshot: GsmSnapshot,
        viewingSeatId: Int,
        order: OrderPromptProjection?,
        environment: StateProjectionEnvironment,
        editor: ProjectionState.Editor,
    ): OrderResult {
        order ?: return OrderResult(gsm, snapshot)
        order.candidateForgeIds.forEach(editor.identities::getOrAlloc)
        val move = order.move
        if (move == null) {
            return OrderResult(
                exposePrivateCandidates(gsm, snapshot, order.candidateForgeIds, viewingSeatId, environment, editor),
                snapshot,
            )
        }
        check(move.forgeCardIds == order.candidateForgeIds) {
            "Order move must describe the exact prompt candidate sequence"
        }
        val sourceZoneId = ZoneIds.handOf(move.seatId)
        val destinationZoneId = ZoneIds.libraryOf(move.seatId)
        val moved =
            move.forgeCardIds.map { forgeCardId ->
                MovedCard(forgeCardId, editor.identities.realloc(forgeCardId))
            }
        val stagedSnapshot = stagedOrderSnapshot(snapshot, move, sourceZoneId, destinationZoneId)
        val sourceId = order.sourceForgeId?.let(editor.identities::getOrAlloc) ?: InstanceId(0)
        val (stagedGsm, lifecycle) =
            stagedOrderGsm(
                gsm,
                snapshot,
                stagedSnapshot,
                move,
                moved,
                viewingSeatId,
                sourceId,
                environment,
                editor,
            )
        lifecycle.applyTo(editor)
        return OrderResult(stagedGsm, stagedSnapshot, moved.map { it.reallocation })
    }

    private fun renderPlannedOrder(
        gsm: GameStateMessage,
        snapshot: GsmSnapshot,
        viewingSeatId: Int,
        order: OrderPromptProjection?,
        planned: OrderResult,
        environment: StateProjectionEnvironment,
        editor: ProjectionState.Editor,
    ): OrderResult {
        order ?: return OrderResult(gsm, snapshot)
        val move = order.move
        if (move == null) {
            return OrderResult(
                exposePrivateCandidates(gsm, snapshot, order.candidateForgeIds, viewingSeatId, environment, editor),
                snapshot,
            )
        }
        val moved = order.candidateForgeIds.zip(planned.idReallocations).map { (forgeCardId, ids) -> MovedCard(forgeCardId, ids) }
        val sourceId = order.sourceForgeId?.let(editor.identities::getOrAlloc) ?: InstanceId(0)
        return OrderResult(
            stagedOrderGsm(
                gsm,
                snapshot,
                planned.snapshot,
                move,
                moved,
                viewingSeatId,
                sourceId,
                environment,
                editor,
            ).first,
            planned.snapshot,
            planned.idReallocations,
        )
    }

    private data class MovedCard(
        val forgeCardId: ForgeCardId,
        val reallocation: InstanceIdRegistry.IdReallocation,
    )

    private fun stagedOrderSnapshot(
        snapshot: GsmSnapshot,
        move: OrderZoneMoveFact,
        sourceZoneId: Int,
        destinationZoneId: Int,
    ): GsmSnapshot {
        val moved = move.forgeCardIds.toSet()
        val zones = snapshot.zones.toMutableMap()
        zones[sourceZoneId]?.let { source ->
            zones[sourceZoneId] = source.copy(contents = source.contents.filterNot { it in moved })
        }
        zones[destinationZoneId]?.let { destination ->
            val remaining = destination.contents.filterNot { it in moved }
            zones[destinationZoneId] =
                destination.copy(
                    contents = if (move.putOnTop) move.forgeCardIds + remaining else remaining + move.forgeCardIds,
                )
        }
        return snapshot.copy(zones = zones)
    }

    private fun stagedOrderGsm(
        gsm: GameStateMessage,
        snapshot: GsmSnapshot,
        stagedSnapshot: GsmSnapshot,
        move: OrderZoneMoveFact,
        moved: List<MovedCard>,
        viewingSeatId: Int,
        sourceId: InstanceId,
        environment: StateProjectionEnvironment,
        editor: ProjectionState.Editor,
    ): Pair<GameStateMessage, ZoneProjectionLifecycle> {
        val sourceZoneId = ZoneIds.handOf(move.seatId)
        val destinationZoneId = ZoneIds.libraryOf(move.seatId)
        val oldIds = moved.mapTo(mutableSetOf()) { it.reallocation.old.value }
        val newIds = moved.mapTo(mutableSetOf()) { it.reallocation.new.value }
        val originalIds = moved.associate { it.forgeCardId to it.reallocation.old }
        val replacementZones =
            listOfNotNull(
                stagedSnapshot.zones[sourceZoneId]?.let { zoneInfo(it, stagedSnapshot, editor, originalIds) },
                stagedSnapshot.zones[destinationZoneId]?.let { zoneInfo(it, stagedSnapshot, editor, originalIds) },
                limboZoneInfo(editor),
            )
        val projection =
            ZoneHandoffProjection(
                gsm.gameObjectsList.filterNot { it.instanceId in oldIds || it.instanceId in newIds },
                gsm.zonesList.filterNot { it.zoneId in setOf(sourceZoneId, destinationZoneId, ZoneIds.LIMBO) } + replacementZones,
            )
        val annotations = mutableListOf<AnnotationInfo>()
        for (movedCard in moved) {
            val handoff = ZoneHandoff.fromRealloc(movedCard.reallocation, destinationZoneId)
            val card = snapshot.objects[movedCard.forgeCardId]
            if (card == null) {
                projection.apply(handoff)
                continue
            }
            // Only the moving player sees the moved cards; other viewers get the zone move alone.
            if (viewingSeatId == move.seatId.value) {
                projection.objects.add(
                    orderObject(card, movedCard.reallocation.old, destinationZoneId, move.seatId.value, environment),
                )
                projection.applyRetainingObject(
                    handoff,
                    projection.objects.lastIndex,
                )
            } else {
                projection.apply(handoff)
            }
            annotations +=
                TransferAnnotations
                    .annotationsForTransfer(
                        AppliedTransfer(
                            origId = movedCard.reallocation.old.value,
                            newId = movedCard.reallocation.new.value,
                            category = TransferCategory.Put,
                            srcZoneId = sourceZoneId,
                            destZoneId = destinationZoneId,
                            forgeCardId = movedCard.forgeCardId,
                            grpId = card.grpId,
                            ownerSeatId = move.seatId.value,
                            affectorId = sourceId.value,
                        ),
                        move.seatId,
                    ).first
        }
        return gsm
            .toBuilder()
            .clearZones()
            .addAllZones(projection.zones.sortedBy { it.zoneId })
            .clearGameObjects()
            .addAllGameObjects(projection.objects)
            .addAllAnnotations(annotations)
            .build() to projection.lifecycle()
    }

    private fun exposePrivateCandidates(
        gsm: GameStateMessage,
        snapshot: GsmSnapshot,
        candidates: List<ForgeCardId>,
        viewingSeatId: Int,
        environment: StateProjectionEnvironment,
        editor: ProjectionState.Editor,
    ): GameStateMessage {
        val builder = gsm.toBuilder()
        val existing =
            builder.gameObjectsList
                .withIndex()
                .associate { (index, obj) -> obj.instanceId to index }
                .toMutableMap()
        for (forgeCardId in candidates) {
            if (snapshot.objects[forgeCardId] == null) continue
            val zone = snapshot.zones.values.firstOrNull { forgeCardId in it.contents } ?: continue
            val id = editor.identities.getOrAlloc(forgeCardId)
            val family = mutableListOf<GameObjectInfo>()
            ZoneMapper.addPlayerCardObjects(
                snapshot,
                forgeCardId,
                id.value,
                zone.id,
                zone.owner ?: leyline.bridge.types.SeatId(viewingSeatId),
                environment,
                editor.identities::getOrAlloc,
                Visibility.Private,
                "private candidate",
                family,
                viewers = setOf(viewingSeatId),
            )
            snapshot.boundCards[forgeCardId]?.let { bound ->
                family += LinkedFaceCompanionProjector.companions(bound.linkedFaces, family.first(), editor, environment)
            }
            for (objectInfo in family) {
                existing[objectInfo.instanceId]?.let { builder.setGameObjects(it, objectInfo) } ?: run {
                    existing[objectInfo.instanceId] = builder.gameObjectsCount
                    builder.addGameObjects(objectInfo)
                }
            }
        }
        return builder.build()
    }

    private fun zoneInfo(
        zone: ZoneSnapshot,
        snapshot: GsmSnapshot,
        editor: ProjectionState.Editor,
        originalIds: Map<ForgeCardId, InstanceId>,
    ): ZoneInfo {
        val builder =
            ZoneInfo
                .newBuilder()
                .setZoneId(zone.id)
                .setType(zone.type)
                .setVisibility(if (zone.type == ZoneType.Library) Visibility.Hidden else zone.visibility)
        zone.owner?.let { owner ->
            builder.ownerSeatId = owner.value
            if (zone.type == ZoneType.Hand) builder.addAllViewers(ZoneMapper.handZoneViewers(owner, snapshot, revealHand = false))
            if (zone.type == ZoneType.Sideboard) builder.addViewers(owner.value)
        }
        zone.contents.forEach { builder.addObjectInstanceIds((originalIds[it] ?: editor.identities.getOrAlloc(it)).value) }
        return builder.build()
    }

    private fun limboZoneInfo(editor: ProjectionState.Editor): ZoneInfo =
        ZoneInfo
            .newBuilder()
            .setZoneId(ZoneIds.LIMBO)
            .setType(ZoneType.Limbo)
            .setVisibility(Visibility.Public)
            .addAllObjectInstanceIds(editor.limboInstanceIds)
            .build()

    private fun orderObject(
        card: CardSnapshot,
        instanceId: InstanceId,
        zoneId: Int,
        ownerSeatId: Int,
        environment: StateProjectionEnvironment,
        viewerSeatId: Int = ownerSeatId,
    ): GameObjectInfo =
        ObjectMapper
            .buildFromSnapshot(
                cardSnap = card,
                instanceId = instanceId.value,
                zoneId = zoneId,
                ownerSeatId = ownerSeatId,
                cardProto = environment.cardProto,
                visibility = Visibility.Private,
            ).toBuilder()
            .addViewers(viewerSeatId)
            .build()
}
