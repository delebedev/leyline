package leyline.game.bundle

import leyline.bridge.handoff.BlockingInteraction
import leyline.bridge.handoff.CommanderReturnPromptContext
import leyline.bridge.handoff.CommanderZone
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.GrpId
import leyline.bridge.types.InstanceId
import leyline.bridge.types.SeatId
import leyline.bridge.types.StackAbilityKey
import leyline.bridge.types.opponent
import leyline.game.annotations.AnnotationBuilder
import leyline.game.codes.DetailKeys
import leyline.game.data.CardData
import leyline.game.data.CardProtoBuilder
import leyline.game.data.KeywordAbilityIds
import leyline.game.mapping.ActionMapper
import leyline.game.mapping.ObjectMapper
import leyline.game.mapping.PlayerMapper
import leyline.game.mapping.PromptChoices
import leyline.game.mapping.PromptIds
import leyline.game.mapping.ZoneIds
import leyline.game.snapshot.GsmSnapshot
import leyline.game.state.ProjectionState
import leyline.game.state.ProjectionTransition
import wotc.mtgo.gre.external.messaging.Messages.*

/** Value-oriented message/state preparation for coordinator-owned blocking interactions. */
internal class BlockingInteractionMaterializer(
    private val seatId: Int,
) {
    data class Prepared(
        val bundle: BundleBuilder.BundleResult,
        val transition: ProjectionTransition?,
        val closesPlaybackFrame: Boolean = false,
    )

    private fun optionalPrompt(
        interaction: BlockingInteraction.Optional,
        sourceId: Int,
        promptCardId: Int?,
    ): Prompt? {
        // An action without a prompt of its own sends none; the client shows the ability's text.
        val promptId = interaction.customPromptId ?: return null
        return Prompt
            .newBuilder()
            .setPromptId(promptId)
            .addParameters(cardIdPromptParameter(sourceId))
            .apply {
                // The count or card a prompt's text names, such as "Draw {2, Number} cards?", is its second parameter.
                (interaction.promptNumber ?: promptCardId)?.let { addParameters(cardIdPromptParameter(it)) }
            }.build()
    }

    // protocol: OptionalActionMessage.recipient. The recipient is the card the prompt names; a prompt
    // that names a count has no prompt card.
    private fun optionalMessage(
        sourceId: Int,
        promptCardId: Int?,
    ): OptionalActionMessage =
        OptionalActionMessage
            .newBuilder()
            .setSourceId(sourceId)
            .apply { promptCardId?.let { addRecipientIds(it) } }
            .build()

    fun generalOptional(
        prior: ProjectionState,
        counter: LogicalSequencePlanner,
        interaction: BlockingInteraction.Optional,
    ): Prepared {
        require(interaction.freeCast == null) { "Free-cast interactions require a state snapshot" }
        return editProjection(prior) { editor ->
            val sourceId =
                interaction.sourceId?.let { editor.identities.getOrAlloc(it).value }
                    ?: error("Optional interaction requires a source")
            val abilityId =
                interaction.sourceAbilityForgeId?.let {
                    editor.identities.peek(StackAbilityKey.FromAbility(it))?.value
                }
            val promptCardId = interaction.promptCardId?.let { editor.identities.getOrAlloc(it).value }
            val optional = optionalMessage(abilityId ?: sourceId, promptCardId)
            val prompt = optionalPrompt(interaction, sourceId, promptCardId)
            val gameStateId = counter.nextGsId()
            val pending = pendingRequestState(gameStateId)
            BundleBuilder.BundleResult(
                listOf(
                    makeGRE(GREMessageType.GameStateMessage_695e, gameStateId, counter.nextMsgId()) { it.gameStateMessage = pending },
                    makeGRE(GREMessageType.OptionalActionMessage_695e, gameStateId, counter.nextMsgId()) {
                        it.optionalActionMessage = optional
                        prompt?.let { p -> it.prompt = p }
                        it.allowCancel = AllowCancel.No_a526
                    },
                ),
                actionGameStateId = gameStateId,
            )
        }
    }

    /** The opening-hand actions request, with its state. */
    fun openingHandActions(
        prior: ProjectionState,
        counter: LogicalSequencePlanner,
        offers: List<OpeningHandOffer>,
    ): Prepared =
        editProjection(prior) { editor ->
            val gameStateId = counter.nextGsId()
            val state =
                makeGRE(GREMessageType.GameStateMessage_695e, gameStateId, counter.nextMsgId()) {
                    it.gameStateMessage =
                        pendingRequestState(gameStateId)
                }
            val request =
                makeGRE(
                    GREMessageType.ActionsAvailableReq_695e,
                    gameStateId,
                    counter.nextMsgId(),
                ) { it.setOpeningHandActions(offers, editor) }
            BundleBuilder.BundleResult(listOf(state, request), actionGameStateId = gameStateId)
        }

    fun etbPayLifeOptional(
        prior: ProjectionState,
        counter: LogicalSequencePlanner,
        interaction: BlockingInteraction.Optional,
        sourceForgeId: ForgeCardId,
        cardData: CardData,
        abilityGrpId: Int,
        cardProto: CardProtoBuilder,
    ): Prepared =
        editProjection(prior) { editor ->
            val oldId = editor.identities.getOrAlloc(sourceForgeId)
            val newId = editor.identities.reserve()
            val replacementId = leyline.bridge.types.EffectId(editor.effects.effects.nextEffectId())
            val persistentId = editor.persistentAnnotations.nextPersistentId
            val replacement =
                AnnotationBuilder
                    .replacementEffect(replacementId, newId, GrpId(abilityGrpId), oldId)
                    .toBuilder()
                    .setId(persistentId)
                    .build()
            editor.persistentAnnotations =
                editor.persistentAnnotations.copy(
                    activeAnnotations = editor.persistentAnnotations.activeAnnotations + (persistentId to replacement),
                    nextPersistentId = persistentId + 1,
                )
            val gameStateId = counter.nextGsId()
            val pending =
                pendingRequestState(gameStateId)
                    .toBuilder()
                    .setUpdate(GameStateUpdate.Send)
                    .addGameObjects(
                        cardProto
                            .buildObjectInfo(cardData.grpId)
                            .setInstanceId(newId.value)
                            .setType(GameObjectType.Card)
                            .setVisibility(Visibility.Public)
                            .setOwnerSeatId(seatId)
                            .setControllerSeatId(seatId),
                    ).addPersistentAnnotations(replacement)
                    .build()
            // Every seat receives this GSM; a reconnect's Full state must still hold the pending entry.
            editor.viewerCursors.replaceAll { _, cursor -> cursor.copy(fullState = cursor.fullState?.applyDiff(pending)) }
            val optional = OptionalActionMessage.newBuilder().setSourceId(replacementId.value).build()
            val prompt =
                Prompt
                    .newBuilder()
                    .setPromptId(checkNotNull(interaction.customPromptId))
                    .addParameters(cardIdPromptParameter(newId.value))
                    .build()
            BundleBuilder.BundleResult(
                listOf(
                    makeGRE(GREMessageType.GameStateMessage_695e, gameStateId, counter.nextMsgId()) {
                        it.gameStateMessage = pending
                    },
                    makeGRE(GREMessageType.OptionalActionMessage_695e, gameStateId, counter.nextMsgId()) {
                        it.optionalActionMessage = optional
                        it.prompt = prompt
                        it.allowCancel = AllowCancel.No_a526
                    },
                ),
                actionGameStateId = gameStateId,
            )
        }

    fun optionalUntapForTurn(
        state: GameStateMessage,
        turnInfo: TurnInfo,
        counter: LogicalSequencePlanner,
        interaction: BlockingInteraction.Optional,
        transition: ProjectionTransition,
    ): Prepared {
        val sourceId =
            transition.nextState.identities.keyToInstanceId[checkNotNull(interaction.sourceId)]
                ?.value
                ?: error("The optional untap permanent has no projected identity")
        val gameStateId = state.gameStateId
        // Each optional untap uses the untap step as its request context, even when the step has not changed.
        val pending =
            state
                .toBuilder()
                .setTurnInfo(turnInfo.toBuilder().clearPriorityPlayer().setDecisionPlayer(seatId))
                .setPendingMessageCount(1)
                .build()
        return Prepared(
            BundleBuilder.BundleResult(
                listOf(
                    makeGRE(GREMessageType.GameStateMessage_695e, gameStateId, counter.nextMsgId()) {
                        it.gameStateMessage = pending
                    },
                    makeGRE(GREMessageType.OptionalActionMessage_695e, gameStateId, counter.nextMsgId()) {
                        it.optionalActionMessage =
                            OptionalActionMessage
                                .newBuilder()
                                .setSourceId(sourceId)
                                .addRecipientIds(sourceId)
                                .addOptionalActionTypes(CardMechanicType.UntapPermanent)
                                .build()
                        it.prompt = checkNotNull(optionalPrompt(interaction, sourceId, promptCardId = null))
                        it.allowCancel = AllowCancel.No_a526
                    },
                ),
                actionGameStateId = gameStateId,
            ),
            transition,
            closesPlaybackFrame = true,
        )
    }

    fun snapshotOptional(
        stateMessages: List<GREToClientMessage>,
        counter: LogicalSequencePlanner,
        interaction: BlockingInteraction.Optional,
        transition: ProjectionTransition,
    ): Prepared {
        val sourceId =
            interaction.sourceId?.let {
                transition.nextState.identities.keyToInstanceId[it]
                    ?.value
            }
                ?: error("Optional interaction requires a source")
        val gameStateId = counter.nextGsId()
        interaction.freeCast?.let { freeCast ->
            val alternativeSourceZcid =
                transition.nextState.identities.keyToInstanceId[freeCast.alternativeSourceForgeCardId]
                    ?.value
                    ?: error("Free-cast alternative source has no projected identity")
            val abilityInstanceId =
                freeCast.sourceAbilityForgeId?.let {
                    transition.nextState.identities.keyToInstanceId[StackAbilityKey.FromAbility(it)]
                        ?.value
                        ?: error("Free-cast source ability has no projected identity")
                } ?: alternativeSourceZcid
            val cast =
                Action
                    .newBuilder()
                    .setActionType(ActionType.Cast)
                    .setGrpId(freeCast.cardGrpId)
                    .setInstanceId(sourceId)
                    .setAbilityGrpId(freeCast.abilityGrpId)
                    .setSourceId(abilityInstanceId)
                    .setAlternativeGrpId(149)
                    .setAlternativeSourceZcid(alternativeSourceZcid)
                    .build()
            val actions = ActionsAvailableReq.newBuilder().addActions(cast).addActions(Action.newBuilder().setActionType(ActionType.Pass))
            if (freeCast.abilityGrpId != KeywordAbilityIds.CASCADE) {
                addDiscoverInactiveActions(
                    actions,
                    stateMessages,
                    abilityInstanceId,
                    alternativeSourceZcid,
                    freeCast,
                    sourceId,
                )
            }
            val prompt =
                Prompt
                    .newBuilder()
                    .setPromptId(PromptChoices.freeCastOffer(freeCast.abilityGrpId))
                    .addParameters(cardIdPromptParameter(alternativeSourceZcid))
            return Prepared(
                BundleBuilder.BundleResult(
                    stateMessages +
                        listOf(
                            makeGRE(GREMessageType.GameStateMessage_695e, gameStateId, counter.nextMsgId()) {
                                it.gameStateMessage = pendingRequestState(gameStateId)
                            },
                            makeGRE(GREMessageType.ActionsAvailableReq_695e, gameStateId, counter.nextMsgId()) {
                                it.actionsAvailableReq = actions.build()
                                it.prompt = prompt.build()
                                it.allowCancel = AllowCancel.No_a526
                            },
                        ),
                    actionGameStateId = gameStateId,
                ),
                transition,
                closesPlaybackFrame = true,
            )
        }
        // protocol: OptionalActionMessage.ability-source. The ability is named only when this
        // projection carries it; the card parameter still names its source card.
        val abilityId =
            interaction.sourceAbilityForgeId?.let {
                transition.nextState.identities.keyToInstanceId[StackAbilityKey.FromAbility(it)]
                    ?.value
            }
        // The named card is the source or a target, so the projection carries it like the source.
        val promptCardId =
            interaction.promptCardId?.let {
                transition.nextState.identities.keyToInstanceId[it]
                    ?.value
                    ?: error("Optional prompt card has no projected identity")
            }
        val optional = optionalMessage(abilityId ?: sourceId, promptCardId)
        val prompt = optionalPrompt(interaction, sourceId, promptCardId)
        return Prepared(
            BundleBuilder.BundleResult(
                stateMessages +
                    listOf(
                        makeGRE(GREMessageType.GameStateMessage_695e, gameStateId, counter.nextMsgId()) {
                            it.gameStateMessage = pendingRequestState(gameStateId)
                        },
                        makeGRE(GREMessageType.OptionalActionMessage_695e, gameStateId, counter.nextMsgId()) {
                            it.optionalActionMessage = optional
                            prompt?.let { p -> it.prompt = p }
                            it.allowCancel = AllowCancel.No_a526
                        },
                    ),
                actionGameStateId = gameStateId,
            ),
            transition,
            closesPlaybackFrame = true,
        )
    }

    private fun addDiscoverInactiveActions(
        actions: ActionsAvailableReq.Builder,
        stateMessages: List<GREToClientMessage>,
        abilityInstanceId: Int,
        alternativeSourceZcid: Int,
        freeCast: BlockingInteraction.FreeCast,
        castableCardId: Int,
    ) {
        val objects =
            stateMessages
                .asSequence()
                .filter { it.hasGameStateMessage() }
                .flatMap { it.gameStateMessage.gameObjectsList.asSequence() }
                .associateBy { it.instanceId }
        stateMessages
            .asSequence()
            .filter { it.hasGameStateMessage() }
            .flatMap { it.gameStateMessage.annotationsList.asSequence() }
            .filter { annotation ->
                AnnotationType.ZoneTransfer_af5a in annotation.typeList &&
                    (
                        annotation.affectorId == abilityInstanceId ||
                            annotation.affectorId == alternativeSourceZcid
                    ) &&
                    annotation.detailsList.any { detail ->
                        detail.key == DetailKeys.CATEGORY && detail.valueStringList == listOf("Exile")
                    }
            }.flatMap { it.affectedIdsList.asSequence() }
            .filter { it != castableCardId }
            .mapNotNull(objects::get)
            .forEach { card ->
                actions.addInactiveActions(
                    Action
                        .newBuilder()
                        .setActionType(if (CardType.Land_a80b in card.cardTypesList) ActionType.Play_add3 else ActionType.Cast)
                        .setGrpId(card.grpId)
                        .setInstanceId(card.instanceId)
                        .setAbilityGrpId(freeCast.abilityGrpId)
                        .setSourceId(abilityInstanceId),
                )
            }
    }

    fun commanderOptional(
        stateMessages: List<GREToClientMessage>,
        snapshot: GsmSnapshot,
        actions: ActionsAvailableReq,
        gameStateId: Int,
        counter: LogicalSequencePlanner,
        interaction: BlockingInteraction.Optional,
        context: CommanderReturnPromptContext,
        editor: ProjectionState.Editor,
        cardProto: CardProtoBuilder,
    ): BundleBuilder.BundleResult {
        val pending =
            GameStateMessage
                .newBuilder()
                .setType(GameStateType.Diff)
                .setGameStateId(gameStateId)
                .setPendingMessageCount(1)
                .setTurnInfo(GsmFrame.from(snapshot).turnInfo())
                .addAllTimers(PlayerMapper.buildTimers(snapshot.seats.map { it.seatId.value }))
                .setUpdate(GameStateUpdate.Send)
        val cardId = interaction.sourceId ?: error("Commander optional interaction requires a source")
        // A commander that died or was sacrificed is already published in the graveyard by the state before the
        // prompt: the prompt names the card there. Otherwise the commander is still published under its old
        // instance, because a hand or library move is asked as a replacement before it happens and an exile move
        // is not yet published when the prompt is built; it is shown in its destination under the prompt's own
        // instance until the answer.
        val moved =
            editor.identities
                .getOrAlloc(cardId)
                .value
                .takeIf { it != context.oldInstanceId }
        if (moved == null) addCommanderContext(pending, snapshot, cardId, context, editor, cardProto)
        val recipientId = moved ?: context.promptInstanceId
        actions.actionsList.forEach { action ->
            pending.addActions(
                ActionInfo.newBuilder().setSeatId(seatId).setAction(ActionMapper.stripActionForGsm(action)),
            )
        }
        val optional =
            OptionalActionMessage
                .newBuilder()
                .setSourceId(recipientId)
                .addOptionalActionTypes(CardMechanicType.ZoneTransfer_a57f)
                .addRecipientIds(recipientId)
                .build()
        val prompt =
            Prompt
                .newBuilder()
                .setPromptId(interaction.customPromptId ?: PromptIds.COMMANDER_RETURN_TO_COMMAND)
                .addParameters(cardIdPromptParameter(0))
                .addParameters(cardIdPromptParameter(recipientId))
                .build()
        if (moved == null) editor.limboInstanceIds += context.promptInstanceId
        // Only the deciding seat receives this GSM; its reconnect Full state must still show the commander.
        val gsm = pending.build()
        editor.viewerCursors.computeIfPresent(SeatId(seatId)) { _, cursor -> cursor.copy(fullState = cursor.fullState?.applyDiff(gsm)) }
        return BundleBuilder.BundleResult(
            stateMessages +
                listOf(
                    makeGRE(GREMessageType.GameStateMessage_695e, gameStateId, counter.nextMsgId()) {
                        it.gameStateMessage = gsm
                    },
                    makeGRE(GREMessageType.OptionalActionMessage_695e, gameStateId, counter.nextMsgId()) {
                        it.optionalActionMessage = optional
                        it.prompt = prompt
                        it.allowCancel = AllowCancel.No_a526
                    },
                ),
            actionGameStateId = gameStateId,
        )
    }

    fun commanderCleanup(
        prior: ProjectionState,
        snapshot: GsmSnapshot,
        gameStateId: Int,
        counter: LogicalSequencePlanner,
        context: CommanderReturnPromptContext,
    ): Prepared =
        editProjection(prior) { editor ->
            // Only a prompt shown under its own instance has one to delete.
            val shown = context.promptInstanceId in editor.limboInstanceIds
            editor.limboInstanceIds -= context.promptInstanceId
            val destinationZoneId = protocolZoneId(context.destinationZone, context.ownerSeatId)
            val destinationZone = snapshot.zones[destinationZoneId]
            val zoneInfo =
                ZoneInfo
                    .newBuilder()
                    .setZoneId(destinationZoneId)
                    .setType(destinationZone?.type ?: protocolZoneType(destinationZoneId))
                    .setVisibility(destinationZone?.visibility ?: Visibility.Public)
                    .apply { destinationZone?.owner?.let { setOwnerSeatId(it.value) } }
                    .addAllObjectInstanceIds(destinationZone?.contents?.map { editor.identities.getOrAlloc(it).value }.orEmpty())
                    .build()
            val cleanup =
                GameStateMessage
                    .newBuilder()
                    .setType(GameStateType.Diff)
                    .setGameStateId(gameStateId)
                    .setUpdate(GameStateUpdate.Send)
                    .apply { if (shown) addDiffDeletedInstanceIds(context.promptInstanceId) }
                    .addZones(zoneInfo)
                    .build()
            editor.viewerCursors.computeIfPresent(
                SeatId(seatId),
            ) { _, cursor -> cursor.copy(fullState = cursor.fullState?.applyDiff(cleanup)) }
            BundleBuilder.BundleResult(
                listOf(makeGRE(GREMessageType.GameStateMessage_695e, gameStateId, counter.nextMsgId()) { it.gameStateMessage = cleanup }),
                actionGameStateId = gameStateId,
            )
        }

    fun numeric(
        prior: ProjectionState,
        counter: LogicalSequencePlanner,
        interaction: BlockingInteraction.Numeric,
        instruction: String?,
    ): Prepared =
        editProjection(prior) { editor ->
            val cardId =
                interaction.sourceId?.let { editor.identities.getOrAlloc(it).value }
                    ?: error("Numeric interaction requires a source")
            // protocol: NumericInputReq.cost-x - the ability making the choice, once it is projected.
            val sourceId =
                interaction.sourceAbilityIds.firstNotNullOfOrNull {
                    editor.identities.peek(StackAbilityKey.FromAbility(it))?.value
                } ?: cardId
            val gameStateId = counter.nextGsId()
            BundleBuilder.BundleResult(
                listOf(
                    makeGRE(GREMessageType.GameStateMessage_695e, gameStateId, counter.nextMsgId()) {
                        it.gameStateMessage = pendingRequestState(gameStateId)
                    },
                    makeGRE(GREMessageType.NumericInputReq_695e, gameStateId, counter.nextMsgId()) {
                        it.numericInputReq = numericInputReq(interaction, sourceId)
                        it.prompt = numericInputPrompt(cardId, instruction)
                        it.allowCancel = AllowCancel.No_a526
                    },
                ),
                actionGameStateId = gameStateId,
            )
        }

    fun damage(
        prior: ProjectionState,
        counter: LogicalSequencePlanner,
        interaction: BlockingInteraction.Damage,
        /** Each blocker's lethal damage, deathtouch included (Forge's `getExcessDamageValue`). */
        blockerLethal: Map<ForgeCardId, Int>,
    ): Prepared =
        editProjection(prior) { editor ->
            val attackerId = editor.identities.getOrAlloc(interaction.attackerId).value
            val seat = SeatId(seatId)
            val assignments =
                if (interaction.dividesAsChosen) {
                    dividedAsChosen(editor, interaction, blockerLethal, seat)
                } else {
                    blockerDivision(editor, interaction, blockerLethal, seat)
                }
            val promptId = if (interaction.canIgnoreBlockers) PromptIds.ASSIGN_DAMAGE_IGNORE_BLOCKERS else PromptIds.ASSIGN_DAMAGE
            val assigner =
                DamageAssigner
                    .newBuilder()
                    .setInstanceId(attackerId)
                    .setTotalDamage(interaction.damageDealt)
                    .addAllAssignments(assignments)
                    .setCanIgnoreBlockers(interaction.canIgnoreBlockers)
                    .setDecisionPrompt(
                        Prompt.newBuilder().setPromptId(promptId).addParameters(cardIdPromptParameter(attackerId)),
                    ).build()
            BundleBuilder.BundleResult(
                listOf(
                    makeGRE(GREMessageType.AssignDamageReq_695e, counter.currentGsId(), counter.nextMsgId()) {
                        it.assignDamageReq = AssignDamageReq.newBuilder().addDamageAssigners(assigner).build()
                    },
                ),
                actionGameStateId = counter.currentGsId(),
            )
        }

    fun damageConfirmation(counter: LogicalSequencePlanner): BundleBuilder.BundleResult =
        BundleBuilder.BundleResult(
            listOf(
                makeGRE(GREMessageType.AssignDamageConfirmation_695e, counter.currentGsId(), counter.nextMsgId()) {},
            ),
        )

    private fun addCommanderContext(
        builder: GameStateMessage.Builder,
        snapshot: GsmSnapshot,
        cardId: ForgeCardId,
        context: CommanderReturnPromptContext,
        editor: ProjectionState.Editor,
        cardProto: CardProtoBuilder,
    ) {
        val bound = snapshot.boundCards[cardId] ?: error("Commander source is absent from the interaction snapshot")
        val originZoneId = protocolZoneId(context.originZone, context.ownerSeatId)
        val destinationZoneId = protocolZoneId(context.destinationZone, context.ownerSeatId)

        fun zoneWithContents(
            zoneId: Int,
            extraIds: List<Int> = emptyList(),
            dropId: Int? = null,
        ): ZoneInfo {
            val zone = snapshot.zones[zoneId]
            val contents =
                zone
                    ?.contents
                    ?.map { editor.identities.getOrAlloc(it).value }
                    ?.filter { it != dropId }
                    .orEmpty() + extraIds
            return ZoneInfo
                .newBuilder()
                .setZoneId(zoneId)
                .setType(zone?.type ?: protocolZoneType(zoneId))
                .setVisibility(zone?.visibility ?: Visibility.Public)
                .apply { zone?.owner?.let { setOwnerSeatId(it.value) } }
                .addAllObjectInstanceIds(contents.distinct())
                .build()
        }
        builder
            .addZones(zoneWithContents(originZoneId, dropId = context.oldInstanceId))
            .addZones(zoneWithContents(destinationZoneId, extraIds = listOf(context.promptInstanceId)))
            .addGameObjects(
                ObjectMapper.buildFromSnapshot(
                    bound.snapshot,
                    context.promptInstanceId,
                    destinationZoneId,
                    bound.snapshot.owner.value,
                    cardProto,
                    Visibility.Public,
                    parentLinkage = bound.parentLinkage,
                ),
            ).addAnnotations(
                AnnotationBuilder
                    .objectIdChanged(InstanceId(context.oldInstanceId), InstanceId(context.promptInstanceId))
                    .toBuilder()
                    .setId(nextAnnotationId(editor))
                    .build(),
            ).addAnnotations(
                AnnotationBuilder
                    .zoneTransfer(
                        InstanceId(context.promptInstanceId),
                        originZoneId,
                        destinationZoneId,
                        context.transferCategory,
                    ).toBuilder()
                    .setId(nextAnnotationId(editor))
                    .build(),
            )
    }

    private fun nextAnnotationId(editor: ProjectionState.Editor): Int {
        val id = editor.persistentAnnotations.nextAnnotationId
        editor.persistentAnnotations = editor.persistentAnnotations.copy(nextAnnotationId = id + 1)
        return id
    }

    private fun protocolZoneType(zoneId: Int): ZoneType =
        when (zoneId) {
            ZoneIds.BATTLEFIELD -> ZoneType.Battlefield
            ZoneIds.EXILE -> ZoneType.Exile
            ZoneIds.COMMAND -> ZoneType.Command
            in ZoneIds.hands -> ZoneType.Hand
            in ZoneIds.libraries -> ZoneType.Library
            in ZoneIds.graveyards -> ZoneType.Graveyard
            else -> ZoneType.Limbo
        }

    @Suppress("ElseCaseInsteadOfExhaustiveWhen")
    private fun protocolZoneId(
        zone: CommanderZone,
        ownerSeatId: Int,
    ): Int =
        when (zone) {
            CommanderZone.Battlefield -> ZoneIds.BATTLEFIELD
            CommanderZone.Graveyard -> ZoneIds.graveyardOf(ownerSeatId)
            CommanderZone.Exile -> ZoneIds.EXILE
            CommanderZone.Hand -> ZoneIds.handOf(ownerSeatId)
            CommanderZone.Library -> ZoneIds.libraryOf(ownerSeatId)
            CommanderZone.Command -> ZoneIds.COMMAND
            CommanderZone.Limbo -> ZoneIds.LIMBO
        }

    private fun makeGRE(
        type: GREMessageType,
        gsId: Int,
        msgId: Int,
        configure: (GREToClientMessage.Builder) -> Unit,
    ): GREToClientMessage =
        GREToClientMessage
            .newBuilder()
            .setType(type)
            .setMsgId(msgId)
            .setGameStateId(gsId)
            .addSystemSeatIds(seatId)
            .also(configure)
            .build()
}

