package leyline.bridge.coord

import forge.game.GameEntity
import forge.game.spellability.SpellAbility
import leyline.bridge.handoff.PromptRequest
import leyline.bridge.handoff.ResolvedPromptRoute
import leyline.bridge.handoff.TargetingCandidateValue
import leyline.bridge.handoff.TargetingWindowValue
import leyline.bridge.interaction.SpellAbilityShapes
import leyline.bridge.interaction.TargetGroupShapes
import leyline.bridge.interaction.canAbandonChoice
import leyline.bridge.types.AbilityKeywordFamily
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.PromptCandidateKind
import leyline.bridge.types.ResolvedAbilityIdentity
import leyline.bridge.types.SeatId
import leyline.bridge.types.StackAbilityKey
import leyline.game.data.KeywordAbilityIds
import leyline.game.mapping.CastRails
import leyline.game.mapping.GrantedAlternativeCosts
import leyline.game.mapping.PromptIds
import leyline.game.mapping.ZoneIds
import leyline.game.snapshot.BoundCard
import leyline.game.snapshot.SnapshotCapture
import leyline.game.state.ProjectionState

/** Engine-thread capture and legality for one immutable targeting window. */
internal class TargetingWindowCapture(
    private val owner: MatchCutCoordinator,
    private val runtimeSeat: SeatId,
) {
    /** The row a choice names for the ability that asks; a trigger's or activated ability's effect asks for its root. */
    fun askingIdentity(ability: SpellAbility): ResolvedAbilityIdentity? =
        listOfNotNull(ability, ability.rootAbility.takeIf { it !== ability && !it.isSpell }).firstNotNullOfOrNull { asking ->
            asking.hostCard?.let {
                owner.bridge.abilityIdentities
                    .lookupPrompt(it, asking)
                    .valueOrNull()
            }
        }

    fun capture(
        request: PromptRequest,
        targetingAbility: SpellAbility?,
        abilityIdentity: ResolvedAbilityIdentity?,
        askingAbility: SpellAbility? = targetingAbility,
    ): TargetingWindowValue {
        val sourceId = request.sourceEntityId?.let(::ForgeCardId)
        val sourceCard =
            sourceId?.let { id ->
                owner.bridge.findCard(id) ?: targetingAbility?.hostCard?.takeIf { it.id == id.value }
            }
        val sourceGrpId = sourceCard?.let(owner.bridge::resolveGrpId) ?: 0
        val shape = targetShape(targetingAbility, abilityIdentity, sourceGrpId, request.isTriggeredAbility)
        val stackRoot = stackRoot(request, targetingAbility)
        val stackIdentity =
            stackRoot?.let { root -> root.hostCard?.let { owner.bridge.resolveAbilityIdentity(it, root) } } ?: abilityIdentity
        val castAlternateCostGrpId = resolveCastAlternateCostGrpId(targetingAbility?.rootAbility, sourceGrpId)
        return TargetingWindowValue(
            sourceForgeCardId = sourceId,
            sourceGrpId = sourceGrpId,
            outerAbilityGrpId = shape.outerAbilityGrpId,
            targetingAbilityGrpId = shape.targetingAbilityGrpId,
            targetSourceZoneId = shape.targetSourceZoneId.takeIf { it != 0 } ?: candidateSourceZoneId(request),
            targetPromptId = shape.promptId ?: request.targetPromptId,
            targetIndex = request.targetIndex,
            minTargets = request.min,
            maxTargets = request.max,
            chooserSeatId = runtimeSeat,
            finishOptionIndex = request.targetingFinishOptionIndex,
            candidates =
                if (request.targetingCandidates.isNotEmpty()) {
                    request.targetingCandidates
                } else {
                    request.candidateRefs.mapNotNull { ref ->
                        when (ref.kind) {
                            PromptCandidateKind.Card ->
                                TargetingCandidateValue.Card(
                                    ref.index,
                                    ForgeCardId(ref.entityId),
                                    zoneId(ref.zone, cardOwnerSeat(ForgeCardId(ref.entityId))),
                                )
                            PromptCandidateKind.Player ->
                                playerSeat(ref.entityId)?.let { TargetingCandidateValue.Player(ref.index, it) }
                        }
                    }
                },
            isTriggeredAbility = request.isTriggeredAbility,
            forgeAbilityId = stackEntryAbilityId(stackRoot?.id ?: targetingAbility?.id ?: request.forgeAbilityId),
            isActivatedAbility = targetingAbility?.rootAbility?.isActivatedAbility == true,
            stackAbilityGrpId = stackIdentity?.abilityGrpId ?: 0,
            castAlternateCostGrpId = castAlternateCostGrpId,
            castAbilityGrpId = if (SpellAbilityShapes.usesCostOnlyCastingOption(targetingAbility)) 0 else castAlternateCostGrpId,
            allowCancel = mayCancel(request, askingAbility),
            activatorSeatId = owner.bridge.seatOf(targetingAbility?.rootAbility?.activatingPlayer),
        )
    }

    /**
     * A triggered ability's targets, and a required change of targets, cannot be abandoned. A mandatory entity
     * choice can only be where Forge can back out of it; an optional one is declined by cancelling.
     */
    private fun mayCancel(
        request: PromptRequest,
        askingAbility: SpellAbility?,
    ): Boolean =
        if (request.route is ResolvedPromptRoute.Targeting) {
            !request.isTriggeredAbility && !request.mandatoryTargets
        } else {
            request.min == 0 || request.isCostSelection || owner.bridge.getGame()?.canAbandonChoice(askingAbility) == true
        }

    private fun resolveCastAlternateCostGrpId(
        castRoot: SpellAbility?,
        sourceGrpId: Int,
    ): Int {
        val lifeCostGrpId =
            castRoot?.let { GrantedAlternativeCosts.paymentGrant(it, owner.bridge.cardRepository) }?.let {
                GrantedAlternativeCosts.grantAbilityGrpId(it, owner.bridge.cardRepository)
            }
        return lifeCostGrpId ?: castRoot
            ?.alternativeCost
            ?.name
            ?.let(KeywordAbilityIds::fromForgeAltCostName)
            ?.let { keywordId ->
                if (keywordId == KeywordAbilityIds.FLASHBACK) {
                    owner.bridge
                        .promptBridge(runtimeSeat)
                        .journal.activeCast.flashbackGrpId
                        ?.let { return it }
                }
                val ownRow = { owner.bridge.cardRepository.findKeywordAbilityGrpId(sourceGrpId, keywordId) }
                CastRails
                    .lookupGrantableKeywordRow(
                        keywordId,
                        grantedLookup = { owner.bridge.abilityIdentities.grantedKeywordAbility(castRoot) },
                        ownRow = ownRow,
                    )?.valueOrNull() ?: ownRow()
            } ?: 0
    }

    /**
     * A trigger or an activated ability whose targets belong to a sub-ability,
     * such as a chosen mode that Forge chains under the trigger or a second
     * target of an activation, stays one stack object: the root ability, with
     * its own grpId. Only the target request names the sub-ability.
     */
    private fun stackRoot(
        request: PromptRequest,
        targetingAbility: SpellAbility?,
    ): SpellAbility? =
        targetingAbility
            ?.rootAbility
            ?.takeIf { (request.isTriggeredAbility || it.isActivatedAbility) && it !== targetingAbility && it.id != 0 }

    /**
     * An ability Forge already holds on the stack is named by its stack entry. Changing a
     * trigger's targets selects them on the ability its stack entry wraps, so the window
     * takes the entry's id, the one its frame object is listed under.
     */
    private fun stackEntryAbilityId(abilityId: Int): Int {
        if (abilityId == 0) return 0
        return owner.bridge
            .getGame()
            ?.let { TargetGroupShapes.stackEntryAbilityId(it, abilityId) } ?: abilityId
    }

    /**
     * The source of an object that is choosing targets before Forge admits it to the stack,
     * staged so the client sees it there. An object Forge already holds, such as one whose
     * targets are being changed, is listed from Forge's stack and stages nothing.
     */
    fun captureTransientSourceCard(
        value: TargetingWindowValue,
        targetingAbility: SpellAbility?,
    ): BoundCard? {
        val game = owner.bridge.getGame() ?: return null
        if (value.forgeAbilityId != 0 && game.stack.any { it.spellAbility.id == value.forgeAbilityId }) return null
        return value.sourceForgeCardId
            ?.let { id -> owner.bridge.findCard(id) ?: targetingAbility?.hostCard?.takeIf { it.id == id.value } }
            ?.let { SnapshotCapture.captureBoundCard(it, game, owner.bridge) }
    }

    fun resolveEntities(value: TargetingWindowValue): Map<Int, GameEntity> =
        value.candidates
            .mapNotNull { candidate ->
                val entity =
                    when (candidate) {
                        is TargetingCandidateValue.Card -> owner.bridge.findCard(candidate.forgeCardId)
                        is TargetingCandidateValue.Player -> owner.bridge.getPlayer(candidate.seatId)
                        is TargetingCandidateValue.StackObject -> null
                    }
                entity?.let { candidate.optionIndex to it }
            }.toMap()

    fun resolveStackAbilities(value: TargetingWindowValue): Map<Int, SpellAbility> =
        value.candidates
            .mapNotNull { candidate ->
                if (candidate !is TargetingCandidateValue.StackObject) return@mapNotNull null
                owner.bridge
                    .getGame()
                    ?.stack
                    ?.firstOrNull { it.id == candidate.stackInstanceId }
                    ?.spellAbility
                    ?.let { candidate.optionIndex to it }
            }.toMap()

    fun resolveInstanceIds(
        value: TargetingWindowValue,
        projection: ProjectionState,
    ): Map<Int, Int> =
        value.candidates
            .mapNotNull { candidate ->
                val instanceId =
                    when (candidate) {
                        is TargetingCandidateValue.Card -> projection.identities.keyToInstanceId[candidate.forgeCardId]?.value
                        is TargetingCandidateValue.Player -> candidate.seatId.value
                        is TargetingCandidateValue.StackObject ->
                            projection.identities.keyToInstanceId[
                                if (candidate.isSpell) {
                                    candidate.sourceForgeCardId
                                } else {
                                    StackAbilityKey.FromAbility(candidate.forgeAbilityId)
                                },
                            ]?.value
                    }
                instanceId?.let { candidate.optionIndex to it }
            }.toMap()

    fun legalOptions(
        value: TargetingWindowValue,
        ability: SpellAbility?,
        entitiesByOptionIndex: Map<Int, GameEntity>,
        stackAbilitiesByOptionIndex: Map<Int, SpellAbility>,
        selected: Set<Int>,
    ): Set<Int> {
        if (selected.size >= value.maxTargets) return emptySet()
        if (ability == null) {
            return value.candidates
                .filter { it !is TargetingCandidateValue.StackObject || it.optionIndex in stackAbilitiesByOptionIndex }
                .mapTo(linkedSetOf()) { it.optionIndex } - selected
        }
        val hypothetical = selected.mapNotNull(entitiesByOptionIndex::get)
        return value.candidates.mapNotNullTo(linkedSetOf()) { candidate ->
            if (candidate.optionIndex in selected) return@mapNotNullTo null
            if (candidate is TargetingCandidateValue.StackObject) {
                val stackAbility = stackAbilitiesByOptionIndex[candidate.optionIndex] ?: return@mapNotNullTo null
                return@mapNotNullTo candidate.optionIndex.takeIf { ability.canTargetSpellAbility(stackAbility) }
            }
            val entity = entitiesByOptionIndex[candidate.optionIndex] ?: return@mapNotNullTo candidate.optionIndex
            if (canTargetWithHypothetical(ability, entity, hypothetical)) candidate.optionIndex else null
        }
    }

    private data class TargetShape(
        val outerAbilityGrpId: Int,
        val targetingAbilityGrpId: Int,
        val promptId: Int? = null,
        val targetSourceZoneId: Int = 0,
    )

    private fun targetShape(
        ability: SpellAbility?,
        identity: ResolvedAbilityIdentity?,
        sourceGrpId: Int,
        isTriggeredAbility: Boolean,
    ): TargetShape =
        when (identity?.keywordFamily) {
            AbilityKeywordFamily.Mentor ->
                TargetShape(identity.abilityGrpId, KeywordAbilityIds.MENTOR, PromptIds.MENTOR_TARGET)
            AbilityKeywordFamily.Backup ->
                TargetShape(identity.abilityGrpId, KeywordAbilityIds.BACKUP)
            null ->
                if (ability?.isMutate == true) {
                    TargetShape(
                        KeywordAbilityIds.MUTATE,
                        owner.bridge.cardRepository.findKeywordAbilityGrpId(sourceGrpId, KeywordAbilityIds.MUTATE) ?: 0,
                        PromptIds.MUTATE_TARGET,
                        ZoneIds.BATTLEFIELD,
                    )
                } else {
                    TargetShape(
                        if (isTriggeredAbility) identity?.abilityGrpId ?: 0 else sourceGrpId,
                        if (SpellAbilityShapes.isReconfigureAttach(ability)) {
                            KeywordAbilityIds.RECONFIGURE_ATTACH
                        } else {
                            identity?.abilityGrpId ?: 0
                        },
                    )
                }
        }

    private fun canTargetWithHypothetical(
        ability: SpellAbility,
        candidate: GameEntity,
        hypothetical: List<GameEntity>,
    ): Boolean {
        val original = ability.targets
        val clone = original.clone()
        hypothetical.forEach(clone::add)
        return try {
            ability.setTargets(clone)
            ability.canTarget(candidate)
        } finally {
            ability.setTargets(original)
        }
    }

    private fun candidateSourceZoneId(request: PromptRequest): Int =
        if (request.targetingCandidates.isNotEmpty()) {
            when (val candidate = request.targetingCandidates.first()) {
                is TargetingCandidateValue.Card -> candidate.zoneId
                is TargetingCandidateValue.StackObject -> ZoneIds.STACK
                is TargetingCandidateValue.Player -> 0
            }
        } else {
            request.candidateRefs
                .firstOrNull { it.kind == PromptCandidateKind.Card && it.zone != null }
                ?.let { zoneId(it.zone, cardOwnerSeat(ForgeCardId(it.entityId))) }
                ?: 0
        }

    private fun cardOwnerSeat(cardId: ForgeCardId): SeatId = owner.bridge.seatOf(owner.bridge.findCard(cardId)?.owner) ?: runtimeSeat

    private fun playerSeat(entityId: Int): SeatId? = owner.bridge.seatIds.firstOrNull { owner.bridge.getPlayer(it)?.id == entityId }

    private fun zoneId(
        zone: String?,
        ownerSeat: SeatId,
    ): Int =
        when (zone) {
            "Battlefield" -> ZoneIds.BATTLEFIELD
            "Exile" -> ZoneIds.EXILE
            "Stack" -> ZoneIds.STACK
            "Graveyard" -> ZoneIds.graveyardOf(ownerSeat)
            "Hand" -> ZoneIds.handOf(ownerSeat)
            "Library" -> ZoneIds.libraryOf(ownerSeat)
            else -> 0
        }
}
