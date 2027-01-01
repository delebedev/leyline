package leyline.bridge.coord

import forge.game.Game
import forge.game.GameEntity
import forge.game.GameObject
import forge.game.ability.AbilityUtils
import forge.game.ability.ApiType
import forge.game.card.Card
import forge.game.card.CardCollection
import forge.game.card.CardCollectionView
import forge.game.card.CardView
import forge.game.player.Player
import forge.game.player.PlayerView
import forge.game.spellability.SpellAbility
import forge.game.zone.ZoneType
import forge.player.TargetSelectionResult
import forge.util.collect.FCollectionView
import leyline.bridge.handoff.AutomaticAnswerRule
import leyline.bridge.handoff.DistributionTargetRef
import leyline.bridge.handoff.GraveyardExileFilter
import leyline.bridge.handoff.GroupingSourceValue
import leyline.bridge.handoff.InteractivePromptBridge
import leyline.bridge.handoff.OrderMoveIntent
import leyline.bridge.handoff.PayCostsPromptSourceInput
import leyline.bridge.handoff.PileSplit
import leyline.bridge.handoff.PromptOptionGap
import leyline.bridge.handoff.PromptRequest
import leyline.bridge.handoff.PromptRouteResolver
import leyline.bridge.handoff.PromptSemantic
import leyline.bridge.handoff.PromptSideEffect
import leyline.bridge.handoff.ResolutionRouteInput
import leyline.bridge.handoff.ResolvedPromptRoute
import leyline.bridge.handoff.SearchSourceValue
import leyline.bridge.handoff.TapPaymentDescriptor
import leyline.bridge.handoff.TargetingCandidateValue
import leyline.bridge.handoff.askingAbility
import leyline.bridge.handoff.recordGapAnswer
import leyline.bridge.handoff.recordOptionGap
import leyline.bridge.interaction.ChooseCardsForEffectContext
import leyline.bridge.interaction.ChooseCardsForEffectPlanner
import leyline.bridge.interaction.ChooseEntitiesContext
import leyline.bridge.interaction.ChooseEntitiesPlanner
import leyline.bridge.interaction.ChooseSingleEntityContext
import leyline.bridge.interaction.ChooseSingleEntityPlan
import leyline.bridge.interaction.ChooseSingleEntityPlanner
import leyline.bridge.interaction.ChooseSingleEntityRoutePolicy
import leyline.bridge.interaction.GroupedSearchClassifier
import leyline.bridge.interaction.RevealKnowledge
import leyline.bridge.interaction.SpellAbilityShapes
import leyline.bridge.interaction.TargetGroupShapes
import leyline.bridge.interaction.UnclassifiedEntityChoicePolicy
import leyline.bridge.interaction.canAbandonChoice
import leyline.bridge.interaction.candidateRefs
import leyline.bridge.interaction.shouldAutoResolve
import leyline.bridge.interaction.shouldReturnAll
import leyline.bridge.interaction.sourceEntityId
import leyline.bridge.interaction.unfilteredRefs
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.PromptCandidateRefDto
import leyline.bridge.types.ResolvedAbilityIdentity
import leyline.bridge.types.RevealZone
import leyline.bridge.types.SeatId
import leyline.bridge.types.Seating
import leyline.bridge.types.StackTargetAffectee
import leyline.bridge.types.toCandidateRefs
import leyline.game.mapping.ZoneIds
import org.apache.commons.lang3.tuple.ImmutablePair
import org.slf4j.LoggerFactory
import java.util.function.Predicate

/**
 * Owns the user-chooses-cards override surface: targeting, entity choice,
 * reveals, discards and sacrifices, and zone ordering (scry/surveil/move-to-zone).
 *
 * Every method emits one or more [PromptRequest]s via [InteractivePromptBridge]
 * and translates the client response back into Forge types. A few methods also
 * record typed [PromptSideEffect]s on the bridge's [leyline.bridge.handoff.PromptJournal]
 * ([PromptSideEffect.LegendVictim],
 * [PromptSideEffect.RevealStarted]) that downstream
 * classes (`GameEventCollector`, `StateMapper`, `TargetingHandler`) consume.
 *
 * PCHuman's `super.<method>` calls stay on `PlayerController` — the
 * overrides that need them pass the call-through as a lambda or perform the
 * super step around the coordinator call. The coordinator itself does not
 * extend `PlayerControllerHuman`.
 *
 * See [leyline.bridge.forge.PlayerController]'s KDoc for the coordinator pattern.
 */