/** The ordinary division: lethal damage to each blocker in order, the rest to the last one or, with trample, the defender. */
private fun blockerDivision(
    editor: ProjectionState.Editor,
    interaction: BlockingInteraction.Damage,
    blockerLethal: Map<ForgeCardId, Int>,
    seat: SeatId,
): List<DamageAssignment> {
    val assignments = mutableListOf<DamageAssignment>()
    var remaining = interaction.damageDealt.coerceAtLeast(0)
    for (blockerId in interaction.blockerIds) {
        val lethal = maxOf(0, blockerLethal[blockerId] ?: 0)
        val assigned = lethal.coerceAtMost(remaining)
        remaining -= assigned
        assignments +=
            DamageAssignment
                .newBuilder()
                .setInstanceId(editor.identities.getOrAlloc(blockerId).value)
                .setMinDamage(lethal)
                .setAssignedDamage(assigned)
                .build()
    }
    // Damage beyond lethal goes to the defending player with trample, otherwise to the last blocker.
    if (remaining > 0 && !(interaction.hasTrample && interaction.hasDefender) && assignments.isNotEmpty()) {
        val last = assignments.removeAt(assignments.lastIndex)
        assignments += last.toBuilder().setAssignedDamage(last.assignedDamage + remaining).build()
        remaining = 0
    }
    val defendingSeat = interaction.defenderSeatId ?: seat.opponent.value
    // As though unblocked: the attacked player or permanent can take all of it, proposed only as trample
    // excess. With no blockers left and no trample, the proposal (declining) assigns no damage.
    if (interaction.canIgnoreBlockers) {
        assignments +=
            DamageAssignment
                .newBuilder()
                .setInstanceId(interaction.defenderCardId?.let { editor.identities.getOrAlloc(it).value } ?: defendingSeat)
                .setMaxDamage(interaction.damageDealt)
                .setAssignedDamage(if (interaction.hasTrample) remaining else 0)
                .build()
    } else if (interaction.hasTrample && interaction.hasDefender && remaining > 0) {
        assignments +=
            DamageAssignment
                .newBuilder()
                .setInstanceId(defendingSeat)
                .setMaxDamage(remaining)
                .setAssignedDamage(remaining)
                .build()
    }
    return assignments
}