@Suppress("LargeClass")
class TargetingCoordinator(
    private val bridge: InteractivePromptBridge,
    private val seating: Seating,
    private val viewerSeatId: SeatId = seating.humanSeat,
    private val currentSourceEntityId: () -> Int? = { null },
    private val isCastingSpell: () -> Boolean = { false },
    private val currentStackAbilityId: (SpellAbility?) -> Int? = { null },
) {
    fun cardTargetCandidate(
        optionIndex: Int,
        card: Card,
    ): TargetingCandidateValue.Card? {
        val zone = card.zone?.zoneType?.let(::revealZone) ?: return null
        val ownerSeat = card.owner.ownerSeat()
        return TargetingCandidateValue.Card(optionIndex, ForgeCardId(card.id), ZoneIds.revealZone(zone, ownerSeat))
    }

    private val log = LoggerFactory.getLogger(TargetingCoordinator::class.java)
    private val spellAffectorIids = mutableMapOf<Int, Int>()

    // -- Entity choice ---------------------------------------------------

    private fun <T : GameEntity> chooseEntityOnBoard(
        request: PromptRequest,
        options: List<T>,
        sa: SpellAbility?,
        isOptional: Boolean,
    ): T? {
        val selected = bridge.requestCompatibilityCostSelection(request, options, sa)
        val chosen = selected.handles.firstOrNull()?.let { handle -> options.first { it === handle } }
        // Forge reads null as backing out, which a mandatory effect choice does not allow.
        val mayDecline = isOptional || sa?.hostCard?.game?.canAbandonChoice(sa) == true
        return chosen ?: if (mayDecline) null else options.first()
    }

    fun <T : GameEntity> chooseSingleEntity(
        offered: FCollectionView<T>,
        sa: SpellAbility?,
        title: String?,
        isOptional: Boolean,
        hasDelayedReveal: Boolean,
        searchedSeatId: SeatId? = null,
    ): T? {
        val shown = revealedLibraryOptions(offered, sa)
        // A remembered handle can still be offered after an earlier pick changed its zone.
        val optionList = if (shown != null) offered.filter { it is Card && it.isInZone(ZoneType.Library) } else offered.toList()
        if (optionList.isEmpty()) return null
        val reveal = bridge.journal.activeRevealEntry()
        val revealedCards = optionList.filterIsInstance<Card>()
        val candidateRefs = buildCandidateRefs(optionList)
        val plan =
            ChooseSingleEntityPlanner.plan(
                ChooseSingleEntityContext(
                    sa = sa,
                    isOptional = isOptional,
                    hasDelayedReveal = hasDelayedReveal,
                    optionCount = optionList.size,
                    candidateRefs = candidateRefs,
                    activeReveal = reveal != null,
                    allCandidatesProjectable = allCandidatesProjectable(optionList),
                    definedLibraryReveal = shown != null,
                ),
            )
        when (plan.routePolicy) {
            ChooseSingleEntityRoutePolicy.MutateTopCard ->
                if (sa != null) {
                    return chooseMutateTopCard(optionList, sa, title, isOptional)
                }
            ChooseSingleEntityRoutePolicy.ActiveReveal ->
                if (reveal != null) {
                    return chooseSingleEntityFromReveal(revealedCards, isOptional, sa, title, reveal)
                }
            ChooseSingleEntityRoutePolicy.AutoReturnFirst -> {
                recordAutomaticChoice(AutomaticAnswerRule.SingleLegalOption, title ?: "Choose one", optionList, sa)
                return optionList.first()
            }
            ChooseSingleEntityRoutePolicy.Prompt -> Unit
        }

        val request =
            singleEntityRequest(
                plan,
                optionList,
                title,
                sa,
                searchedSeatId,
                candidateRefs,
                shown,
            )
        val residual = resolveUnclassified(request, optionList, sa, optional = isOptional)
        val chosen =
            if (residual != null) {
                residual.firstOrNull()?.let(optionList::get)
            } else if (request.route is ResolvedPromptRoute.CardSelect) {
                selectCards(request, optionList, sa).firstOrNull()?.let(optionList::get)
                    ?: if (isOptional) null else optionList.first()
            } else if (request.route is ResolvedPromptRoute.CompatibilityCostSelection) {
                chooseEntityOnBoard(request, optionList, sa, isOptional)
            } else {
                val idx = bridge.requestChoice(request).firstOrNull()
                if (idx != null && idx in 0 until optionList.size) {
                    optionList.get(idx)
                } else {
                    if (isOptional) null else optionList.first()
                }
            }

        recordLearnRevealIfNeeded(plan.isLearn, chosen, request.sourceEntityId?.let(::ForgeCardId))

        // Legend rule: mark all unchosen legendaries as victims for SBA_LegendRule annotation.
        if (plan.isLegendRule && chosen != null) {
            val cards = optionList.filterIsInstance<Card>()
            val victimIds = mutableListOf<ForgeCardId>()
            for (card in cards) {
                if (card !== chosen) {
                    val id = ForgeCardId(card.id)
                    TargetingCoordinator.recordLegendVictim(bridge, id)
                    victimIds += id
                }
            }
            log.info(
                "legend rule: player chose {} (id={}), victims={}",
                (chosen as? Card)?.name,
                (chosen as? Card)?.id,
                victimIds,
            )
        }

        return chosen
    }

    private fun singleEntityRequest(
        plan: ChooseSingleEntityPlan,
        options: List<GameEntity>,
        title: String?,
        sa: SpellAbility?,
        searchedSeatId: SeatId?,
        candidateRefs: List<PromptCandidateRefDto>,
        shown: List<Card>?,
    ): PromptRequest {
        val groupedSearch = groupedSearchOptionIndices(plan.semantic, sa, options)
        val semantic = if (groupedSearch != null) PromptSemantic.GroupedSearch else plan.semantic
        return PromptRequest(
            promptType = "choose_cards",
            message = title ?: "Choose one",
            options = options.map { it.entityLabel() },
            min = plan.min,
            max = plan.max,
            defaultIndex = 0,
            candidateRefs = plan.candidateRefsPolicy.candidateRefs(candidateRefs),
            unfilteredRefs = shown?.let(::buildCandidateRefs) ?: plan.candidateRefsPolicy.unfilteredRefs(candidateRefs, plan.semantic),
            route =
                PromptRouteResolver.resolve(
                    semantic,
                    hasCandidateRefs = true,
                    resolutionInput = plan.resolutionRouteInput.withLibraryPickDestination(sa, options),
                ),
            sourceEntityId = plan.sourceIdPolicy.sourceEntityId(sa),
            searchSource = searchSource(semantic, sa),
            searchedSeatId = searchedSeatId,
            searchGroupOptionIndices = groupedSearch.orEmpty(),
        )
    }

    private fun <T : GameEntity> chooseSingleEntityFromReveal(
        revealedCards: List<Card>,
        isOptional: Boolean,
        sa: SpellAbility?,
        title: String?,
        reveal: leyline.bridge.handoff.PromptJournal.RevealEntry,
    ): T? {
        val message = revealChoiceMessage(sa, title)
        val chosen =
            chooseCardsViaBridgeForReveal(
                filteredCards = CardCollection(revealedCards),
                min = if (isOptional) 0 else 1,
                max = 1,
                sa = sa,
                reveal = reveal,
                message = message,
                recordExiledUnderSource = isExileUnderSourceRevealChoice(sa, message),
            ).firstOrNull()
        @Suppress("UNCHECKED_CAST")
        return chosen as? T
    }

    private fun recordLearnRevealIfNeeded(
        isLearn: Boolean,
        chosen: GameEntity?,
        sourceId: ForgeCardId?,
    ) {
        if (!isLearn || chosen !is Card || !chosen.isInZone(ZoneType.Sideboard)) return

        val ownerSeat = chosen.owner.ownerSeat()
        chosen.game.players.map { it.ownerSeat() }.filter { it != ownerSeat }.forEach { viewer ->
            bridge.recordReveal(listOf(ForgeCardId(chosen.id)), ownerSeat, viewer, RevealZone.SIDEBOARD, sourceId)
        }
    }

    private fun <T : GameEntity> chooseMutateTopCard(
        optionList: List<T>,
        sa: SpellAbility,
        title: String?,
        isOptional: Boolean,
    ): T? {
        val labels = optionList.map { it.entityLabel() }
        val targetIndex = optionList.indexOfFirst { entity -> entity is Card && entity.id != sa.hostCard?.id }
        val request =
            PromptRequest(
                promptType = "choose_cards",
                message = title ?: "Choose creature to be on top",
                options = labels,
                min = if (isOptional) 0 else 1,
                max = 1,
                defaultIndex = targetIndex.takeIf { it >= 0 } ?: 0,
                candidateRefs = buildCandidateRefs(optionList),
                route = PromptRouteResolver.resolve(PromptSemantic.MutateTopBottom),
                sourceEntityId = sa.hostCard?.id,
            )
        val selected = selectCards(request, optionList, sa).firstOrNull()
        if (selected == null && !isOptional) return optionList.get(request.defaultIndex)
        return optionList.get(selected ?: return null)
    }

    fun <T : GameEntity> chooseEntities(
        optionList: FCollectionView<T>,
        min: Int,
        max: Int,
        title: String?,
        // Required (no default) — drops out of the SA chain into the wire as
        // sourceEntityId, which becomes SelectNReq.sourceId + the outer
        // prompt's first CardId Number parameter. Without this the panel
        // header degrades to a stub. New callers must thread the SpellAbility
        // through; pass null only if there genuinely is no source spell.
        sa: SpellAbility?,
    ): List<T> {
        if (optionList.isEmpty()) return emptyList()
        val labels = optionList.map { it.entityLabel() }
        val candidateRefs = buildCandidateRefs(optionList)
        val plan =
            ChooseEntitiesPlanner.plan(
                ChooseEntitiesContext(
                    sa = sa,
                    min = min,
                    max = max,
                    optionCount = optionList.size,
                    candidateRefs = candidateRefs,
                    allCandidatesProjectable = allCandidatesProjectable(optionList),
                ),
            )
        val reveal = bridge.journal.activeRevealEntry()
        val multiZoneSearch = plan.semantic == PromptSemantic.Search && SpellAbilityShapes.isMultiZoneLibrarySearch(sa)
        // A multi-zone search shows the revealed hand itself, so the reveal ends here
        // and a later choice in the same resolution cannot route through it.
        if (reveal != null && multiZoneSearch) bridge.journal.clearActiveReveal(reveal)
        if (reveal != null && optionList.isCoveredBy(reveal) && !multiZoneSearch) {
            val message = revealChoiceMessage(sa, title)
            val chosen =
                chooseCardsViaBridgeForReveal(
                    filteredCards = CardCollection(optionList.filterIsInstance<Card>()),
                    min = min,
                    max = max,
                    sa = sa,
                    reveal = reveal,
                    message = message,
                    recordExiledUnderSource = isExileUnderSourceRevealChoice(sa, message),
                )
            return optionList.filter { option -> chosen.any { it === option } }
        }
        if (plan.autoReturnPolicy.shouldReturnAll) {
            recordAutomaticChoice(takesAllRule(optionList.size), title ?: "Choose cards", optionList, sa, takeAll = true)
            return optionList.toList()
        }
        val groupedSearch = groupedSearchOptionIndices(plan.semantic, sa, optionList)
        val semantic = if (groupedSearch != null) PromptSemantic.GroupedSearch else plan.semantic
        val request =
            PromptRequest(
                promptType = "choose_cards",
                message = title ?: "Choose cards",
                options = labels,
                min = plan.effectiveMin,
                max = plan.effectiveMax,
                defaultIndex = 0,
                candidateRefs = plan.candidateRefsPolicy.candidateRefs(candidateRefs),
                route =
                    PromptRouteResolver.resolve(
                        semantic,
                        hasCandidateRefs = true,
                        resolutionInput = plan.resolutionRouteInput.withLibraryPickDestination(sa, optionList),
                    ),
                unfilteredRefs = plan.candidateRefsPolicy.unfilteredRefs(candidateRefs, plan.semantic),
                sourceEntityId = plan.sourceIdPolicy.sourceEntityId(sa),
                searchSource = searchSource(semantic, sa),
                searchGroupOptionIndices = groupedSearch.orEmpty(),
            )
        val residual = resolveUnclassified(request, optionList.toList(), sa, optional = plan.effectiveMin == 0)
        if (request.route is ResolvedPromptRoute.PayCosts && request.route.descriptor.manaSourcePayment == null) {
            val candidateCards = optionList.filterIsInstance<Card>()
            check(candidateCards.size == optionList.size) { "One-shot PayCosts options must be cards" }
            val selected = bridge.requestOneShotPayCosts(request, candidateCards)
            return selected.handles.map { handle -> optionList.first { it === handle } }
        }
        if (request.route is ResolvedPromptRoute.CardSelect) {
            return selectCards(request, optionList.toList(), sa).map(optionList::get)
        }
        if (request.route is ResolvedPromptRoute.CompatibilityCostSelection) {
            val selected = bridge.requestCompatibilityCostSelection(request, optionList.toList(), sa)
            return selected.handles.map { handle -> optionList.first { it === handle } }
        }
        val indices = residual ?: bridge.requestChoice(request)
        return indices.filter { it in optionList.indices }.map { optionList.get(it) }
    }

    private fun ResolutionRouteInput?.withLibraryPickDestination(
        ability: SpellAbility?,
        options: Iterable<GameEntity>,
    ): ResolutionRouteInput? {
        if (this == null || !isCompleteLibraryCardChoice || ability?.api != ApiType.Dig) return this
        // Forge's Dig puts selected cards in hand when DestinationZone is omitted.
        val destination = ZoneType.smartValueOf(ability.getParamOrDefault("DestinationZone", ZoneType.Hand.name))
        val ownLibrary = options.all { it is Card && it.zone?.player == it.controller && it.controller.ownerSeat() == viewerSeatId }
        return copy(picksGoToChoosersHand = ownLibrary && destination == ZoneType.Hand)
    }

    /** True when every option is a card the active reveal already shows the chooser. */
    private fun Iterable<GameEntity>.isCoveredBy(reveal: leyline.bridge.handoff.PromptJournal.RevealEntry): Boolean {
        val revealed = reveal.reveal.allHandCardIds.toSet()
        return all { it is Card && ForgeCardId(it.id) in revealed }
    }

    private fun SpellAbility.hasParamValue(
        name: String,
        value: String,
    ): Boolean = hasParam(name) && getParam(name).equals(value, ignoreCase = true)

    private fun groupedSearchOptionIndices(
        semantic: PromptSemantic,
        ability: SpellAbility?,
        cards: Iterable<*>,
    ): List<List<Int>>? {
        if (semantic != PromptSemantic.Search) return null
        val options = cards.toList()
        if (options.any { it !is Card }) return null
        return GroupedSearchClassifier.classify(ability, options.filterIsInstance<Card>())
    }

    private fun searchSource(
        semantic: PromptSemantic,
        ability: SpellAbility?,
    ): SearchSourceValue? {
        if (semantic != PromptSemantic.Search && semantic != PromptSemantic.GroupedSearch) return null
        val exactStackAbilityId = currentStackAbilityId(null)
        return SearchSourceValue(
            hostCardId = (ability?.hostCard?.id ?: currentSourceEntityId())?.let(::ForgeCardId),
            forgeAbilityId = exactStackAbilityId ?: ability?.id ?: 0,
            abilityOnStack = exactStackAbilityId != null,
            changeType = ability?.getParam("ChangeType"),
        )
    }

    /**
     * Reuse only the library reveal from this resolution. A card already taken by
     * an earlier category no longer belongs to the choice.
     */
    private fun revealedLibraryOptions(
        offered: Iterable<GameEntity>,
        sa: SpellAbility?,
    ): List<Card>? {
        if (!SpellAbilityShapes.isDefinedLibraryPick(sa)) return null
        val game = (offered.firstOrNull() as? Card)?.game ?: return null
        val resolving = game.stack.resolvingAbility ?: return null
        val revealed = bridge.journal.revealedLibraryCards(resolving.id)
        if (!offered.all { it is Card && ForgeCardId(it.id) in revealed }) return null
        return revealed.mapNotNull { game.findById(it.value)?.takeIf { card -> card.isInZone(ZoneType.Library) } }
    }

    /**
     * Asks once per category, as Forge does, over the revealed cards: each request shows every
     * revealed card and offers only that category's.
     */
    fun chooseCardsForEffectMultiple(
        validMap: Map<String, CardCollection>,
        sa: SpellAbility?,
        title: String?,
        isOptional: Boolean,
    ): CardCollection {
        val offered = validMap.values.flatten()
        val revealed = bridge.journal.latestRevealedCards()
        val shown =
            offered.firstOrNull()?.game?.let { game ->
                revealed.mapNotNull { game.findById(it.value) }.takeIf { cards ->
                    cards.size == revealed.size && cards.containsAll(offered)
                }
            }
        val result = CardCollection()
        try {
            for ((category, cards) in validMap) {
                result.addAll(chooseCardsForEffect(cards, sa, "$title ($category)", 0, 1, isOptional, shown))
            }
        } catch (ex: Throwable) {
            bridge.journal.clearRevealedCards()
            throw ex
        }
        // Forge asks again after an empty answer to a mandatory choice; keep the shown set for that ask.
        if (isOptional || result.isNotEmpty()) bridge.journal.clearRevealedCards()
        return result
    }

    fun chooseCardsForEffect(
        sourceList: CardCollectionView,
        sa: SpellAbility?,
        title: String?,
        min: Int,
        max: Int,
        isOptional: Boolean,
        shown: List<Card>? = null,
    ): CardCollectionView {
        if (sa != null && isPileSeparation(sa, sourceList, min, max)) return separatePiles(sourceList, title, pileSplit(sa))
        val reveal = bridge.journal.activeRevealEntry()
        val candidateRefs = buildCandidateRefs(sourceList)
        val plan =
            ChooseCardsForEffectPlanner.plan(
                ChooseCardsForEffectContext(
                    sa = sa,
                    optionCount = sourceList.size,
                    candidateRefs = candidateRefs,
                    activeReveal = reveal != null,
                    allCandidatesProjectable = allCandidatesProjectable(sourceList),
                    handCandidatesAreChoosers = sourceList.all { !it.isInZone(ZoneType.Hand) || it.isProjectableToChooser() },
                ),
            )
        if (plan.semantic == PromptSemantic.RevealChoose && reveal != null) {
            val effectiveMin = if (isOptional) 0 else min
            return chooseCardsViaBridgeForReveal(sourceList, effectiveMin, max, sa, reveal)
        }
        if (sourceList.isEmpty()) return CardCollection()
        if (plan.mandatoryChoicePolicy.shouldAutoResolve(isOptional, sourceList.size, min)) {
            recordAutomaticChoice(takesAllRule(sourceList.size), title ?: "Choose cards", sourceList, sa, takeAll = true)
            return sourceList
        }
        val effectiveMin = if (isOptional) 0 else min
        val groupedSearch = groupedSearchOptionIndices(plan.semantic, sa, sourceList)
        val semantic = if (groupedSearch != null) PromptSemantic.GroupedSearch else plan.semantic
        return chooseCardsViaBridge(
            sourceList,
            effectiveMin,
            max,
            title ?: "Choose cards",
            sa = sa,
            semantic = semantic,
            candidateRefs = plan.candidateRefsPolicy.candidateRefs(candidateRefs),
            unfilteredRefs = shown?.let(::buildCandidateRefs) ?: plan.candidateRefsPolicy.unfilteredRefs(candidateRefs, plan.semantic),
            sourceEntityId = plan.sourceIdPolicy.sourceEntityId(sa),
            forcePrompt = plan.forcePrompt,
            searchSource = searchSource(semantic, sa),
            searchGroupOptionIndices = groupedSearch.orEmpty(),
            resolutionRouteInput = plan.resolutionRouteInput,
        )
    }

    fun chooseCardsToRevealFromHand(
        min: Int,
        max: Int,
        valid: CardCollectionView,
    ): CardCollectionView =
        chooseCardsForEffect(
            valid,
            sa = null,
            title = "Choose cards to reveal",
            min = min,
            max = max.coerceAtMost(valid.size),
            isOptional = min == 0,
        )

    // -- Discard / sacrifice ---------------------------------------------

    fun choosePermanentsToSacrifice(
        sa: SpellAbility?,
        min: Int,
        max: Int,
        validTargets: CardCollectionView,
        message: String?,
    ): CardCollectionView {
        val semantic =
            if (sa?.isOffering == true || sa?.isEmerge == true) {
                PromptSemantic.SelectNCostSacrifice
            } else {
                PromptSemantic.SelectNSacrificeEffect
            }
        return chooseCardsViaBridge(
            validTargets,
            min,
            max,
            message ?: "Choose permanents to sacrifice",
            sa = sa,
            semantic = semantic,
            candidateRefs = buildCandidateRefs(validTargets),
            sourceEntityId = sa?.hostCard?.id,
            forgeAbilityId = if (semantic == PromptSemantic.SelectNSacrificeEffect) sa?.let(currentStackAbilityId) ?: 0 else 0,
        )
    }

    fun choosePermanentsToDestroy(
        min: Int,
        max: Int,
        validTargets: CardCollectionView,
        message: String?,
    ): CardCollectionView = chooseCardsViaBridge(validTargets, min, max, message ?: "Choose permanents to destroy")

    fun chooseCardsToDiscardFrom(
        sa: SpellAbility?,
        validCards: CardCollection,
        min: Int,
        max: Int,
    ): CardCollection {
        val reveal = bridge.journal.activeRevealEntry()
        if (reveal != null) {
            // Reveal-choose path: validCards is filtered while the journal entry owns the full hand.
            return chooseCardsViaBridgeForReveal(validCards, min, max, sa, reveal)
        }
        return chooseCardsViaBridge(
            validCards,
            min,
            max,
            "Choose cards to discard",
            sa = sa,
            semantic = PromptSemantic.SelectNDiscard,
            candidateRefs = buildCandidateRefs(validCards),
            sourceEntityId = sa?.hostCard?.id,
        )
    }

    fun chooseCardsToDiscardFrom(
        discarder: Player,
        sa: SpellAbility?,
        validCards: CardCollection,
        min: Int,
        max: Int,
        revealedHand: Iterable<CardView>?,
    ): CardCollection {
        val reveal =
            bridge.journal.activeRevealEntry()
                ?: revealFromVisibleHand(discarder, revealedHand, SpellAbilityShapes.isPrivateHandLook(sa))
        if (reveal != null) {
            return chooseCardsViaBridgeForReveal(validCards, min, max, sa, reveal)
        }
        return chooseCardsViaBridge(
            validCards,
            min,
            max,
            "Choose cards to discard",
            sa = sa,
            semantic = PromptSemantic.SelectNDiscard,
            candidateRefs = buildCandidateRefs(validCards),
            sourceEntityId = sa?.hostCard?.id,
        )
    }

    private fun revealFromVisibleHand(
        discarder: Player,
        revealedHand: Iterable<CardView>?,
        lookOnly: Boolean,
    ): leyline.bridge.handoff.PromptJournal.RevealEntry? {
        val visible = revealedHand?.toList().orEmpty()
        if (visible.isEmpty()) return null
        val visibleIds = visible.map { ForgeCardId(it.id) }
        // The effect discloses exactly these cards to the chooser, even when it discloses only part of the hand.
        val ownerSeat = discarder.ownerSeat()
        TargetingCoordinator.startReveal(bridge, visibleIds, ownerSeat, lookOnly)
        return bridge.journal.activeRevealEntry()
    }

    fun chooseCardsToDiscardToMaximumHandSize(
        nDiscard: Int,
        hand: CardCollectionView,
    ): CardCollection =
        chooseCardsViaBridge(
            CardCollection(hand),
            nDiscard,
            nDiscard,
            "Discard to hand size (select $nDiscard)",
            semantic = PromptSemantic.SelectNDiscardCleanup,
            candidateRefs = buildCandidateRefs(hand),
        )

    /**
     * "Discard N cards unless you discard a card of a type": one selection over the hand,
     * valid as N cards or as any selection holding a card of the type, as Forge's own
     * choice accepts it. A refused selection is asked again. Cards of the type come first,
     * so an automatic answer taking the first card discards one of them.
     */
    fun chooseCardsToDiscardUnlessType(
        min: Int,
        hand: CardCollectionView,
        param: Array<String>,
        sa: SpellAbility,
    ): CardCollectionView {
        val count = min.coerceAtMost(hand.size)
        val matches = { card: Card -> card.isValid(param, sa.activatingPlayer, sa.hostCard, sa) }
        val (matching, other) = hand.partition(matches)
        val cards = CardCollection(matching + other)
        val fewest = if (matching.isEmpty()) count else 1
        val message = "Discard $count cards, or a ${param.joinToString(" or ")} card"
        repeat(MAX_REFUSED_DISCARDS) {
            val chosen =
                chooseCardsViaBridge(
                    cards,
                    fewest,
                    count,
                    message,
                    sa = sa,
                    semantic = PromptSemantic.SelectNDiscard,
                    candidateRefs = buildCandidateRefs(cards),
                    sourceEntityId = sa.hostCard?.id,
                )
            if (chosen.size == count || chosen.any(matches)) return chosen
            log.info("Discard unless type: refused {} of {} cards with none of {}", chosen.size, count, param.toList())
        }
        return CardCollection(matching.take(1).ifEmpty { other.take(count) })
    }

    // -- Reveal ------------------------------------------------------------

    /**
     * Record revealed card IDs for the annotation pipeline and for a choice per
     * card category among them ([chooseCardsForEffectMultiple], [revealedLibraryOptions]). Whole-hand reveals
     * also arm reveal-choose state so follow-up prompts can emit the full
     * `unfilteredIds` list. The caller is responsible for the super.reveal
     * delegation (GUI display).
     */
    fun captureReveal(
        cards: CardCollectionView,
        zone: ZoneType,
        owner: Player,
        lookOnly: Boolean = false,
        look: Boolean = false,
    ) {
        if (cards.isEmpty()) return
        val cardIds = cards.map { ForgeCardId(it.id) }
        recordLatestReveal(cardIds, zone, owner.game, lookOnly)
        val ownerSeat = owner.ownerSeat()
        // One effect can show cards of several players while [owner] names only the first card's.
        cards.groupBy { RevealKnowledge.knower(it, zone, look) }.forEach { (knower, known) ->
            recordOwnedReveal(known.map { ForgeCardId(it.id) }, knower.ownerSeat(), zone, lookOnly)
        }
        if (viewerSeatId != ownerSeat && zone == ZoneType.Hand && revealsWholeCurrentHand(cardIds, owner)) {
            TargetingCoordinator.startReveal(bridge, cardIds, ownerSeat, lookOnly)
        }
    }

    fun captureReveal(
        cards: List<CardView>,
        zone: ZoneType,
        owner: PlayerView,
        players: Iterable<Player>,
        lookOnly: Boolean = false,
        look: Boolean = false,
    ) {
        if (cards.isEmpty()) return
        val ownerPlayer = players.firstOrNull { owner.id == it.id } ?: return
        val cardIds = cards.map { ForgeCardId(it.id) }
        recordLatestReveal(cardIds, zone, ownerPlayer.game, lookOnly)
        val ownerSeat = ownerPlayer.ownerSeat()
        cards.groupBy { RevealKnowledge.knowerId(it, zone, look) ?: owner.id }.forEach { (knowerId, known) ->
            val knower = players.firstOrNull { knowerId == it.id } ?: return@forEach
            recordOwnedReveal(known.map { ForgeCardId(it.id) }, knower.ownerSeat(), zone, lookOnly)
        }
        if (viewerSeatId != ownerSeat && zone == ZoneType.Hand && revealsWholeCurrentHand(cardIds, ownerPlayer)) {
            TargetingCoordinator.startReveal(bridge, cardIds, ownerSeat, lookOnly)
        }
    }

    private fun recordLatestReveal(
        cardIds: List<ForgeCardId>,
        zone: ZoneType,
        game: Game,
        lookOnly: Boolean,
    ) {
        val libraryResolutionId = if (zone == ZoneType.Library && !lookOnly) game.stack.resolvingAbility?.id else null
        bridge.journal.recordRevealedCards(cardIds, libraryResolutionId)
    }

    private fun recordOwnedReveal(
        cardIds: List<ForgeCardId>,
        ownerSeat: SeatId,
        zone: ZoneType,
        lookOnly: Boolean,
    ) {
        bridge.recordReveal(
            cardIds,
            ownerSeat,
            viewerSeatId,
            revealZone(zone),
            currentSourceEntityId()?.takeIf { it > 0 }?.let(::ForgeCardId),
            lookOnly,
        )
    }

    private fun revealsWholeCurrentHand(
        cardIds: List<ForgeCardId>,
        owner: Player,
    ): Boolean {
        val handIds = owner.getZone(ZoneType.Hand).cards.map { ForgeCardId(it.id) }
        return handIds.isNotEmpty() && cardIds.size == handIds.size && cardIds.toSet() == handIds.toSet()
    }

    @Suppress("ElseCaseInsteadOfExhaustiveWhen")
    private fun revealZone(zone: ZoneType): RevealZone? =
        when (zone) {
            ZoneType.Hand -> RevealZone.HAND
            ZoneType.Library -> RevealZone.LIBRARY
            ZoneType.Sideboard -> RevealZone.SIDEBOARD
            ZoneType.Graveyard -> RevealZone.GRAVEYARD
            ZoneType.Battlefield -> RevealZone.BATTLEFIELD
            ZoneType.Exile -> RevealZone.EXILE
            ZoneType.Command -> RevealZone.COMMAND
            ZoneType.Stack -> RevealZone.STACK
            else -> null
        }

    // -- Zone ordering ----------------------------------------------------

    fun arrangeForScry(topN: CardCollection): ImmutablePair<CardCollection, CardCollection> =
        arrangeTopNCards(
            topN,
            label = "Scry",
            awayZone = "Bottom of library",
            singleAwayPrompt = { name -> "Scry: Put $name on top or bottom?" },
            multiAwayPrompt = "Scry: Select cards to put on bottom of library",
        )

    fun arrangeForSurveil(topN: CardCollection): ImmutablePair<CardCollection, CardCollection> =
        arrangeTopNCards(
            topN,
            label = "Surveil",
            awayZone = "Graveyard",
            singleAwayPrompt = { name -> "Surveil: Put $name on top or into graveyard?" },
            multiAwayPrompt = "Surveil: Select cards to put into graveyard",
        )

    fun orderMoveToZoneList(
        cards: CardCollectionView,
        zone: ZoneType,
        sa: SpellAbility?,
    ): CardCollectionView {
        if (cards.size <= 1) return cards
        if (!zone.isDeck) return cards
        val semantic = orderSemantic(sa)
        val labels = cards.map { it.name }
        val request =
            PromptRequest(
                promptType = "choose_cards",
                message = "Order cards being put into ${zone.name.lowercase()}",
                options = labels,
                min = cards.size,
                max = cards.size,
                defaultIndex = 0,
                candidateRefs = buildCandidateRefs(cards),
                route = PromptRouteResolver.resolve(semantic, hasCandidateRefs = true),
                sourceEntityId = sa?.hostCard?.id ?: currentSourceEntityId()?.takeIf { it > 0 },
            )
        check(request.route is ResolvedPromptRoute.Order) { "Library order must bind an Order route" }
        val handles = cards.filterIsInstance<Card>()
        check(handles.size == cards.size) { "Order route requires card options" }
        val ordered = CardCollection(bridge.requestOrder(request, handles, orderMoveIntent(handles, zone, semantic)).handles)
        if (semantic == PromptSemantic.OrderForTop && zone.isDeck) {
            return CardCollection(ordered.reversed())
        }
        return ordered
    }

    private fun orderMoveIntent(
        cards: List<Card>,
        zone: ZoneType,
        semantic: PromptSemantic,
    ): OrderMoveIntent? {
        if (semantic != PromptSemantic.OrderForTop || !zone.isDeck || cards.any { !it.isInZone(ZoneType.Hand) }) return null
        val owner = cards.firstOrNull()?.owner ?: return null
        if (cards.any { it.owner != owner }) return null
        val ownerSeat = owner.ownerSeat()
        return OrderMoveIntent(
            seatId = ownerSeat,
            forgeCardIds = cards.map { ForgeCardId(it.id) },
            putOnTop = true,
        )
    }

    private fun orderSemantic(sa: SpellAbility?): PromptSemantic =
        if (isLibraryBottomOrder(sa)) PromptSemantic.OrderForBottom else PromptSemantic.OrderForTop

    private fun isLibraryBottomOrder(sa: SpellAbility?): Boolean {
        val explicitPosition =
            if (sa?.api == ApiType.Dig) {
                libraryPosition(sa, "LibraryPosition2")
                    ?: libraryPosition(sa, "LibraryPosition")
                    ?: libraryPosition(sa, "RevealedLibraryPosition")
            } else {
                libraryPosition(sa, "LibraryPosition")
                    ?: libraryPosition(sa, "RevealedLibraryPosition")
            }
        if (explicitPosition != null) return explicitPosition < 0
        return sa?.api == ApiType.Dig
    }

    private fun libraryPosition(
        sa: SpellAbility?,
        param: String,
    ): Int? {
        if (sa == null || !sa.hasParam(param)) return null
        return runCatching { AbilityUtils.calculateAmount(sa.hostCard, sa.getParam(param), sa) }.getOrNull()
    }

    // -- Interactive target selection ------------------------------------

    /** Forge has already applied [filter] to [validTargets]; players are added here, so it is applied to them here. */
    fun selectTargets(
        validTargets: List<Card>,
        sa: SpellAbility,
        mandatory: Boolean,
        numTargets: Int?,
        filter: Predicate<GameObject>? = null,
        changesTargets: Boolean = false,
    ): TargetSelectionResult {
        val tgt = sa.targetRestrictions ?: return TargetSelectionResult(false, true)
        val minTargets = numTargets ?: sa.minTargets
        val maxTargets = numTargets ?: sa.maxTargets

        val allCandidates: List<GameEntity> =
            buildList {
                for (p in sa.activatingPlayer.game.players) {
                    if (sa.canTarget(p) && filter?.test(p) != false) add(p)
                }
                addAll(validTargets)
            }

        log.info(
            "selectTargetsInteractively: spell={} candidates={} ({}p+{}c) mandatory={} min={} max={}",
            sa.hostCard?.name,
            allCandidates.map { it.name },
            allCandidates.count { it is Player },
            validTargets.size,
            mandatory,
            minTargets,
            maxTargets,
        )

        if (allCandidates.isEmpty()) return TargetSelectionResult(minTargets == 0, true)

        val labels =
            allCandidates.map { entity ->
                when (entity) {
                    is Card -> {
                        val zone =
                            entity.zone
                                ?.zoneType
                                ?.name
                                .orEmpty()
                        val ctrl = entity.controller?.name.orEmpty()
                        "${entity.name} ($zone, $ctrl)"
                    }
                    is Player -> entity.name
                    else -> entity.toString()
                }
            }
        val candidateRefs = buildCandidateRefs(allCandidates)
        val prompt =
            tgt.vtSelection?.takeIf { it.isNotBlank() }
                ?: "Choose target for ${sa.hostCard?.name ?: sa}"

        val numAlreadyTargeted = sa.targets.size
        val stillNeeded = maxTargets - numAlreadyTargeted
        val minNeeded = (minTargets - numAlreadyTargeted).coerceAtLeast(0)

        val request =
            PromptRequest(
                promptType = "choose_cards",
                message = prompt,
                options = labels,
                min = minNeeded.coerceAtMost(allCandidates.size),
                max = stillNeeded.coerceAtMost(allCandidates.size),
                defaultIndex = 0,
                candidateRefs = candidateRefs,
                route = PromptRouteResolver.resolve(PromptSemantic.TargetSelection),
                sourceEntityId = sa.hostCard?.id,
                targetIndex = targetGroupIndex(sa),
                targetPromptId = effectiveTargetPromptId(sa),
                mandatoryTargets = mandatory && changesTargets,
                isTriggeredAbility = sa.isTrigger,
                forgeAbilityId = if (sa.isTrigger) sa.id else 0,
            )
        val indices = bridge.requestChoice(request, targetingSa = sa)

        if (indices.isEmpty() && mandatory && minTargets > 0) {
            return TargetSelectionResult(false, false)
        }

        applySelectedTargets(sa, allCandidates, indices)

        val chosen = indices.isNotEmpty() || minTargets == 0
        // One bridge request represents the client's complete submitted set.
        // Forge's desktop picker may call back once per target, but this path
        // returns the whole group after SubmitTargetsReq.
        return TargetSelectionResult(chosen, true)
    }

    // -- Private helpers --------------------------------------------------

    private fun applySelectedTargets(
        sa: SpellAbility,
        candidates: List<GameEntity>,
        indices: List<Int>,
    ) {
        indices.forEach { candidateIndex ->
            candidates.getOrNull(candidateIndex)?.let(sa.targets::add)
        }
    }

    /**
     * Record a completed target group and return the affectee order used by TargetSpec projection.
     * Before its division is asked, a group is recorded [withDistributions] false.
     */
    fun recordCompletedTargetSpec(
        sa: SpellAbility,
        withDistributions: Boolean = true,
    ): List<DistributionTargetRef> {
        val spellCard = sa.hostCard ?: return emptyList()
        val groupIndex = targetGroupIndex(sa)
        val isStackAbility = !isSpellTargeting(sa)
        val chosen = TargetGroupShapes.affectees(sa) { it.ownerSeat().value }
        val affectees = if (withDistributions) chosen else chosen.map { it.copy(distribution = null) }
        if (affectees.isEmpty()) return emptyList()
        // Resolve the spell card's iid here, while the spell is still on the
        // stack. Re-deriving from the live bridge at TargetSpec emission time
        // is unsafe for multi-target spells: per-group TargetSpecs are emitted
        // across multiple GSM drains, and the spell's iid changes when it
        // leaves the stack (e.g. Stack→Graveyard at resolve), which would
        // split the per-group entries onto two iids. Stack abilities use
        // a stack-ability surrogate iid that's stable across drains, resolved
        // at emission time from `forgeAbilityId` (see StateMapper).
        val affectorIid =
            if (isStackAbility) {
                0
            } else {
                if (groupIndex == 1) {
                    resolveSpellAffectorIid(spellCard.id).also { spellAffectorIids[spellCard.id] = it }
                } else {
                    spellAffectorIids[spellCard.id]
                        ?: resolveSpellAffectorIid(spellCard.id).also { spellAffectorIids[spellCard.id] = it }
                }
            }
        val abilityIdentity = bridge.resolveAbilityIdentity(sa)
        bridge.addPendingTargetSpec(
            InteractivePromptBridge.PendingTarget(
                spellForgeCardId = spellCard.id,
                spellName = spellCard.name,
                index = groupIndex,
                affectorInstanceIdAtRecord = affectorIid,
                affectees = affectees,
                isStackAbility = isStackAbility,
                promptId = effectiveTargetPromptId(sa, abilityIdentity),
                abilityIdentity =
                    if (SpellAbilityShapes.isReconfigureAttach(sa)) {
                        abilityIdentity?.copy(abilityGrpId = leyline.game.data.KeywordAbilityIds.RECONFIGURE_ATTACH)
                    } else {
                        abilityIdentity
                    },
                forgeAbilityId = targetOwnerId(sa, isStackAbility, affectees),
            ),
        )
        return affectees.mapNotNull { affectee ->
            affectee.cardId?.let { DistributionTargetRef.Card(ForgeCardId(it)) }
                ?: affectee.seatId?.let { DistributionTargetRef.Player(SeatId(it)) }
        }
    }

    /** Remove a pre-allocation target fact when Forge abandons the divided choice. */
    fun discardCompletedTargetSpec(sa: SpellAbility) {
        val spellCard = sa.hostCard ?: return
        val groupIndex = targetGroupIndex(sa)
        bridge.removePendingTargetSpecs { spec ->
            val ownerId = targetOwnerId(sa, spec.isStackAbility, spec.affectees)
            spec.spellForgeCardId == spellCard.id && spec.index == groupIndex && spec.forgeAbilityId == ownerId
        }
    }

    /** A stack-targeting subability belongs to its root or to the wrapper already on the stack. */
    private fun targetOwnerId(
        sa: SpellAbility,
        isStackAbility: Boolean,
        affectees: List<StackTargetAffectee>,
    ): Int =
        if (isStackAbility && affectees.any { it.stackAbilityId != null }) {
            TargetGroupShapes.stackEntryAbilityId(sa.activatingPlayer.game, sa.rootAbility.id) ?: sa.rootAbility.id
        } else {
            sa.id
        }

    private fun isSpellTargeting(sa: SpellAbility): Boolean {
        if (isCastingSpell() || sa.rootAbility.isSpell) return true
        val host = sa.hostCard ?: return false
        return sa.activatingPlayer.game.stack.any { entry ->
            entry.isSpell && entry.sourceCard?.id == host.id
        }
    }

    private fun resolveSpellAffectorIid(spellCardId: Int): Int = bridge.forgeIidResolver?.invoke(ForgeCardId(spellCardId))?.value ?: 0

    internal fun effectiveTargetPromptId(
        sa: SpellAbility,
        abilityIdentity: ResolvedAbilityIdentity? = bridge.resolveAbilityIdentity(sa),
    ): Int = TargetGroupShapes.promptId(sa, abilityIdentity)

    internal fun targetGroupIndex(sa: SpellAbility): Int = TargetGroupShapes.groupIndex(sa)

    private fun arrangeTopNCards(
        topN: CardCollection,
        label: String,
        awayZone: String,
        singleAwayPrompt: (String) -> String,
        multiAwayPrompt: String,
    ): ImmutablePair<CardCollection, CardCollection> {
        if (topN.isEmpty()) return ImmutablePair.of(null, null)
        val refs = buildCandidateRefs(topN)
        val groupingSemantic =
            when (label) {
                "Surveil" -> PromptSemantic.GroupingSurveil
                else -> PromptSemantic.GroupingScry
            }
        val request =
            PromptRequest(
                promptType = if (topN.size == 1) "confirm" else "choose_cards",
                message = if (topN.size == 1) singleAwayPrompt(topN[0].name) else multiAwayPrompt,
                options = if (topN.size == 1) listOf("Top of library", awayZone) else topN.map { it.name },
                min = if (topN.size == 1) 1 else 0,
                max = if (topN.size == 1) 1 else topN.size,
                defaultIndex = 0,
                candidateRefs = refs,
                route = PromptRouteResolver.resolve(groupingSemantic),
                groupingSource = groupingSource(),
            )
        val grouping = bridge.requestGrouping(request, topN.toList())
        val toAway = CardCollection(grouping.awayHandles)
        val toTop = CardCollection(grouping.topHandles)
        if (toTop.size > 1) {
            val topLabels = toTop.map { it.name }
            val orderReq =
                PromptRequest(
                    promptType = "order",
                    message = "Order cards for top of library (first = top)",
                    options = topLabels,
                    min = toTop.size,
                    max = toTop.size,
                    defaultIndex = 0,
                    candidateRefs = buildCandidateRefs(toTop),
                    route = PromptRouteResolver.resolve(PromptSemantic.OrderForTop),
                    sourceEntityId = currentSourceEntityId()?.takeIf { it > 0 },
                )
            val ordered = CardCollection(bridge.requestOrder(orderReq, toTop.toList()).handles)
            bridge.finalizeGroupingArrangement(grouping, ordered.toList(), toAway.toList())
            return ImmutablePair.of(ordered, if (toAway.isEmpty()) null else toAway)
        }
        bridge.finalizeGroupingArrangement(grouping, toTop.toList(), toAway.toList())
        return ImmutablePair.of(
            if (toTop.isEmpty()) null else toTop,
            if (toAway.isEmpty()) null else toAway,
        )
    }

    /** Forge's TwoPiles separator answers pile 1 as a free subset of every card in the pool. */
    private fun isPileSeparation(
        sa: SpellAbility?,
        sourceList: CardCollectionView,
        min: Int,
        max: Int,
    ): Boolean = sa?.api == ApiType.TwoPiles && sourceList.isNotEmpty() && min == 0 && max == sourceList.size

    /** Forge's `FaceDown$ One` hides pile 1, the separator's chosen cards. */
    private fun pileSplit(sa: SpellAbility): PileSplit =
        when {
            sa.getParamOrDefault("FaceDown", "False") == "One" -> PileSplit.FaceDownAndFaceUp
            sa.getParam("Zone") == "Battlefield" && sa.getParam("ValidCards") == "Permanent" -> PileSplit.PlayerPermanents
            else -> PileSplit.Ordinary
        }

    /** Returns pile 1: the cards the separator puts in the first group. */
    private fun separatePiles(
        pool: CardCollectionView,
        title: String?,
        split: PileSplit,
    ): CardCollectionView {
        val request =
            PromptRequest(
                promptType = "choose_cards",
                message = title ?: "Divide cards into two piles",
                options = pool.map { it.name },
                min = 0,
                max = pool.size,
                defaultIndex = 0,
                candidateRefs = buildCandidateRefs(pool),
                route = PromptRouteResolver.resolve(PromptSemantic.GroupingPiles),
                groupingSource = groupingSource(),
                pileSplit = split,
            )
        return CardCollection(bridge.requestGrouping(request, pool.toList()).topHandles)
    }

    private fun groupingSource(): GroupingSourceValue? {
        val stackAbilityId = currentStackAbilityId(null)
        val hostCardId = currentSourceEntityId()?.takeIf { it > 0 }?.let(::ForgeCardId)
        return GroupingSourceValue(hostCardId, stackAbilityId ?: 0, stackAbilityId != null)
            .takeIf { it.hostCardId != null || it.abilityOnStack }
    }

    /**
     * Common bridge-based card-selection prompt. Public for the `chooseCardsForCost`
     * override, which is structurally a "pick N cards from this list" prompt and
     * shares the same protocol shape — but conceptually a cost-payment override, so
     * it lives on [leyline.bridge.forge.PlayerController].
     */
    @Suppress("LongParameterList") // mirrors PromptRequest's cost-selection surface
    fun chooseCardsViaBridge(
        cards: CardCollectionView,
        min: Int,
        max: Int,
        message: String,
        sa: SpellAbility? = null,
        semantic: PromptSemantic = PromptSemantic.Generic,
        candidateRefs: List<PromptCandidateRefDto> = emptyList(),
        unfilteredRefs: List<PromptCandidateRefDto> = emptyList(),
        sourceEntityId: Int? = null,
        forcePrompt: Boolean = false,
        costSelectionWeights: List<Int> = emptyList(),
        minSelectionWeight: Int? = null,
        tapPayment: TapPaymentDescriptor? = null,
        payCostsPromptSource: PayCostsPromptSourceInput? = null,
        searchSource: SearchSourceValue? = null,
        searchGroupOptionIndices: List<List<Int>> = emptyList(),
        resolutionRouteInput: ResolutionRouteInput? = null,
        forgeAbilityId: Int = 0,
        isCostSelection: Boolean = false,
        graveyardExileFilter: GraveyardExileFilter? = null,
    ): CardCollection {
        if (cards.isEmpty()) return CardCollection()
        val effectiveMax = max.coerceAtMost(cards.size)
        val effectiveMin = min.coerceAtLeast(0).coerceAtMost(effectiveMax)
        if (effectiveMax == 0) return CardCollection()
        if (!forcePrompt && cards.size <= effectiveMin) {
            recordAutomaticChoice(takesAllRule(cards.size), message, cards, sourceEntityId = sourceEntityId, takeAll = true)
            return CardCollection(cards)
        }
        val labels = cards.map { it.name }
        val request =
            PromptRequest(
                promptType = "choose_cards",
                message = message,
                options = labels,
                min = effectiveMin,
                max = effectiveMax,
                defaultIndex = 0,
                candidateRefs = candidateRefs,
                unfilteredRefs = unfilteredRefs,
                route =
                    PromptRouteResolver.resolve(
                        semantic,
                        candidateRefs.isNotEmpty(),
                        resolutionRouteInput,
                        tapPayment,
                    ),
                sourceEntityId = sourceEntityId,
                forgeAbilityId = forgeAbilityId,
                isCostSelection = isCostSelection,
                costSelectionWeights = costSelectionWeights,
                minSelectionWeight = minSelectionWeight,
                payCostsPromptSource = payCostsPromptSource,
                graveyardExileFilter = graveyardExileFilter,
                searchSource = searchSource,
                searchGroupOptionIndices = searchGroupOptionIndices,
            )
        val residual = resolveUnclassified(request, cards.toList(), sa, optional = effectiveMin == 0)
        if (request.route is ResolvedPromptRoute.PayCosts && request.route.descriptor.manaSourcePayment == null) {
            return CardCollection(bridge.requestOneShotPayCosts(request, cards.toList()).handles)
        }
        if (request.route is ResolvedPromptRoute.CardSelect) {
            return CardCollection(selectCards(request, cards.toList(), sa).map(cards::get))
        }
        if (request.route is ResolvedPromptRoute.CompatibilityCostSelection) {
            val indices = bridge.requestCompatibilityCostSelection(request, cards.toList(), sa).optionIndices
            return CardCollection(indices.filter { it in 0 until cards.size }.map(cards::get))
        }
        val indices = residual ?: bridge.requestChoice(request)
        val result = CardCollection()
        for (idx in indices) {
            if (idx in 0 until cards.size) result.add(cards.get(idx))
        }
        return result
    }

    /**
     * Reveal-choose bridge path: binds exact selectable handles to the active reveal entry.
     */
    private fun chooseCardsViaBridgeForReveal(
        filteredCards: CardCollectionView,
        min: Int,
        max: Int,
        sa: SpellAbility?,
        reveal: leyline.bridge.handoff.PromptJournal.RevealEntry,
        message: String = revealChoiceMessage(sa, null),
        recordExiledUnderSource: Boolean = false,
    ): CardCollection {
        val candidateRefs = buildCandidateRefs(filteredCards)
        val effectiveMin = if (filteredCards.isEmpty()) 0 else min.coerceAtLeast(0)
        val effectiveMax = if (filteredCards.isEmpty()) 0 else max.coerceAtMost(filteredCards.size)
        val request =
            PromptRequest(
                promptType = "choose_cards",
                message = message,
                options = filteredCards.map { it.name },
                min = effectiveMin,
                max = effectiveMax.coerceAtLeast(effectiveMin),
                defaultIndex = 0,
                candidateRefs = candidateRefs,
                route = PromptRouteResolver.resolve(PromptSemantic.RevealChoose),
                sourceEntityId = sa?.hostCard?.id ?: currentSourceEntityId()?.takeIf { it > 0 },
            )
        val handles = filteredCards.toList()
        // An unpublished prompt never builds the window, so its fallback answers it as before.
        val misfit = if (bridge.publishesPrompts()) RevealChoiceWindowCapture.misfit(request, handles, reveal) else null
        misfit?.let { reason ->
            // The reveal cannot hold these options, so it is over; a later choice must not reuse it.
            bridge.journal.clearActiveReveal(reveal)
            val chosen = askPlainChoice(request, handles, sa, reason).map(handles::get)
            val source = request.sourceEntityId?.let(::ForgeCardId)
            if (recordExiledUnderSource && source != null) {
                chosen.forEach { bridge.journal.record(PromptSideEffect.ExiledUnderSource(ForgeCardId(it.id), source)) }
            }
            return CardCollection(chosen)
        }
        return CardCollection(
            bridge
                .requestRevealChoice(
                    request,
                    handles,
                    reveal,
                    recordExiledUnderSource,
                ).handles,
        )
    }

    private fun revealChoiceMessage(
        sa: SpellAbility?,
        title: String?,
    ): String =
        when {
            !title.isNullOrBlank() -> title
            sa?.api == ApiType.ChangeZone && sa.hasParamValue("Destination", "Exile") -> "Choose a card to exile"
            else -> "Choose a card to discard"
        }

    private fun isExileUnderSourceRevealChoice(
        sa: SpellAbility?,
        message: String,
    ): Boolean = sa?.let(::isExileUnderSourceChangeZone) ?: message.contains("exile", ignoreCase = true)

    private fun isExileUnderSourceChangeZone(sa: SpellAbility): Boolean =
        sa.api == ApiType.ChangeZone &&
            sa.hasParamValue("Destination", "Exile") &&
            (sa.hasParamValue("Duration", "UntilHostLeavesPlay") || sa.hasParam("IsCurse"))

    private fun buildCandidateRefs(entities: Iterable<GameEntity>): List<PromptCandidateRefDto> = entities.toCandidateRefs()

    /**
     * Answers a resolution choice outside a typed route: a choice among cards outside the
     * game is asked by card definition ([chooseOutsideGameCards]); any other asks over the
     * options the chooser can be shown through the entity-selection route, or records the
     * automatic answer when the shown options leave nothing to choose. Returns original
     * option indices, or null when [request] has a typed route.
     */
    private fun resolveUnclassified(
        request: PromptRequest,
        options: List<GameEntity>,
        sa: SpellAbility?,
        optional: Boolean,
    ): List<Int>? {
        if (!UnclassifiedEntityChoicePolicy.applies(request)) return null
        chooseOutsideGameCards(request, options, sa)?.let { return it }
        val disposition =
            UnclassifiedEntityChoicePolicy.decide(
                request,
                optional,
                showable = options.map { it.isShowableToChooser() },
                selectable = options.map { !it.isSectionHeader() },
            ) ?: return null
        return when (disposition) {
            is UnclassifiedEntityChoicePolicy.Disposition.Automatic -> {
                val rule = disposition.rule
                if (rule != null) {
                    bridge.recordAutomaticAnswer(request, rule, disposition.indices)
                } else {
                    bridge.recordGapAnswer(request, PromptOptionGap.HiddenCandidates, disposition.hidden, disposition.indices)
                }
                disposition.indices
            }
            is UnclassifiedEntityChoicePolicy.Disposition.Ask -> {
                if (disposition.hidden.isNotEmpty()) {
                    bridge.recordOptionGap(request, PromptOptionGap.HiddenCandidates, disposition.hidden)
                }
                val shown = disposition.shown
                val entities = shown.map(options::get)
                val selection =
                    request.copy(
                        options = shown.map(request.options::get),
                        min = request.min.coerceAtMost(shown.size),
                        max = request.max.coerceAtMost(shown.size),
                        defaultIndex = 0,
                        candidateRefs = entities.toCandidateRefs(),
                        unfilteredRefs = emptyList(),
                        route = ResolvedPromptRoute.CompatibilityCostSelection(request.route.semantic),
                    )
                val chosen =
                    bridge
                        .requestCompatibilityCostSelection(selection, entities, sa)
                        .optionIndices
                        .mapNotNull(shown::getOrNull)
                        .distinct()
                // A timed-out or non-interactive prompt answers with one default index; a mandatory choice still needs its count.
                val missing = if (optional) 0 else selection.min - chosen.size
                if (missing <= 0) chosen else chosen + (shown - chosen.toSet()).take(missing)
            }
        }
    }

    /**
     * Asks a choice among cards outside the game, such as a spellbook draft, by card
     * definition: those cards have no object the chooser could be shown. Returns original
     * option indices, or null when some option is in a zone or two share a definition.
     */
    private fun chooseOutsideGameCards(
        request: PromptRequest,
        options: List<GameEntity>,
        sa: SpellAbility?,
    ): List<Int>? {
        if (options.isEmpty() || options.any { it !is Card || it.zone != null }) return null
        val grpIds = options.map { bridge.resolveCardGrpId(it as Card) }
        if (grpIds.any { it == 0 } || grpIds.distinct().size != grpIds.size) return null
        val max = request.max.coerceIn(0, options.size)
        val min = request.min.coerceIn(0, max)
        if (max == 0) return emptyList()
        val chosen =
            bridge
                .requestStaticChoice(
                    PromptRequest(
                        promptType = request.promptType,
                        message = request.message,
                        options = request.options,
                        min = min,
                        max = max,
                        route = PromptRouteResolver.resolve(PromptSemantic.OutsideGameCardChoice),
                        staticOptionIds = grpIds,
                        // Like the dungeon choice, name the resolving stack object: an ability by its instance.
                        sourceEntityId = request.sourceEntityId ?: currentSourceEntityId()?.takeIf { it > 0 },
                        askingAbility = bridge.askingAbility(sa),
                    ),
                ).filter { it in options.indices }
                .distinct()
        // A timed-out or non-interactive prompt may answer short; a mandatory choice still needs its count.
        val missing = min - chosen.size
        return if (missing <= 0) chosen else chosen + (options.indices - chosen.toSet()).take(missing)
    }

    /**
     * Asks [request] through its card-select family, or through [askPlainChoice] when the
     * family cannot fit [options]. Returns original option indices.
     */
    private fun selectCards(
        request: PromptRequest,
        options: List<GameEntity>,
        sa: SpellAbility?,
    ): List<Int> {
        val cards = options.filterIsInstance<Card>()
        // An unpublished prompt never builds the window, so its fallback answers it as before.
        val misfit =
            when {
                !bridge.publishesPrompts() -> null
                cards.size != options.size -> "CardSelect options must be cards"
                else -> CardSelectWindowCapture.misfit(request, cards)
            }
        if (misfit != null) return askPlainChoice(request, options, sa, misfit)
        return bridge
            .requestCardSelect(request, cards)
            .handles
            .map { handle -> options.indexOfFirst { it === handle } }
            .filter { it >= 0 }
    }

    /**
     * Counts a [PromptOptionGap.FamilyMisfit] and asks a plain choice over every option of
     * [request]: an entity selection when the chooser can be shown every option, otherwise a
     * named choice over the option labels. Returns original option indices.
     */
    private fun askPlainChoice(
        request: PromptRequest,
        options: List<GameEntity>,
        sa: SpellAbility?,
        misfit: String,
    ): List<Int> {
        check(options.size == request.options.size) { "A plain choice needs one label per option" }
        // Section headers are labels, not answers.
        val answers = options.indices.filterNot { options[it].isSectionHeader() }
        bridge.recordOptionGap(request, PromptOptionGap.FamilyMisfit, answers, misfit)
        // Forge asked for no card, so there is nothing to choose.
        if (answers.isEmpty() || request.max <= 0) return emptyList()
        val entities = answers.map(options::get)
        val min = request.min.coerceIn(0, answers.size)
        val max = request.max.coerceIn(min, answers.size)
        val plain =
            request.copy(
                options = answers.map(request.options::get),
                min = min,
                max = max,
                defaultIndex = 0,
                candidateRefs = emptyList(),
                unfilteredRefs = emptyList(),
                searchSource = null,
                searchGroupOptionIndices = emptyList(),
            )
        val chosen =
            if (entities.all { it.isShowableToChooser() }) {
                val selection =
                    plain.copy(
                        candidateRefs = entities.toCandidateRefs(),
                        route = ResolvedPromptRoute.CompatibilityCostSelection(request.route.semantic),
                    )
                bridge.requestCompatibilityCostSelection(selection, entities, sa).optionIndices
            } else {
                val labels =
                    plain.copy(
                        route = PromptRouteResolver.resolve(PromptSemantic.NamedChoice),
                        askingAbility = bridge.askingAbility(sa),
                        staticList = null,
                        staticOptionIds = answers.indices.map { it + 1 },
                    )
                bridge.requestStaticChoice(labels)
            }.filter { it in answers.indices }.distinct()
        // A timed-out or non-interactive prompt answers with one default index; a mandatory choice still needs its count.
        val missing = min - chosen.size
        val complete = if (missing <= 0) chosen else chosen + (answers.indices - chosen.toSet()).take(missing)
        return complete.map(answers::get)
    }

    /** Records a planner's answer to a choice that offers one answer, under [rule]. */
    private fun recordAutomaticChoice(
        rule: AutomaticAnswerRule,
        message: String,
        options: Iterable<GameEntity>,
        sa: SpellAbility? = null,
        sourceEntityId: Int? = sa?.hostCard?.id,
        takeAll: Boolean = false,
    ) {
        val labels = options.map { it.entityLabel() }
        val indices = if (takeAll) labels.indices.toList() else listOf(0)
        val request =
            PromptRequest(
                promptType = "choose_cards",
                message = message,
                options = labels,
                min = indices.size,
                max = indices.size,
                defaultIndex = 0,
                sourceEntityId = sourceEntityId,
            )
        bridge.recordAutomaticAnswer(request, rule, indices)
    }

    private fun takesAllRule(optionCount: Int): AutomaticAnswerRule =
        if (optionCount == 1) AutomaticAnswerRule.SingleLegalOption else AutomaticAnswerRule.RequiredTakesAll

    private fun GameEntity.isShowableToChooser(): Boolean =
        this is Player || (this is Card && !isSectionHeader() && isProjectableToChooser())

    /** Forge decorates some entity lists with "--HEADING:--" cards that cannot be chosen. */
    private fun GameEntity.isSectionHeader(): Boolean = this is Card && name.startsWith("--")

    private fun allCandidatesProjectable(entities: Iterable<GameEntity>): Boolean {
        val values = entities.toList()
        return values.isNotEmpty() && values.all { entity -> entity is Card && entity.isProjectableToChooser() }
    }

    private fun Card.isProjectableToChooser(): Boolean =
        when (zone?.zoneType) {
            ZoneType.Hand,
            ZoneType.Sideboard,
            -> ownerSeat() == viewerSeatId
            ZoneType.Battlefield,
            ZoneType.Graveyard,
            ZoneType.Exile,
            ZoneType.Command,
            ZoneType.Stack,
            -> true
            ZoneType.Library,
            ZoneType.Flashback,
            ZoneType.Ante,
            ZoneType.Merged,
            ZoneType.SchemeDeck,
            ZoneType.PlanarDeck,
            ZoneType.AttractionDeck,
            ZoneType.Junkyard,
            ZoneType.ContraptionDeck,
            ZoneType.StickerSheets,
            ZoneType.Subgame,
            ZoneType.ExtraHand,
            ZoneType.None,
            null,
            -> false
        }

    private fun Player.ownerSeat(): SeatId = seating.seatOf(this)

    private fun Card.ownerSeat(): SeatId = owner.ownerSeat()

    private fun GameEntity.entityLabel(): String =
        when (this) {
            is Card -> name
            is Player -> name
            else -> toString()
        }

    companion object {
        /** Refused selections asked again before the first card of the type is discarded. */
        private const val MAX_REFUSED_DISCARDS = 5

        fun recordLegendVictim(
            prompt: InteractivePromptBridge,
            cardId: ForgeCardId,
        ) {
            prompt.journal.record(PromptSideEffect.LegendVictim(cardId))
        }

        fun startReveal(
            prompt: InteractivePromptBridge,
            cardIds: List<ForgeCardId>,
            ownerSeat: SeatId,
            lookOnly: Boolean = false,
        ) {
            prompt.journal.record(PromptSideEffect.RevealStarted(cardIds, ownerSeat, lookOnly))
        }
    }
}