/**
 * A division as the player chooses: every creature slot takes any amount (no lethal order), and the
 * defending player's slot, which needs no trample, takes up to all of it. The proposal puts it all on
 * the defending player, except when that is the asker's own seat (a blocker): then it goes to the
 * creatures, lethal damage to each in order and the rest to the last.
 */
private fun dividedAsChosen(
    editor: ProjectionState.Editor,
    interaction: BlockingInteraction.Damage,
    blockerLethal: Map<ForgeCardId, Int>,
    seat: SeatId,
): List<DamageAssignment> {
    // protocol: AssignDamageReq.divide-as-chosen
    var remaining = if (interaction.defenderIsAsker) interaction.damageDealt else 0
    val creatures =
        interaction.blockerIds.mapIndexed { index, id ->
            val last = index == interaction.blockerIds.lastIndex
            val assigned = if (last) remaining else minOf(remaining, blockerLethal[id] ?: 0)
            remaining -= assigned
            DamageAssignment
                .newBuilder()
                .setInstanceId(editor.identities.getOrAlloc(id).value)
                .setAssignedDamage(assigned)
                .build()
        }
    val player = interaction.defenderSeatId ?: if (interaction.defenderIsAsker) seat.value else seat.opponent.value
    return creatures +
        DamageAssignment
            .newBuilder()
            .setInstanceId(player)
            .setMaxDamage(interaction.damageDealt)
            .setAssignedDamage(if (interaction.defenderIsAsker) remaining else interaction.damageDealt)
            .build()
}

/** Edits [prior] while building one bundle; the transition is null when the state did not change. */
private fun editProjection(
    prior: ProjectionState,
    block: (ProjectionState.Editor) -> BundleBuilder.BundleResult,
): BlockingInteractionMaterializer.Prepared {
    val editor = prior.editor()
    val bundle = block(editor)
    val next = editor.freeze()
    val changed = next.copy(revision = prior.revision) != prior
    return BlockingInteractionMaterializer.Prepared(bundle, if (changed) ProjectionTransition(prior.revision, next) else null)
}

/** The state diff that precedes a request in its batch. */
private fun pendingRequestState(gameStateId: Int): GameStateMessage =
    GameStateMessage
        .newBuilder()
        .setType(GameStateType.Diff)
        .setGameStateId(gameStateId)
        .setPendingMessageCount(1)
        .setUpdate(GameStateUpdate.SendAndRecord)
        .build()
