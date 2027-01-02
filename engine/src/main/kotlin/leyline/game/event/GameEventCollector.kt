package leyline.game.event

import com.google.common.eventbus.Subscribe
import forge.card.CardStateName
import forge.card.CardTypeView
import forge.game.GameEntity
import forge.game.ability.AbilityKey
import forge.game.ability.ApiType
import forge.game.card.Card
import forge.game.card.CardView
import forge.game.card.CounterEnumType
import forge.game.event.*
import forge.game.event.GameEventDieResult
import forge.game.event.GameEventManaAbilityActivated
import forge.game.keyword.Keyword
import forge.game.mana.Mana
import forge.game.spellability.AlternativeCost
import forge.game.spellability.OptionalCost
import forge.game.spellability.SpellAbility
import forge.game.trigger.WrappedAbility
import forge.game.zone.ZoneType
import forge.trackable.TrackableProperty
import leyline.bridge.forge.PlayerController
import leyline.bridge.handoff.CastChoices
import leyline.bridge.interaction.SpellAbilityShapes
import leyline.bridge.types.AbilityDefinitionRef
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.GrpId
import leyline.bridge.types.InstanceId
import leyline.bridge.types.ManaColorMapping
import leyline.bridge.types.ResolvedAbilityIdentity
import leyline.bridge.types.SeatId
import leyline.bridge.types.SelectedAdditionalCost
import leyline.bridge.types.StackAbilityKey
import leyline.bridge.types.WubrgColorMapping
import leyline.game.codes.CounterTypes
import leyline.game.data.KeywordAbilityIds
import leyline.game.data.MonarchCatalog
import leyline.game.mapping.CastRails
import leyline.game.mapping.FrameIdResolver
import leyline.game.mapping.GrantedAlternativeCosts
import leyline.game.mapping.PlayerMapper
import leyline.game.mapping.ZoneIds
import leyline.game.snapshot.EmblemSnapshot
import leyline.game.snapshot.PreparedSpell
import leyline.game.state.AbilityIdentityLedger
import leyline.game.state.AbilityRegistry
import leyline.game.state.GameBridge
import leyline.game.state.PlayerSpeedTrigger
import org.slf4j.LoggerFactory
import wotc.mtgo.gre.external.messaging.Messages.GroupingContext
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import forge.game.event.DamageSourceKind as ForgeDamageSourceKind

/** Immutable per-frame snapshot of game events in firing order. */
class FrameEventLog(
    events: List<GameEvent>,
    zoneMoves: List<ZoneMove> = emptyList(),
) {
    val events: List<GameEvent> = java.util.Collections.unmodifiableList(events.toList())
    val zoneMoves: List<ZoneMove> = java.util.Collections.unmodifiableList(zoneMoves.toList())

    companion object {
        val EMPTY = FrameEventLog(emptyList())
    }
}

/**
 * Subscribes to the Forge engine's Guava EventBus and converts rich Java
 * [GameEvent][forge.game.event.GameEvent] objects into protocol-oriented
 * [GameEvent] sealed variants.
 *
 * ## Frame contract
 *
 * Events accumulate in a per-frame [MutableList]. [closeFrame] returns the
 * accumulated list as an immutable [FrameEventLog] and atomically swaps in a
 * fresh empty list for the next frame. Multiple downstream consumers can each
 * call [FrameEventLog.events]`.filterIsInstance<…>()` independently — the
 * frozen list is shared safely.
 *
 * The projection shell closes the frame before calling StateMapper. A second
 * close with no intervening engine event returns an empty log. The returned log
 * is immutable; subsequent events append to the replacement frame.
 *
 * One exception edits the open frame: a battlefield `ComplexUpdate` withdraws
 * any [GameEvent.CardTapped] tap whose permanent is in play and untapped again.
 * Forge's mana refund undoes a rolled-back payment's taps without an untap event
 * and then fires that update. `Zone.setCards` and `SubgameEffect` fire the same
 * update; a withdrawal there only drops a tap that no longer holds.
 *
 * ## Event ordering
 *
 * Events fire in Forge engine execution order, which may differ from the
 * annotation ordering the client expects. [leyline.game.annotations.ZoneMoveLedger]
 * folds ordered moves with specific lifecycle events; specific operations such
 * as land play and sacrifice take precedence over the generic zone outcome.
 *
 * ## Cross-class flag consumption
 *
 * Two helper methods consume single-use flags set by
 * [PlayerController][leyline.bridge.forge.PlayerController] on the
 * [InteractivePromptBridge][leyline.bridge.handoff.InteractivePromptBridge]:
 *
 * - [isLegendRuleVictim]: drains `LegendVictim` effects from the prompt journal → emits
 *   [GameEvent.LegendRuleDeath] instead of generic ZoneChanged for
 *   BF→GY legend rule deaths. Written by `TargetingCoordinator.recordLegendVictim`.
 * - [consumeEnlistTapAffector]: drains `EnlistTapAffector` when its paid tap
 *   event arrives → associates the tapped creature with the attacker for the
 *   linked Enlist trigger. Written while `PlayerController` pays the Enlist cost.
 *
 * Both effects are written and consumed on the engine thread (events fire
 * synchronously during the engine operation that triggered the zone change).
 * Consumption removes the entry so it doesn't leak to subsequent events.
 *
 * ## Threading
 *
 * Events fire synchronously on the engine thread. Ordinary playback closes at
 * the engine's step-completion safe point. A shell path may close while the
 * engine is blocked at a controller handoff; it must never race an active
 * mutation burst. The `@Volatile` reference swap publishes the replacement
 * frame across those domains, and the returned list is never mutated past the
 * swap.
 *
 * **Adding new mechanics:** When upstream Forge events lack the granularity we need
 * (per-card IDs, zone-pair specificity), add a new event to our fork rather than
 * retroactively correlating events here. See [GameEventCardSurveiled] for the pattern:
 * fire per-card from `Player.surveil()`, handle with a simple visit override. The
 * refund tap withdrawal above is the exception, kept until the fork fires a refund event.
 *
 * @param bridge used to resolve Player → seatId, access prompt bridge flags, and
 *   allocate stack iids for copy-cast events that can resolve before a snapshot
 */
@Suppress("LargeClass")
class GameEventCollector(
    private val bridge: GameBridge,
) : IGameEventVisitor<Unit> {
    private val log = LoggerFactory.getLogger(GameEventCollector::class.java)

    // Atomic frame swap: engine-thread @Subscribe handlers append; closeFrame() takes
    // the current list and installs a fresh empty one. The reference is volatile, the
    // list itself is mutated only before the swap.
    @Suppress("DoubleMutabilityForCollection")
    @Volatile
    private var frame: MutableList<GameEvent> = mutableListOf()

    @Suppress("DoubleMutabilityForCollection")
    @Volatile
    private var zoneMoves: MutableList<ZoneMove> = mutableListOf()

    private var openingHandActionWindow = true

    /**
     * Stack AbilityInstance context keyed by Forge SpellAbility id. Cast events
     * record whether the id represents a trigger or an activated ability; resolve
     * events consume the same context because SpellAbilityView doesn't expose the
     * distinction at resolution time.
     *
     * Subscriber independence: [leyline.game.GamePlayback] keeps its own pending
     * trigger map for the same saIds. Both populate at cast and drain at resolve;
     * neither can rely on the other's state.
     */
    private val pendingStackAbilities = PendingStackAbilityRegistry()

    /**
     * Sources whose latest mana was made outside any cost payment (a floated activation, or a
     * resolving spell or trigger); their payments are [GameEvent.ManaPayment.fromPool].
     */
    private val floatedSources: MutableSet<ForgeCardId> = ConcurrentHashMap.newKeySet()

    /** Reported production, keyed by exact Forge units still in a pool or an open payment. */
    private val reportedResidualMana = IdentityHashMap<Mana, InstanceId?>()

    /** Sacrificed sources become prior-frame producers when the current event cut closes. */
    private val sacrificeManaInFrame = IdentityHashMap<Mana, InstanceId>()

    /** Source instance for a live pool unit whose production was already observed. */
    internal fun manaPoolSourceInstanceId(mana: Mana): InstanceId? = sacrificeManaInFrame[mana] ?: reportedResidualMana[mana]

    /** Stack iids for Paradigm copy casts, keyed by Forge SpellAbility id until resolution. */
    private val pendingParadigmCopyStackIids = ConcurrentHashMap<Int, Int>()

    /** Selected spell-face identity carried from cast through resolution. */
    private val pendingSpellFaceGrpIds = ConcurrentHashMap<Int, Int>()

    /** Enlist taps are paid before the trigger resolves; carry tapped creature → attacker across frames. */
    private val pendingEnlistAffectors = ConcurrentHashMap<ForgeCardId, ForgeCardId>()

    /** Enlist's linked trigger points at the paid tap object, not a target. */
    private val pendingEnlistedByAttacker = ConcurrentHashMap<ForgeCardId, ForgeCardId>()
    private val pendingEnlistedIidsByAttacker = ConcurrentHashMap<ForgeCardId, InstanceId>()

    // Forge numbers a trigger's stack object apart from the effect that creates the token, and the stack
    // object is gone by the time the token is snapshotted, so the id TokenCreated names is kept per token.
    private val tokenParentAbilityIds = ConcurrentHashMap<ForgeCardId, Int>()
    private val ringParentIds = ConcurrentHashMap<ForgeCardId, InstanceId>()

    internal fun ringParentId(cardId: ForgeCardId): InstanceId? = ringParentIds[cardId]

    /** Forge ability id of the stack object a token's [GameEvent.TokenCreated] names, when an ability made it. */
    fun tokenParentAbilityId(cardId: ForgeCardId): Int? = tokenParentAbilityIds[cardId]

    /** Non-consuming check: is this SpellAbility a triggered ability currently on the stack?
     *  Used by [leyline.game.GamePlayback] to decide whether to insert a per-step diff
     *  for trigger resolutions on the local player's turn. */
    fun isTriggerResolving(saId: Int): Boolean = pendingStackAbilities.isTriggerResolving(saId)

    /**
     * Close the current frame: returns events accumulated since the last
     * close in engine firing order, with simultaneous changes in the order
     * [SimultaneousEventOrder] defines, and starts a fresh empty frame.
     *
     * Called by the projection shell at journal boundaries and engine safe
     * points. An immediate second call with no intervening event returns an
     * empty log.
     */
    fun closeFrame(): FrameEventLog {
        val outEvents = frame
        val outMoves = zoneMoves
        advanceReportedMana()
        frame = mutableListOf()
        zoneMoves = mutableListOf()
        return FrameEventLog(SimultaneousEventOrder.canonical(outEvents), outMoves)
    }

    /** Peek at the current open frame without closing it (for tests). */
    fun peekEvents(): List<GameEvent> = frame.toList()

    /** True if the current frame has events accumulated. */
    fun hasEvents(): Boolean = frame.isNotEmpty()

    fun closeOpeningHandActionWindow() {
        openingHandActionWindow = false
    }

    /** The paid static action resolves without a stack event from Forge. */
    fun recordCompanionToHand(ability: SpellAbility) {
        val card = ability.hostCard
        val fid = ForgeCardId(card.id)
        val seat = bridge.seatOf(ability.activatingPlayer) ?: return
        val originalIid =
            bridge
                .getInstanceIdMap()
                .filterValues { it == fid }
                .keys
                .minOf { it.value }
        val livePayments = ability.payingMana
        val payments =
            livePayments.map { mana ->
                val source = mana.sourceCard
                val sourceAbility = mana.manaAbility?.sourceSA
                val abilityGrpId = sourceAbility?.let { bridge.resolveAbilityIdentity(source, it)?.abilityGrpId } ?: 0
                projectManaPayment(ForgeCardId(source.id), mana.color, abilityGrpId, sourceAbility, mana)
            }
        frame.add(GameEvent.CompanionToHand(fid, seat, originalIid, payments))
        rememberResidualMana(livePayments.filterIndexed { index, _ -> !payments[index].fromPool })
    }

    // -- EventBus entry point --

    @Subscribe
    fun receiveGameEvent(ev: forge.game.event.GameEvent) {
        ev.visit(this)
    }

    override fun visit(ev: GameEventGameStarted) = bridge.bindDeckPrintings()

    override fun visit(ev: GameEventLandPlayed) {
        val seat = bridge.seatOf(ev.player()) ?: return
        val land = ev.land()
        val liveLand = bridge.findCard(ForgeCardId(land.id))
        val colorOrdinals =
            liveLand
                ?.let(::computeColorOrdinals)
                ?: emptyList()
        val isMdfc = liveLand?.isModal == true && liveLand.currentStateName == CardStateName.Backside
        frame.add(GameEvent.LandPlayed(ForgeCardId(land.id), seat, colorOrdinals, isMdfc = isMdfc))
        log.debug("event: LandPlayed card={} seat={} colors={} mdfc={}", land.name, seat, colorOrdinals, isMdfc)
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod")
    override fun visit(ev: GameEventSpellAbilityCast) {
        val card = ev.sa().hostCard ?: return
        // StackItemView distinguishes triggered and activated abilities from spells.
        val stackItem = ev.si()
        val isTrigger = stackItem?.isTrigger == true
        val isAbility = stackItem?.isAbility == true
        val activator = stackItem?.takeIf { isAbility && !isTrigger }?.activatingPlayer
        val seat = bridge.seatOf(activator ?: card.controller) ?: return
        val eventSa =
            bridge
                .getGame()
                ?.stack
                ?.firstOrNull { it.spellAbility.id == ev.sa().id }
                ?.spellAbility
        val livePayments = eventSa?.payingMana.orEmpty().filter { it.sourceCard != null }
        val newlyReportedMana = mutableListOf<Mana>()
        val payments =
            ev.manaPayments().mapIndexed { index, mp ->
                val sourceCardId = ForgeCardId(mp.sourceCardId())
                val abilityDefinitionId = mp.abilityDefinitionId()
                val source = if (abilityDefinitionId != 0) bridge.findCard(sourceCardId) else null
                val sourceAbility = source?.manaAbilities?.firstOrNull { it.definitionId == abilityDefinitionId }
                val abilityGrpId =
                    source
                        ?.let {
                            if (sourceAbility != null) {
                                bridge.resolveAbilityIdentity(it, sourceAbility)
                            } else {
                                bridge.resolveAbilityIdentity(it, AbilityDefinitionRef.SpellAbility(abilityDefinitionId))
                            }
                        }?.abilityGrpId
                        ?: 0
                val liveUnit =
                    livePayments.getOrNull(index)?.takeIf {
                        it.sourceCard.id == mp.sourceCardId() &&
                            it.color == mp.color() &&
                            (it.manaAbility?.sourceSA?.definitionId ?: 0) == abilityDefinitionId
                    }
                val producingAbility = liveUnit?.manaAbility?.sourceSA ?: sourceAbility
                projectManaPayment(sourceCardId, mp.color(), abilityGrpId, producingAbility, liveUnit).also {
                    if (!it.fromPool && liveUnit != null) newlyReportedMana.add(liveUnit)
                }
            }
        val realCard = eventSa?.hostCard ?: bridge.findCard(ForgeCardId(card.id))
        val isAdventure =
            realCard != null &&
                realCard.isAdventureCard &&
                realCard.currentStateName == CardStateName.Secondary
        val isOmen = eventSa?.isOmen == true
        val isMdfc = eventSa?.hostCard?.isModal == true && eventSa.cardStateName == CardStateName.Backside
        // Alt-cost detection. Most keywords surface as a Forge AlternativeCost;
        // Cleave is script-level (`PrecostDesc$ Cleave`) on a non-basic spell SA.
        // ev.sa() is a SpellAbilityView snapshot which doesn't expose alt-cost.
        // Resolve the event's exact live stack ability, then map the keyword to
        // the client ability grpId through the same lookup ActionMapper uses
        // when offering the alt-cost cast action.
        val saAltCost =
            if (eventSa != null && eventSa.hostCard?.id == card.id) {
                eventSa.getAlternativeCost()
            } else {
                null
            }
        val choices =
            if (!isTrigger && !isAbility) {
                bridge.allSeatIds().firstNotNullOfOrNull {
                    bridge
                        .promptBridge(SeatId(it))
                        .journal.activeCast
                        .take()
                }
            } else {
                null
            } ?: CastChoices()
        // The zone transfer shows the spell under this identity, so a prepared copy keeps the one it had in exile.
        val grpId =
            choices.spellGrpId
                ?: realCard?.let { PreparedSpell.resolveCopyGrpId(it, bridge.cardRepository) }
                ?: realCard?.let(bridge::cardGrpId)
                ?: bridge.cardRepository.findGrpIdByName(card.name)
                ?: 0
        val keywordId = castThroughAbilityKeywordId(eventSa, saAltCost)
        val isParadigmCopyCast = isParadigmCopyCast(eventSa)
        val castingPermission =
            bridge.allSeatIds().firstNotNullOfOrNull { seat ->
                bridge
                    .promptBridge(SeatId(seat))
                    .journal
                    .consumeCastingPermission(ForgeCardId(card.id))
            }
        val altCostAbilityGrpId =
            if (choices.flashbackGrpId != null) {
                choices.flashbackGrpId
            } else if (isParadigmCopyCast) {
                149
            } else if (castingPermission != null) {
                149
            } else if (eventSa?.isCastFaceDown == true) {
                // Disguise / Morph face-down hand-cast SAs have no
                // AlternativeCost enum entry — they're plain Forge `Spell`s
                // with `setCastFaceDown(true)`. The CastingTimeOption pAnn
                // for these cards uses the keyword's BaseId (Disguise=307,
                // Morph=351) directly as alternateCostGrpId, not a per-card
                // ability row. Disguise is the only mechanic in v1; Morph
                // arrives later via the same path.
                KeywordAbilityIds.DISGUISE
            } else if (grpId != 0 && eventSa?.isOptionalCostPaid(OptionalCost.AltCost) == true) {
                bridge.cardRepository.findGenericAlternativeCostAbilityGrpId(grpId) ?: 0
            } else if (grpId != 0 && keywordId != null) {
                val grantedRow = {
                    eventSa?.let {
                        bridge.abilityIdentities.grantedKeywordAbilityGrpId(
                            it,
                            AbilityIdentityLedger.Site.Event,
                        )
                    }
                }
                CastRails
                    .lookupGrantableKeywordRow(
                        keywordId,
                        grantedLookup = {
                            eventSa?.let { bridge.abilityIdentities.grantedKeywordAbility(it, AbilityIdentityLedger.Site.Event) }
                        },
                        ownRow = { bridge.cardRepository.findKeywordAbilityGrpId(grpId, keywordId) },
                    )?.valueOrNull()
                    ?: grantedRow()
                    ?: bridge.cardRepository.findKeywordAbilityGrpId(grpId, keywordId)
                    ?: 0
            } else {
                eventSa
                    ?.takeIf { it.hostCard?.id == card.id }
                    ?.let { sa -> sa.activatingPlayer?.let { GrantedAlternativeCosts.abilityGrpId(sa, it, bridge) } }
                    ?: 0
            }
        val isWarpExileCast =
            eventSa?.hostCard?.castFrom?.zoneType == ZoneType.Exile &&
                eventSa.mayPlay
                    ?.hostCard
                    ?.name
                    ?.startsWith("Warped ") == true
        val castAbilityGrpId =
            if (isParadigmCopyCast) {
                KeywordAbilityIds.PARADIGM_DELAYED_TRIGGER
            } else if (castingPermission != null) {
                castingPermission.castAbilityGrpId
            } else if (isWarpExileCast) {
                KeywordAbilityIds.WARP
            } else if (SpellAbilityShapes.usesCostOnlyCastingOption(eventSa)) {
                0
            } else {
                altCostAbilityGrpId
            }
        val colorsSpentToCast =
            if (realCard?.hasConverge() == true) {
                val colorMasks =
                    if (!isAbility && !isTrigger) {
                        payments.map { it.color }
                    } else {
                        realCard.castSA
                            ?.payingMana
                            .orEmpty()
                            .map { it.color.toInt() }
                    }
                colorMasks
                    .flatMap(WubrgColorMapping::manaColorNumbersFromMagicMask)
                    .distinct()
                    .sorted()
            } else {
                emptyList()
            }
        val cardId = ForgeCardId(card.id)
        val spellAbilityId = ev.cause()?.abilityId() ?: ev.sa()?.id ?: 0
        val rootAbilityForgeId = eventSa?.let(::originalRootAbilityId) ?: ev.cause()?.rootAbilityId() ?: 0
        val paradigmCopyStackIid = paradigmCopyStackIid(isParadigmCopyCast, spellAbilityId, ForgeCardId(card.id))
        // The SA's Forge id is needed for both triggered and activated abilities;
        // both surface through the AbilityInstance lifecycle path keyed on it.
        val abilityForgeId = if (isTrigger || isAbility) spellAbilityId else 0
        val abilityDefinition =
            when {
                !isTrigger && !isAbility -> null
                isTrigger ->
                    eventSa?.trigger?.definitionId?.let { AbilityDefinitionRef.Trigger(it) }
                        ?: ev
                            .sa()
                            .sourceTriggerDefinitionId
                            .takeIf { it > 0 }
                            ?.let { AbilityDefinitionRef.Trigger(it) }
                else -> AbilityDefinitionRef.SpellAbility(eventSa?.definitionId ?: ev.sa().definitionId)
            }
        val abilityIdentity =
            if (realCard != null && abilityDefinition != null) {
                abilityIdentityFor(realCard, eventSa, abilityDefinition, isTrigger)
            } else {
                null
            } ?: pendingTriggerAbilityIdentity(eventSa, abilityDefinition, isTrigger)
        val abilityGrpId = abilityIdentity?.abilityGrpId ?: 0
        val paradigmSourceCardId =
            realCard
                ?.effectSource
                ?.takeIf { isTrigger && abilityGrpId == KeywordAbilityIds.PARADIGM_DELAYED_TRIGGER }
                ?.let { ForgeCardId(it.id) }
        if ((isTrigger || isAbility) && abilityIdentity == null) {
            log.warn(
                "ability identity unresolved at cast card={} runtimeId={} definition={}",
                card.name,
                abilityForgeId,
                abilityDefinition,
            )
        }
        val forgeTriggeringCard = eventSa?.getTriggeringObject(AbilityKey.Card) as? Card
        val opusTrigger =
            isTrigger && eventSa?.trigger?.getParam("TriggerDescription")?.startsWith("Opus —") == true
        val opusActive = opusTrigger && (forgeTriggeringCard?.castSA?.totalManaSpent ?: 0) >= 5
        val voidTrigger =
            isTrigger && eventSa?.trigger?.getParam("TriggerDescription")?.startsWith("Void —") == true
        val triggeringObjectCardId =
            when {
                !isTrigger -> null
                abilityGrpId == KeywordAbilityIds.ENLIST -> enlistTriggerObjectFor(ForgeCardId(card.id), eventSa)
                else -> forgeTriggeringCard?.let { ForgeCardId(it.id) }
            }
        val triggeringObjectInstanceId =
            when {
                !isTrigger -> null
                abilityGrpId == KeywordAbilityIds.ENLIST ->
                    pendingEnlistedIidsByAttacker.remove(ForgeCardId(card.id))
                        ?: triggeringObjectCardId?.let { bridge.getOrAllocInstanceId(it) }
                else -> null
            }
        if (abilityGrpId == KeywordAbilityIds.ENLIST && triggeringObjectCardId != null) {
            pendingEnlistAffectors[triggeringObjectCardId] = ForgeCardId(card.id)
        }
        val sourceInstanceIdAtCast = if (isAbility) bridge.peekInstanceId(cardId) else null
        if (isTrigger && abilityForgeId != 0) {
            pendingStackAbilities.recordTrigger(
                abilityForgeId,
                ForgeCardId(card.id),
                abilityIdentity,
                paradigmSourceCardId,
            )
        } else if (isAbility && abilityForgeId != 0) {
            pendingStackAbilities.recordActivation(abilityForgeId, cardId, abilityIdentity, sourceInstanceIdAtCast)
        }
        abilityIdentity?.let { bridge.recordStackAbilityIdentity(abilityForgeId, it) }
        // Inherent speed and delayed Paradigm triggers use their published source zones.
        val speedHolder =
            eventSa
                ?.trigger
                ?.takeIf(PlayerSpeedTrigger::matches)
                ?.hostCard
                ?.owner
                ?.let(bridge::seatOf)
                ?.let(FrameIdResolver::speedTriggerHolderIid)
        val activationZoneId =
            when {
                speedHolder != null -> ZoneIds.LIMBO
                isTrigger && realCard != null && isParadigmDelayedTrigger(eventSa, realCard) -> ZoneIds.STACK
                isAbility && !isTrigger -> resolveActivationZoneId(eventSa, card.id, seat, evSaId = ev.sa()?.id ?: 0)
                else -> 0
            }
        val castingTimeOptionState =
            readCastingTimeOptionState(
                eventSa,
                ev.si()?.optionalCostString,
                choices,
                card,
            )
        if (!isTrigger && !isAbility) {
            pendingSpellFaceGrpIds[spellAbilityId] = grpId
        }
        frame.add(
            GameEvent.SpellCast(
                cardId = cardId,
                seatId = seat,
                spellGrpId = grpId,
                manaPayments = payments,
                delvePaymentInstanceIds =
                    if (!isAbility) {
                        realCard?.delved.orEmpty().mapNotNull {
                            bridge.peekInstanceId(
                                ForgeCardId(it.id),
                            )
                        }
                    } else {
                        emptyList()
                    },
                colorsSpentToCast = colorsSpentToCast,
                opusTrigger = opusTrigger,
                opusActive = opusActive,
                voidTrigger = voidTrigger,
                isAdventure = isAdventure,
                isOmen = isOmen,
                isMdfc = isMdfc,
                altCostAbilityGrpId = altCostAbilityGrpId,
                castAbilityGrpId = castAbilityGrpId,
                isFlashback = keywordId == KeywordAbilityIds.FLASHBACK,
                activationActionGrpId =
                    eventSa
                        ?.takeIf { isAbility && !isTrigger }
                        ?.let { sa -> AbilityRegistry.activationOfferGrpId(sa, 0) }
                        ?: 0,
                stackInstanceId = paradigmCopyStackIid,
                sourceInstanceIdAtCast = speedHolder ?: sourceInstanceIdAtCast,
                isAbility = isAbility,
                isTrigger = isTrigger,
                abilityForgeId = abilityForgeId,
                abilityGrpId = abilityGrpId,
                abilityIdentity = abilityIdentity,
                isActivatedDiscover = isAbility && !isTrigger && eventSa?.api == ApiType.Discover,
                paradigmSourceCardId = paradigmSourceCardId,
                triggeringObjectCardId = triggeringObjectCardId,
                triggeringObjectInstanceId = triggeringObjectInstanceId,
                triggeringBattlefieldMove = isTrigger && eventSa?.getTriggeringObject(AbilityKey.NewCard) is Card,
                returnsSelfOnDeath =
                    isTrigger &&
                        card.id == forgeTriggeringCard?.takeUnless { it.isToken }?.id &&
                        returnsSelfOnDeath(eventSa),
                wardTargetingAbilityId =
                    if (isTrigger && eventSa?.trigger?.keyword?.keyword == Keyword.WARD) {
                        (eventSa.getTriggeringObject(AbilityKey.SourceSA) as? SpellAbility)?.id
                    } else {
                        null
                    },
                activationZoneId = activationZoneId,
                kickerAbilityGrpId = castingTimeOptionState.kickerAbilityGrpId,
                additionalCostGrpId = castingTimeOptionState.additionalCostGrpId,
                selectedCost = castingTimeOptionState.selectedCost,
                chosenX = castingTimeOptionState.chosenX,
                rootAbilityForgeId = rootAbilityForgeId,
                stackAbilityForgeId = ev.cause()?.stackAbilityId() ?: 0,
            ),
        )
        if (!isTrigger) rememberResidualMana(newlyReportedMana)
        log.debug(
            "event: SpellCast card={} seat={} manaPayments={} adventure={} omen={} " +
                "altCost={} trigger={} abilityForgeId={} kicker={} additionalCost={} chosenX={}",
            card.name,
            seat,
            payments.size,
            isAdventure,
            isOmen,
            altCostAbilityGrpId,
            isTrigger,
            abilityForgeId,
            castingTimeOptionState.kickerAbilityGrpId,
            castingTimeOptionState.additionalCostGrpId,
            castingTimeOptionState.chosenX,
        )
    }

    private fun castThroughAbilityKeywordId(
        topSa: SpellAbility?,
        saAltCost: AlternativeCost?,
    ): Int? =
        when {
            saAltCost != null -> KeywordAbilityIds.fromForgeAltCostName(saAltCost.name)
            topSa?.isJumpstart == true -> KeywordAbilityIds.JUMP_START
            topSa?.isOptionalCostPaid(OptionalCost.Retrace) == true -> KeywordAbilityIds.RETRACE
            topSa?.hasParam("PrecostDesc") == true && topSa.getParam("PrecostDesc") == "Cleave" -> KeywordAbilityIds.CLEAVE
            else -> null
        }

    private fun abilityIdentityFor(
        card: Card,
        sa: SpellAbility?,
        definition: AbilityDefinitionRef,
        isTrigger: Boolean,
    ): ResolvedAbilityIdentity? {
        if (isTrigger &&
            sa != null &&
            card.hasKeyword("Enlist") &&
            enlistTriggerObjectFor(ForgeCardId(card.id), sa, consumePending = false) != null
        ) {
            return ResolvedAbilityIdentity(definition, KeywordAbilityIds.ENLIST)
        }
        if (sa != null) {
            specialAbilityGrpIdFor(card, sa)?.let { return ResolvedAbilityIdentity(definition, it) }
            decayedAbilityGrpIdFor(card, sa)?.let { return ResolvedAbilityIdentity(definition, it) }
        }
        return if (sa != null) {
            bridge.resolveAbilityIdentity(card, sa)
        } else {
            bridge.resolveAbilityIdentity(card, definition)
        }
    }

    private fun specialAbilityGrpIdFor(
        card: Card,
        sa: SpellAbility,
    ): Int? =
        when {
            isParadigmDelayedTrigger(sa, card) -> KeywordAbilityIds.PARADIGM_DELAYED_TRIGGER
            sa.api == ApiType.Sacrifice && sa.trigger?.getParam("ValidCard") == "Card.Self+evoked" ->
                bridge.abilityIdentities.grantedKeywordAbilityGrpId(sa, AbilityIdentityLedger.Site.Event) ?: bridge.cardRepository
                    .findGrpIdByName(card.name)
                    ?.let { bridge.cardRepository.findKeywordAbilityGrpId(it, KeywordAbilityIds.EVOKE) }
            sa.isKeyword(Keyword.STATION) -> KeywordAbilityIds.STATION
            (sa.isKeyword(Keyword.TRAINING) || sa.hasParam("Training")) && sa.api == ApiType.PutCounter ->
                KeywordAbilityIds.TRAINING
            else -> bridge.abilityIdentities.grantedKeywordAbilityGrpId(sa, AbilityIdentityLedger.Site.Event)
        }

    private fun isParadigmCopyCast(sa: SpellAbility?): Boolean {
        val host = sa?.hostCard ?: return false
        return sa.isCastFromPlayEffect &&
            sa.hasParam("WithoutManaCost") &&
            host.isToken &&
            host.copiedPermanent?.hasKeyword("Paradigm") == true
    }

    private fun paradigmCopyStackIid(
        isParadigmCopyCast: Boolean,
        spellAbilityId: Int,
        cardId: ForgeCardId,
    ): Int {
        if (!isParadigmCopyCast) return 0
        val stackIid = bridge.getOrAllocInstanceId(cardId).value
        if (spellAbilityId != 0) pendingParadigmCopyStackIids[spellAbilityId] = stackIid
        return stackIid
    }

    private fun returnsSelfOnDeath(sa: SpellAbility?): Boolean {
        val trigger = sa?.trigger ?: return false
        if (trigger.getParam("Mode") != "ChangesZone" ||
            trigger.getParam("Origin") != "Battlefield" ||
            trigger.getParam("Destination") != "Graveyard"
        ) {
            return false
        }
        val effect = trigger.overridingAbility
        return effect?.api == ApiType.ChangeZone &&
            effect.getParam("Defined") == "TriggeredNewCardLKICopy" &&
            effect.getParam("Origin") == "Graveyard" &&
            effect.getParam("Destination") == "Battlefield"
    }

    private fun isParadigmDelayedTrigger(
        sa: SpellAbility?,
        card: Card,
    ): Boolean =
        sa?.trigger?.getParam("Execute") == "ParadigmCopy" &&
            card.effectSource?.hasKeyword("Paradigm") == true

    private fun decayedAbilityGrpIdFor(
        card: Card,
        sa: SpellAbility,
    ): Int? {
        if (!card.hasKeyword("Decayed")) return null
        if (sa.api == ApiType.DelayedTrigger && sa.trigger?.getParam("Mode") == "Attacks") {
            return KeywordAbilityIds.DECAYED
        }
        if (sa.api == ApiType.Sacrifice && sa.trigger?.getParam("Phase") == "EndCombat") {
            val grpId = bridge.cardRepository.findGrpIdByName(card.name) ?: return null
            return bridge.cardRepository.findHiddenTriggeredAbilityGrpId(grpId)
        }
        return null
    }

    private fun enlistedCardId(sa: SpellAbility?): ForgeCardId? =
        sa
            ?.getTriggerRemembered()
            ?.filterIsInstance<Card>()
            ?.firstOrNull()
            ?.let { ForgeCardId(it.id) }

    private fun enlistTriggerObjectFor(
        attackerForgeCardId: ForgeCardId,
        sa: SpellAbility?,
        consumePending: Boolean = true,
    ): ForgeCardId? {
        val pending =
            if (consumePending) {
                pendingEnlistedByAttacker.remove(
                    attackerForgeCardId,
                )
            } else {
                pendingEnlistedByAttacker[attackerForgeCardId]
            }
        val peek = peekEnlistedByAttacker(attackerForgeCardId)
        val remembered = enlistedCardId(sa)?.takeIf { it != attackerForgeCardId }
        return pending ?: peek ?: remembered
    }

    /**
     * Resolve the activation zone of an activated ability to a protocol ZoneId.
     *
     * Strategy (first hit wins):
     *   1. **Frame correlation** — if a `CardDiscarded` or `ZoneChanged` event
     *      for this card already fired in the current frame (cost-payment side
     *      of the activation), its `from` zone is the activation zone. Most
     *      reliable for cycling/channel/unearth — the discard or graveyard-exit
     *      event always fires before `SpellAbilityCast`.
     *   2. **Stack peek (`topSa`)** — populated for normal activate flows where
     *      the AB still lives on the stack at event time.
     *   3. **Live SA on the host card matched by id** — recovers the restriction
     *      when stack.peek() has already cleared (compressed cycling resolution).
     *   4. **Host card's `lastKnownZone`** — covers SAs without an explicit
     *      `ActivationZone$` (battlefield-implicit activated abilities).
     *
     * Returns 0 when nothing pins down the zone.
     */
    private fun resolveActivationZoneId(
        topSa: SpellAbility?,
        cardId: Int,
        seat: SeatId,
        evSaId: Int,
    ): Int {
        // 1. Frame correlation — read this card's pre-cost zone from sibling
        //    events. CardDiscarded carries the pre-discard zone (Hand →
        //    Graveyard); ZoneChanged carries the same. For cycling/channel
        //    the discard fires before SpellAbilityCast in Forge's event order.
        val target = ForgeCardId(cardId)
        for (ev in frame.asReversed()) {
            if (ev is GameEvent.CardDiscarded && ev.cardId == target) {
                return ZoneIds.handOf(seat)
            }
            if (ev is GameEvent.ZoneChanged && ev.cardId == target) {
                return zoneToProtocolId(ev.from, seat)
            }
        }
        // 2-3. SA-driven resolution.
        val candidate =
            if (topSa != null && topSa.hostCard?.id == cardId) {
                topSa
            } else {
                findLiveSaOnCard(cardId, evSaId)
            }
        if (candidate != null) {
            val restrictionZone = candidate.restrictions?.zone
            if (restrictionZone != null) return zoneTypeToProtocolId(restrictionZone, seat)
            val hostZone = candidate.hostCard?.lastKnownZone?.zoneType
            if (hostZone != null) return zoneTypeToProtocolId(hostZone, seat)
        }
        // 4. Last-resort: live host card lookup.
        val hostZone = bridge.findCard(target)?.lastKnownZone?.zoneType
        return if (hostZone != null) zoneTypeToProtocolId(hostZone, seat) else 0
    }

    @Suppress("ElseCaseInsteadOfExhaustiveWhen")
    private fun zoneToProtocolId(
        zone: Zone,
        seat: SeatId,
    ): Int =
        when (zone) {
            Zone.Hand -> ZoneIds.handOf(seat)
            Zone.Graveyard -> ZoneIds.graveyardOf(seat)
            Zone.Battlefield -> ZoneIds.BATTLEFIELD
            Zone.Exile -> ZoneIds.EXILE
            Zone.Command -> ZoneIds.COMMAND
            Zone.Stack -> ZoneIds.STACK
            Zone.Library -> ZoneIds.libraryOf(seat)
            Zone.Sideboard -> ZoneIds.sideboardOf(seat)
            // Other / unmapped — not a wire-level zone we surface.
            else -> 0
        }

    private fun findLiveSaOnCard(
        cardId: Int,
        evSaId: Int,
    ): SpellAbility? {
        if (evSaId == 0) return null
        val card = bridge.findCard(ForgeCardId(cardId)) ?: return null
        return card.spellAbilities.firstOrNull { it.id == evSaId }
            ?: card.allSpellAbilities?.firstOrNull { it.id == evSaId }
    }

    @Suppress("ElseCaseInsteadOfExhaustiveWhen")
    private fun zoneTypeToProtocolId(
        zone: ZoneType,
        seat: SeatId,
    ): Int =
        when (zone) {
            ZoneType.Hand -> ZoneIds.handOf(seat)
            ZoneType.Graveyard -> ZoneIds.graveyardOf(seat)
            ZoneType.Battlefield -> ZoneIds.BATTLEFIELD
            ZoneType.Exile -> ZoneIds.EXILE
            ZoneType.Command -> ZoneIds.COMMAND
            ZoneType.Stack -> ZoneIds.STACK
            ZoneType.Library -> ZoneIds.libraryOf(seat)
            ZoneType.Sideboard -> ZoneIds.sideboardOf(seat)
            // Subgame / ExtraHand / None — not zones the AbilityInstance source_zone surfaces.
            else -> 0
        }

    private data class CastingTimeOptionState(
        val kickerAbilityGrpId: Int = 0,
        val additionalCostGrpId: Int = 0,
        val selectedCost: SelectedAdditionalCost? = null,
        val chosenX: Int = 0,
    )

    /** CastingTimeOption state read from the live SA on top of the stack. */
    private fun readCastingTimeOptionState(
        topSa: SpellAbility?,
        stackOptionalCosts: String?,
        choices: CastChoices,
        card: forge.game.card.CardView,
    ): CastingTimeOptionState {
        val sourceSa = topSa?.takeIf { it.hostCard?.id == card.id }
        val grpId = bridge.cardRepository.findGrpIdByName(card.name) ?: 0
        val kicker =
            if (sourceSa?.isKicked == true) {
                if (grpId != 0) {
                    bridge.cardRepository.findKeywordAbilityGrpId(grpId, KeywordAbilityIds.KICKER) ?: 0
                } else {
                    0
                }
            } else {
                0
            }
        val paidGenericCost =
            sourceSa?.isOptionalCostPaid(OptionalCost.Generic) == true ||
                stackOptionalCosts.orEmpty().split(',').any { it.trim() == "Additional" }
        val additionalCost =
            when {
                grpId == 0 -> 0
                choices.additionalCostGrpId != null -> choices.additionalCostGrpId
                sourceSa?.isOptionalCostPaid(OptionalCost.Teamwork) == true ->
                    bridge.cardRepository.findKeywordAbilityGrpId(grpId, KeywordAbilityIds.TEAMWORK) ?: 0
                paidGenericCost ->
                    bridge.cardRepository.findKeywordAbilityGrpId(grpId, KeywordAbilityIds.WATERBEND)
                        ?: bridge.cardRepository.findKeywordAbilityGrpId(grpId, KeywordAbilityIds.TEAMWORK)
                        ?: 0
                else -> 0
            }
        val x = sourceSa?.xManaCostPaid ?: 0
        return CastingTimeOptionState(
            kickerAbilityGrpId = kicker,
            additionalCostGrpId = additionalCost,
            selectedCost = choices.selectedCost,
            chosenX = x,
        )
    }

    override fun visit(ev: GameEventSpellResolved) {
        val spell = ev.spell()
        val card = spell.hostCard ?: return
        val saId = ev.cause()?.abilityId() ?: spell.id
        val context = pendingStackAbilities.consume(saId)
        val isTrigger = context?.kind == PendingStackAbilityKind.Trigger
        val isAbility = context?.kind == PendingStackAbilityKind.Activation
        val bridgedIdentity = bridge.consumeStackAbilityIdentity(saId)
        val abilityIdentity = context?.identity ?: bridgedIdentity
        val abilityGrpId = abilityIdentity?.abilityGrpId ?: 0
        val cardId = ForgeCardId(card.id)
        val paradigmSourceCardId = context?.paradigmSourceCardId
        val spellGrpId = pendingSpellFaceGrpIds.remove(saId) ?: bridge.pendingSpellCast(cardId)?.spellGrpId ?: 0
        val paradigmCopyStackIid = pendingParadigmCopyStackIids.remove(saId) ?: 0
        recordEarthbendResolution(card, saId, isTrigger || isAbility, abilityGrpId, ev.hasFizzled())
        if (!ev.hasFizzled()) {
            // The Ring is installed directly into Command, so Forge emits no zone move for its birth.
            // The monarch's effect card arrives the same way.
            val resolving = bridge.getGame()?.stack?.resolvingAbility
            bridge
                .getGame()
                ?.monarch
                ?.getCardsIn(ZoneType.Command)
                ?.firstOrNull(MonarchCatalog::isMonarch)
                ?.let { EmblemSnapshot.captureMonarch(it, bridge) }
            resolving?.activatingPlayer?.theRing?.let { ring ->
                ringParentIds.computeIfAbsent(ForgeCardId(ring.id)) {
                    val parent = if (resolving.isSpell) cardId else StackAbilityKey.of(saId, cardId)
                    bridge.getOrAllocInstanceId(parent)
                }
            }
        }
        frame.add(
            GameEvent.SpellResolved(
                cardId = cardId,
                hasFizzled = ev.hasFizzled(),
                spellGrpId = spellGrpId,
                isTrigger = isTrigger,
                isAbility = isAbility,
                abilityForgeId = if (isTrigger || isAbility) saId else 0,
                abilityGrpId = if (isTrigger || isAbility) abilityGrpId else 0,
                abilityIdentity = if (isTrigger || isAbility) abilityIdentity else null,
                paradigmSourceCardId = paradigmSourceCardId,
                isParadigmCopy = !isTrigger && !isAbility && paradigmCopyStackIid != 0,
                stackInstanceId = paradigmCopyStackIid,
                rootAbilityForgeId = ev.cause()?.rootAbilityId() ?: 0,
                stackAbilityForgeId = ev.cause()?.stackAbilityId() ?: 0,
                sourceInstanceIdAtCast = context?.sourceInstanceIdAtCast,
            ),
        )
        log.debug(
            "event: SpellResolved card={} fizzled={} trigger={} ability={} abilityForgeId={}",
            card.name,
            ev.hasFizzled(),
            isTrigger,
            isAbility,
            if (isTrigger || isAbility) saId else 0,
        )
    }

    private fun recordEarthbendResolution(
        card: CardView,
        runtimeAbilityId: Int,
        isStackAbility: Boolean,
        abilityGrpId: Int,
        hasFizzled: Boolean,
    ) {
        if (hasFizzled) return
        val liveCard = bridge.findCard(ForgeCardId(card.id))
        val liveSa = findLiveSaOnCard(card.id, runtimeAbilityId)
        if (liveSa?.api != ApiType.Earthbend || liveCard == null) return
        val targetIds =
            liveSa.targets
                ?.targetCards
                ?.map { ForgeCardId(it.id) }
                .orEmpty()
        val earthbendAbilityGrpId =
            abilityGrpId.takeIf { it != 0 }
                ?: abilityIdentityFor(
                    liveCard,
                    liveSa,
                    AbilityDefinitionRef.SpellAbility(liveSa.definitionId),
                    isTrigger = false,
                )?.abilityGrpId
                ?: bridge.cardRepository.findGrpIdByName(card.name)
                ?: 0
        bridge.recordEarthbendResolution(
            sourceCardId = ForgeCardId(card.id),
            sourceAbilityGrpId = earthbendAbilityGrpId,
            abilityForgeId = runtimeAbilityId.takeIf { isStackAbility } ?: 0,
            targetCardIds = targetIds,
        )
    }

    @Suppress("CyclomaticComplexMethod") // zone-change routing inherently branchy
    override fun visit(ev: GameEventCardChangeZone) {
        val card = ev.card()
        val from = ev.from()?.zoneType
        val to = ev.to()?.zoneType
        val stack = bridge.getGame()?.stack
        val resolvingAbility = stack?.peek()?.spellAbility?.takeIf { pendingStackAbilities.contextFor(it.id) != null }
        val cause = ev.cause()
        val moveCause =
            zoneMoveCause(
                cause,
                resolvingAbility?.let(GameEventZoneChangeCause::from),
                stack?.isResolving == true,
                cause?.stackAbilityId()?.let { pendingStackAbilities.contextFor(it) != null } == true,
                stack?.resolvingAbility,
            )
        zoneMoves.add(
            ZoneMove(
                order = zoneMoves.size,
                cardId = ForgeCardId(card.id),
                from = from?.let(Zone::fromForge) ?: Zone.Other,
                to = to?.let(Zone::fromForge) ?: Zone.Other,
                cause = moveCause,
                fromSeat = bridge.seatOf(ev.from()?.player()),
                toSeat = bridge.seatOf(ev.to()?.player()),
                publicFace = publicZoneArrivalFace(ForgeCardId(card.id), to),
                zeroToughness =
                    cause == null && from == ZoneType.Battlefield && to == ZoneType.Graveyard && card.hasZeroToughnessAtDeparture(),
                libraryIndex = if (to == ZoneType.Library) libraryIndexOf(ForgeCardId(card.id)) else null,
            ),
        )
        if (to == null) return
        val seat = bridge.seatOf(card.controller)
        val exileUnderSource = consumeExileUnderSource(card.id)
        if (
            openingHandActionWindow &&
            seat != null &&
            from == ZoneType.Hand &&
            to == ZoneType.Battlefield
        ) {
            bridge.openingHandAbilityGrpId(card.name)?.let { abilityGrpId ->
                frame.add(
                    GameEvent.OpeningHandAction(
                        ForgeCardId(card.id),
                        seat,
                        cause?.abilityId()?.takeIf { it != 0 } ?: card.id,
                        abilityGrpId,
                    ),
                )
            }
        }

        // Emit the most specific variant possible based on zone pair.
        // When seat is unavailable or source zone is null (e.g. token entering
        // Command zone from nowhere), fall back to generic ZoneChanged.
        val event =
            if (seat != null && from != null) {
                when {
                    from == ZoneType.SchemeDeck && to == ZoneType.Command -> {
                        val grpId = bridge.cardRepository.findGrpIdByName(card.name)
                        if (grpId != null) {
                            GameEvent.SchemeSetInMotion(seat, GrpId(grpId))
                        } else {
                            GameEvent.ZoneChanged(ForgeCardId(card.id), Zone.Other, Zone.Command)
                        }
                    }
                    from == ZoneType.Battlefield && to == ZoneType.Graveyard && isLegendRuleVictim(card.id) ->
                        GameEvent.LegendRuleDeath(ForgeCardId(card.id), seat)
                    // BF→GY without legend rule: fall through to ZoneChanged.
                    // CardDestroyed is emitted from GameEventCardDestroyed (with activator).
                    from == ZoneType.Battlefield && (to == ZoneType.Hand || to == ZoneType.Library) ->
                        GameEvent.CardBounced(ForgeCardId(card.id), seat)
                    // Hand→Exile via the discard pipeline (Madness, Mayhem — keyword
                    // replacement effects exile-on-discard). The card has the keyword
                    // and the move originates from Hand, so still treat it as Discard
                    // rather than a generic exile.
                    from == ZoneType.Hand && to == ZoneType.Exile && hasDiscardReplacementKeyword(card) ->
                        GameEvent.CardDiscarded(ForgeCardId(card.id), seat)
                    to == ZoneType.Exile -> {
                        // A spell exiled by its own resolution (Flashback / Harmonize
                        // "then exile it") reports itself as the exile source: Forge sets
                        // exiledWith to the ChangeZone host, which is the spell card. That
                        // is not an under-card display relationship — a card cannot be
                        // shown tucked under itself — so drop the self-reference. A
                        // self-exiling spell is not displayed under any card.
                        val sourceId =
                            (exileUnderSource?.value ?: exileUnderSourceId(card))
                                ?.takeIf { it != card.id }
                        GameEvent.CardExiled(
                            ForgeCardId(card.id),
                            seat,
                            sourceId?.let { ForgeCardId(it) },
                            fromBattlefield = from == ZoneType.Battlefield,
                        )
                    }
                    from == ZoneType.Hand && to == ZoneType.Graveyard ->
                        GameEvent.CardDiscarded(ForgeCardId(card.id), seat)
                    from == ZoneType.Library && to == ZoneType.Graveyard -> {
                        val sourceId = ev.cause()?.sourceCardId()?.takeIf { it != 0 }
                        GameEvent.CardMilled(ForgeCardId(card.id), seat, sourceId?.let { ForgeCardId(it) })
                    }
                    else -> GameEvent.ZoneChanged(ForgeCardId(card.id), Zone.fromForge(from), Zone.fromForge(to))
                }
            } else {
                GameEvent.ZoneChanged(ForgeCardId(card.id), from?.let { Zone.fromForge(it) } ?: Zone.Other, Zone.fromForge(to))
            }

        frame.add(event)
        log.debug("event: {} card={} {} → {}", event::class.simpleName, card.name, from, to)

        if (card.isToken && from == null && to == ZoneType.Battlefield && seat != null) {
            bridge.findCard(ForgeCardId(card.id))?.let { addTokenCreated(it, seat) }
        }

        // Emit TokenDestroyed when a token leaves the battlefield
        if (card.isToken && from == ZoneType.Battlefield && seat != null) {
            frame.add(GameEvent.TokenDestroyed(ForgeCardId(card.id), seat))
            log.debug("event: TokenDestroyed card={} seat={}", card.name, seat)
        }
    }

    private fun CardView.hasZeroToughnessAtDeparture(): Boolean {
        val state = currentState
        // Forge freezes view publication while checking state-based actions, including across repeated passes.
        val queued = tracker?.getDelayedPropsFor(state).orEmpty()
        val type = queued[TrackableProperty.Type] as? CardTypeView ?: state.type
        val toughness = queued[TrackableProperty.Toughness] as? Int ?: state.toughness
        return type.isCreature && toughness <= 0
    }

    /** Where a card that just entered a library sits, counted from the top. */
    private fun libraryIndexOf(cardId: ForgeCardId): Int? {
        val card = bridge.findCard(cardId) ?: return null
        return card.zone
            ?.cards
            ?.indexOfFirst { it.id == card.id }
            ?.takeIf { it >= 0 }
    }

    private fun publicZoneArrivalFace(
        cardId: ForgeCardId,
        destination: ZoneType?,
    ): ZoneMovePublicFace? {
        // Some effects set exile's face-down state after Forge publishes the zone operation.
        if (destination != ZoneType.Battlefield && destination != ZoneType.Graveyard) return null
        // The event can reference the pre-move CardView. Use the current object accepted by the destination.
        val card = bridge.findCard(cardId) ?: return null
        if (card.zone?.zoneType != destination || card.isFaceDown || card.isToken || card.isPhasedOut) return null
        val owner = bridge.seatOf(card.owner) ?: return null
        val controller = bridge.seatOf(card.controller) ?: return null
        val grpId = bridge.cardGrpId(card) ?: return null
        return ZoneMovePublicFace(GrpId(grpId), owner, controller)
    }

    private fun resolvingAbility() =
        bridge
            .getGame()
            ?.stack
            ?.takeIf { it.isResolving }
            ?.peek()
            ?.spellAbility

    override fun visit(ev: GameEventCardPhased) {
        val cause = resolvingAbility().takeIf { ev.phaseState() }
        frame.add(
            GameEvent.CardPhased(
                ForgeCardId(ev.card().id),
                ev.phaseState(),
                affectorAbilityForgeId = cause?.takeUnless { it.isSpell }?.id ?: 0,
                affectorSpellCardId = cause?.takeIf { it.isSpell }?.hostCard?.let { ForgeCardId(it.id) },
            ),
        )
    }

    /**
     * When a payment is taken back, Forge's `ManaRefundService` untaps the sources of the mana
     * abilities it undoes and the permanents tapped in place of mana for convoke, improvise or
     * waterbend, without a tap event, then asks for a battlefield redraw. A tap still in this frame
     * for a permanent that is now untapped was undone, so it is withdrawn rather than announced.
     */
    override fun visit(ev: GameEventZone) {
        if (ev.zoneType() != ZoneType.Battlefield || ev.mode() != EventValueChangeType.ComplexUpdate) return
        val game = bridge.getGame() ?: return
        frame.removeAll { event ->
            event is GameEvent.CardTapped &&
                event.tapped &&
                game.findById(event.cardId.value)?.let { it.isInPlay && !it.isTapped } == true
        }
    }

    override fun visit(ev: GameEventCardTapped) {
        val cardId = ForgeCardId(ev.card().id)
        val enlistAttacker = consumeEnlistTapAffector(cardId) ?: pendingEnlistAffectors.remove(cardId)
        val cause = ev.cause()?.takeIf { enlistAttacker == null }
        if (ev.tapped() && enlistAttacker != null) {
            pendingEnlistedByAttacker[enlistAttacker] = cardId
            pendingEnlistedIidsByAttacker[enlistAttacker] = bridge.getOrAllocInstanceId(cardId)
        }
        frame.add(
            GameEvent.CardTapped(
                cardId,
                ev.tapped(),
                affectorCardId = enlistAttacker,
                affectorAbilityForgeId = tapAbilityForgeId(ev, cause),
                affectorSpellCardId =
                    cause
                        ?.hostCard
                        ?.id
                        ?.takeIf { ev.spellCause() && it != 0 }
                        ?.let(::ForgeCardId),
                paidFor = tapCostPayer(ev, cause),
            ),
        )
        log.debug("event: CardTapped card={} tapped={}", ev.card().name, ev.tapped())
    }

    /** A tap paid toward the open cost payment of a non-mana activation of the causing card. */
    private fun tapCostPayer(
        ev: GameEventCardTapped,
        cause: forge.game.spellability.SpellAbilityView?,
    ): GameEvent.CostPayer? {
        if (cause == null || ev.spellCause() || !ev.tapped()) return null
        val host = openCostPayment()?.takeIf { !it.isManaAbility && !it.isSpell }?.hostCard?.id ?: return null
        return GameEvent.CostPayer(ForgeCardId(host), manaAbility = false).takeIf { cause.hostCard?.id == host }
    }

    /** The spell or ability whose cost Forge is paying right now, if any. */
    private fun openCostPayment(): forge.game.spellability.SpellAbility? =
        bridge
            .getGame()
            ?.costPaymentStack
            ?.peek()
            ?.payment()
            ?.ability

    private fun tapAbilityForgeId(
        ev: GameEventCardTapped,
        cause: forge.game.spellability.SpellAbilityView?,
    ): Int {
        if (cause == null || ev.spellCause()) return 0
        val rootAbilityId = ev.rootAbilityId()
        val stackAbility =
            bridge
                .getGame()
                ?.stack
                ?.peek()
                ?.spellAbility
        return if (stackAbility is WrappedAbility && stackAbility.wrappedAbility.rootAbility.id == rootAbilityId) {
            stackAbility.id
        } else {
            rootAbilityId
        }
    }

    override fun visit(ev: GameEventManaAbilityActivated) {
        val card = ev.source()
        val cardId = ForgeCardId(card.id)
        // Forge holds a cost-payment entry while any cost is paid, a spell's mana cost included, so
        // a player's activation with none open floats its mana for later. A resolving spell or
        // trigger that adds mana (Dark Ritual, firebending) fires the same event but is no activation.
        val game = bridge.getGame()
        val outsidePayment = game != null && game.costPaymentStack.peek() == null
        val floated = outsidePayment && !game.stack.isResolving
        val activeAbility =
            if (floated) {
                game.players.firstNotNullOfOrNull { player ->
                    (player.controller as? PlayerController)?.activeManaAbility?.takeIf { it.hostCard.id == card.id }
                }
            } else {
                null
            }
        val seat = bridge.seatOf(activeAbility?.activatingPlayer) ?: bridge.seatOf(card.controller) ?: return
        if (outsidePayment) floatedSources.add(cardId) else floatedSources.remove(cardId)
        val payingFor =
            game
                ?.costPaymentStack
                ?.lastOrNull { !it.payment().ability.isManaAbility }
                ?.payment()
                ?.ability
        val consumer = payingFor?.hostCard?.let { GameEvent.ManaPaymentConsumer(ForgeCardId(it.id), originalRootAbilityId(payingFor)) }
        val sacrificeProducer = payingFor?.takeIf { it.isSpell }?.let { recordSacrificeMana(cardId) }
        val abilityGrpId =
            when {
                sacrificeProducer != null ->
                    bridge.resolveAbilityIdentity(sacrificeProducer.hostCard, sacrificeProducer)?.abilityGrpId ?: 0
                activeAbility != null -> bridge.resolveAbilityIdentity(activeAbility.hostCard, activeAbility)?.abilityGrpId ?: 0
                floated && ev.produced() != "0" -> producingAbilityGrpId(cardId)
                else -> 0
            }
        frame.add(
            GameEvent.ManaAbilityActivated(
                cardId,
                seat,
                ev.produced(),
                floated,
                abilityGrpId,
                consumer,
                sacrificeTapsSource = sacrificeProducer?.paidByTappingSource(),
            ),
        )
        log.debug("event: ManaAbilityActivated card={} seat={} produced={}", card.name, seat, ev.produced())
    }

    private fun recordSacrificeMana(source: ForgeCardId): SpellAbility? {
        val sacrifice =
            frame.lastOrNull { it is GameEvent.CardSacrificed && it.cardId == source } as? GameEvent.CardSacrificed
                ?: return null
        if (!sacrifice.costPayment || sacrifice.sourceCardId != source) return null
        val sourceIid = bridge.peekInstanceId(source) ?: return null
        val game = bridge.getGame() ?: return null
        // The production event is fired synchronously after Forge put these exact units in the pool.
        val units =
            game.players.flatMap { player ->
                player.manaPool.filter { unit ->
                    val part = unit.manaAbility
                    unit.sourceCard?.id == source.value &&
                        part?.sourceSA?.rootAbility?.id == sacrifice.sourceAbilityForgeId &&
                        part.lastManaProduced.any { it === unit }
                }
            }
        val producer = units.firstOrNull()?.manaAbility?.sourceSA ?: return null
        for (unit in units) sacrificeManaInFrame[unit] = sourceIid
        return producer
    }

    private fun advanceReportedMana() {
        if (reportedResidualMana.isEmpty() && sacrificeManaInFrame.isEmpty()) return
        val game = bridge.getGame() ?: return
        val live = Collections.newSetFromMap(IdentityHashMap<Mana, Boolean>())
        game.players.forEach { live.addAll(it.manaPool) }
        game.costPaymentStack.forEach { live.addAll(it.payment().ability.payingMana) }
        reportedResidualMana.putAll(sacrificeManaInFrame)
        reportedResidualMana.keys.retainAll(live)
        sacrificeManaInFrame.clear()
    }

    private fun projectManaPayment(
        sourceCardId: ForgeCardId,
        color: Byte,
        abilityGrpId: Int,
        producingAbility: SpellAbility?,
        liveUnit: Mana?,
    ): GameEvent.ManaPayment =
        GameEvent.ManaPayment(
            sourceCardId = sourceCardId,
            color = color.toInt() and 0xFF,
            abilityGrpId = abilityGrpId,
            tapsSource = producingAbility.paidByTappingSource(),
            fromPool = reportedResidualMana.containsKey(liveUnit) || sourceCardId in floatedSources,
            sourceInstanceId = reportedResidualMana[liveUnit],
            // Not the ability's activator: for a triggered mana ability that is its source's controller.
            payingSeat = liveUnit?.player?.let(bridge::seatOf),
        )

    /** A producing ability makes fresh Mana objects on each activation, even for the same color. */
    private fun rememberResidualMana(paidNow: List<Mana>) {
        if (paidNow.isEmpty()) return
        val game = bridge.getGame() ?: return
        val stillInPools = Collections.newSetFromMap(IdentityHashMap<Mana, Boolean>())
        game.players.forEach { stillInPools.addAll(it.manaPool) }
        for (unit in paidNow) {
            val batch = unit.manaAbility?.lastManaProduced.orEmpty()
            // Trust the batch only if it contains this unit. Forge also reuses the exact
            // Mana reference for all units of one color produced by the same activation.
            val sameActivation = if (batch.any { it === unit }) batch else listOf(unit)
            val sourceIid = bridge.peekInstanceId(ForgeCardId(unit.sourceCard.id))
            for (remaining in sameActivation) {
                if (remaining in stillInPools) reportedResidualMana[remaining] = sourceIid
            }
        }
    }

    private fun originalRootAbilityId(sa: SpellAbility): Int = sa.rootAbility.let { it.originalAbility ?: it }.id

    private fun SpellAbility?.paidByTappingSource(): Boolean = this?.rootAbility?.payCosts?.hasTapCost() == true

    /** Identify a producer without a manual activation context by the units Forge put in the pool. */
    private fun producingAbilityGrpId(cardId: ForgeCardId): Int {
        val card = bridge.findCard(cardId) ?: return 0
        val pool = card.controller.manaPool.toList()
        val ability =
            card.manaAbilities.singleOrNull { sa ->
                // The mana part may sit on a sub-ability (Nyx Lotus: choose a colour, then add mana).
                sa.allManaParts.any { part -> part.lastManaProduced.any { made -> pool.any { it === made } } }
            } ?: return 0
        return bridge.resolveAbilityIdentity(card, ability)?.abilityGrpId ?: 0
    }

    /** What the last hit struck, until a life total changes. Forge gains lifelink life before any other change. */
    private var lastHit: GameEntity? = null

    /** Forge records each hit with its source as the rules saw it, also when that source has left the battlefield. */
    private fun isLifelinkGain(source: ForgeCardId): Boolean {
        val target = lastHit ?: return false
        val hit = target.damageReceivedThisTurn.lastOrNull() ?: return false
        val dealer = target.game.getDamageLKI(hit)?.left ?: return false
        return dealer.id == source.value && dealer.hasKeyword(Keyword.LIFELINK)
    }

    override fun visit(ev: GameEventCardDamaged) {
        lastHit = bridge.findCard(ForgeCardId(ev.card().id))
        frame.add(
            GameEvent.DamageDealtToCard(
                sourceCardId = ForgeCardId(ev.source().id),
                targetCardId = ForgeCardId(ev.card().id),
                amount = ev.amount(),
                deathtouch = ev.type() == GameEventCardDamaged.DamageType.Deathtouch,
                sourceKind = ev.sourceKind().toLeyline(),
                precedingZoneMoves = zoneMoves.size,
            ),
        )
    }

    override fun visit(ev: GameEventPlayerDamaged) {
        val seat = bridge.seatOf(ev.target()) ?: return
        val source = ev.source() ?: return
        lastHit = bridge.getPlayer(seat)
        frame.add(
            GameEvent.DamageDealtToPlayer(
                sourceCardId = ForgeCardId(source.id),
                targetSeatId = seat,
                amount = ev.amount(),
                sourceKind = ev.sourceKind().toLeyline(),
                precedingZoneMoves = zoneMoves.size,
                changesLife = !ev.infect(),
            ),
        )
    }

    override fun visit(ev: GameEventPlayerLivesChanged) {
        val seat = bridge.seatOf(ev.player()) ?: return
        val cause = ev.cause()
        val source = (ev.gainSourceId().takeIf { it > 0 } ?: cause?.sourceCardId()?.takeIf { it > 0 })?.let(::ForgeCardId)
        val lifelink = ev.gainSourceId() > 0 && source != null && isLifelinkGain(source)
        lastHit = null
        val payer = openCostPayment()?.takeIf { ev.newLives() < ev.oldLives() && it.rootAbility.id == cause?.rootAbilityId() }
        frame.add(
            GameEvent.LifeChanged(
                seatId = seat,
                oldLife = ev.oldLives(),
                newLife = ev.newLives(),
                damage = ev.damage(),
                source = source,
                sourceAbilityForgeId = cause?.let(::resolvingAbilityId) ?: 0,
                lifelink = lifelink,
                paidFor =
                    payer?.hostCard?.let { GameEvent.CostPayer(ForgeCardId(it.id), payer.isManaAbility) },
            ),
        )
    }

    /**
     * The stack ID of the ability [cause] belongs to while it resolves, else 0. A trigger's stack ID is its wrapper's;
     * its first effect names the wrapped ability as root, a later one can name the wrapper (Extort's gain).
     */
    private fun resolvingAbilityId(cause: GameEventZoneChangeCause): Int {
        val resolving =
            bridge
                .getGame()
                ?.stack
                ?.resolvingAbility
                ?.takeUnless { it.isSpell } ?: return 0
        val root = (resolving as? WrappedAbility)?.wrappedAbility ?: resolving
        return resolving.id.takeIf { cause.rootAbilityId() == it || cause.rootAbilityId() == root.rootAbility.id } ?: 0
    }

    private fun ForgeDamageSourceKind.toLeyline(): DamageSourceKind =
        when (this) {
            ForgeDamageSourceKind.Combat -> DamageSourceKind.Combat
            ForgeDamageSourceKind.SpellOrAbility -> DamageSourceKind.SpellOrAbility
            ForgeDamageSourceKind.Fight -> DamageSourceKind.Fight
        }

    override fun visit(ev: GameEventFlipCoin) {
        val flipperView = ev.flipper() ?: return
        val sa = ev.sa() ?: return
        val won = ev.won()
        val flipper = bridge.seatOf(flipperView) ?: return
        val card = sa.hostCard ?: return
        val abilityContext = pendingStackAbilities.contextFor(sa.id)
        val abilityForgeId = sa.id.takeIf { abilityContext != null } ?: 0
        val event =
            GameEvent.CoinFlipped(
                flipperSeatId = flipper,
                sourceCardId = ForgeCardId(card.id),
                abilityForgeId = abilityForgeId,
                abilityGrpId = abilityContext?.abilityGrpId ?: 0,
                result = if (won) GameEvent.CoinFlipped.WON else GameEvent.CoinFlipped.LOST,
            )
        frame.add(event)
        log.debug(
            "event: CoinFlipped card={} flipper={} abilityForgeId={} result={}",
            card.name,
            flipper,
            abilityForgeId,
            event.result,
        )
    }

    override fun visit(ev: GameEventDieResult) {
        val roller = bridge.seatOf(ev.roller()) ?: return
        val source = ev.sa()?.hostCard
        // A mana ability used to pay during a resolution rolls on its own account.
        val cause = resolvingAbility()?.takeIf { source == null || it.hostCard?.id == source.id }
        frame.add(
            GameEvent.DieRolled(
                rollerSeatId = roller,
                faces = ev.sides(),
                naturalResult = ev.naturalResult(),
                result = ev.result(),
                ignored = ev.ignored(),
                abilityForgeId = cause?.takeUnless { it.isSpell }?.id ?: 0,
                sourceCardId = (source?.id ?: cause?.hostCard?.id)?.let(::ForgeCardId),
            ),
        )
    }

    override fun visit(ev: GameEventAttackersDeclared) {
        val seat = bridge.seatOf(ev.player()) ?: return
        val ids = ev.attackersMap().values().map { ForgeCardId(it.id) }
        if (ids.isNotEmpty()) {
            frame.add(GameEvent.AttackersDeclared(ids, seat))
        }
    }

    override fun visit(ev: GameEventBlockersDeclared) {
        val seat = bridge.seatOf(ev.defendingPlayer()) ?: return
        // Flatten all blocking creatures from the nested map
        val ids =
            ev.blockers().values.flatMap { multimap ->
                multimap.keys().map { ForgeCardId(it.id) }
            }
        if (ids.isNotEmpty()) {
            frame.add(GameEvent.BlockersDeclared(ids, seat))
        }
    }

    // -- Group A: zone-transition disambiguation --

    override fun visit(ev: GameEventCardSacrificed) {
        val card = ev.card()
        val seat = bridge.seatOf(card.controller) ?: return
        val cause = ev.cause()
        frame.add(
            GameEvent.CardSacrificed(
                cardId = ForgeCardId(card.id),
                seatId = seat,
                sourceCardId = cause?.sourceCardId()?.takeIf { it != 0 }?.let(::ForgeCardId),
                sourceAbilityForgeId = cause?.abilityId() ?: 0,
                costPayment = cause?.costPayment() ?: false,
            ),
        )
        log.debug("event: CardSacrificed card={} seat={}", card.name, seat)
    }

    override fun visit(ev: GameEventCardDestroyed) {
        val card = ev.card() ?: return
        val seat = bridge.seatOf(card.controller) ?: return
        val cause = ev.cause()
        val sourceId = cause?.sourceCardId()?.takeIf { it != 0 } ?: ev.activator()?.id
        frame.add(
            GameEvent.CardDestroyed(
                cardId = ForgeCardId(card.id),
                seatId = seat,
                sourceCardId = sourceId?.let(::ForgeCardId),
                sourceAbilityForgeId = cause?.abilityId() ?: 0,
                destruction = destructionCause(ev, ForgeCardId(card.id)),
            ),
        )
        log.debug("event: CardDestroyed card={} seat={} source={}", card.name, seat, sourceId?.let { ForgeCardId(it) })
    }

    /**
     * A destroy with no causing ability and no activator is the lethal-damage /
     * deathtouch state-based action — but only when damage evidence exists.
     * The state-effects pass consumes the card's deathtouch flag before the
     * destroy event fires, so the same-frame damage events are the signal:
     * damage lands and the SBA destroy fires inside one event frame. A
     * deathtouch destroy split across frames would downgrade to LethalDamage —
     * the marked-damage fallback has no cross-frame deathtouch counterpart.
     */
    private fun destructionCause(
        ev: GameEventCardDestroyed,
        cardId: ForgeCardId,
    ): DestructionCause {
        if (ev.cause() != null || ev.activator() != null) return DestructionCause.Effect
        val frameDamage =
            frame.filterIsInstance<GameEvent.DamageDealtToCard>().filter { it.targetCardId == cardId }
        return when {
            frameDamage.any { it.deathtouch } -> DestructionCause.Deathtouch
            frameDamage.isNotEmpty() || (bridge.findCard(cardId)?.damage ?: 0) > 0 ->
                DestructionCause.LethalDamage
            else -> DestructionCause.Effect
        }
    }

    // -- Group A+: attachment events --

    override fun visit(ev: GameEventCardAttachment) {
        val card = ev.equipment()
        val seat = bridge.seatOf(card.controller) ?: return
        val newTarget = ev.newTarget()
        if (newTarget != null) {
            val target = bridge.attachmentTarget(newTarget) ?: return
            frame.add(GameEvent.CardAttached(ForgeCardId(card.id), target, seat))
            log.debug("event: CardAttached card={} target={} seat={}", card.name, newTarget.name, seat)
        } else {
            val oldTarget = bridge.attachmentTarget(ev.oldEntity())
            val invalidatingGrpId =
                if (isResolvingReconfigureUnattach(card.id)) {
                    KeywordAbilityIds.RECONFIGURE_UNATTACH
                } else {
                    0
                }
            frame.add(GameEvent.CardDetached(ForgeCardId(card.id), seat, oldTarget, invalidatingGrpId))
            log.debug("event: CardDetached card={} seat={}", card.name, seat)
        }
    }

    private fun isResolvingReconfigureUnattach(cardId: Int): Boolean {
        val sa =
            bridge
                .getGame()
                ?.stack
                ?.peek()
                ?.spellAbility ?: return false
        return sa.hostCard?.id == cardId && sa.api == ApiType.Unattach && sa.getParam("PrecostDesc") == "Reconfigure"
    }

    private fun exileUnderSourceId(card: CardView): Int? {
        card.exiledWith?.id?.let { return it }
        val sa =
            bridge
                .getGame()
                ?.stack
                ?.peek()
                ?.spellAbility ?: return null
        if (sa.api != ApiType.ChangeZone || sa.getParam("Destination") != "Exile") return null
        if (sa.getParam("Duration") != "UntilHostLeavesPlay" && !sa.hasParam("IsCurse")) return null
        return sa.hostCard?.id
    }

    // -- Group B: annotation-producing events --

    override fun visit(ev: GameEventCardCounters) {
        // Dungeon level events are room-entry cues; DungeonStatus projects the marker.
        if (ev
                .card()
                .currentState.type.isDungeon &&
            ev.type().`is`(CounterEnumType.LEVEL)
        ) {
            return
        }
        val cardId = ForgeCardId(ev.card().id)
        val affectorAbilityForgeId = resolvingCounterTriggerAbilityIdFor(cardId) ?: 0
        val owner = bridge.seatOf(ev.card().owner)
        frame.add(
            GameEvent.CountersChanged(
                cardId = cardId,
                counterType = CounterTypes.forgeName(ev.type()),
                oldCount = ev.oldValue(),
                newCount = ev.newValue(),
                affectorAbilityForgeId = affectorAbilityForgeId,
                affectorCardId = cardId.takeIf { affectorAbilityForgeId != 0 },
                precedingZoneMoves = zoneMoves.size,
                zoneId = ev.card().zone?.let { zone -> owner?.let { zoneTypeToProtocolId(zone, it) } },
            ),
        )
        log.debug("event: CountersChanged card={} {} {}→{}", ev.card().name, ev.type(), ev.oldValue(), ev.newValue())
    }

    private fun resolvingCounterTriggerAbilityIdFor(cardId: ForgeCardId): Int? {
        val game = bridge.getGame() ?: return null
        val card = bridge.findCard(cardId) ?: return null
        if (!game.stack.isResolving(card)) return null
        val ability = game.stack.peek()?.spellAbility ?: return null
        val context = pendingStackAbilities.contextFor(ability.id) ?: return null
        if (context.kind != PendingStackAbilityKind.Trigger || context.sourceCardId != cardId) return null
        val triggerDescription = ability.trigger?.getParam("TriggerDescription").orEmpty()
        return ability.id.takeIf {
            context.abilityGrpId == KeywordAbilityIds.TRAINING ||
                triggerDescription.startsWith("Opus —") ||
                triggerDescription.startsWith("Void —")
        }
    }

    private fun pendingTriggerAbilityIdentity(
        ability: SpellAbility?,
        definition: AbilityDefinitionRef?,
        isTrigger: Boolean,
    ): ResolvedAbilityIdentity? {
        if (!isTrigger || ability == null || definition == null) return null
        val triggerId = ability.trigger?.id ?: return null
        val abilityGrpId =
            bridge.pendingTriggerCleanupAbilityGrpId(triggerId)
                ?: bridge.pendingTriggerAbilityGrpId(triggerId)
                ?: bridge.resolveSpawningTriggerAbilityGrpId(ability.trigger)
                ?: return null
        return ResolvedAbilityIdentity(definition, abilityGrpId)
    }

    override fun visit(ev: GameEventPlayerCounters) {
        val seat = bridge.seatOf(ev.receiver()) ?: return
        val type = ev.type() ?: return
        frame.add(
            GameEvent.PlayerCountersChanged(
                seatId = seat,
                counterType = CounterTypes.forgeName(type),
                oldCount = ev.oldValue(),
                newCount = ev.amount(),
            ),
        )
        log.debug("event: PlayerCountersChanged seat={} {} {}→{}", seat, type.name, ev.oldValue(), ev.amount())
    }

    override fun visit(ev: GameEventShuffle) {
        val seat = bridge.seatOf(ev.player()) ?: return
        val affectorCardId =
            ev
                .source()
                ?.hostCard
                ?.id
                ?.let(::ForgeCardId)
        frame.add(GameEvent.LibraryShuffled(seat, affectorCardId = affectorCardId, zoneMovesBefore = zoneMoves.size))
        log.debug("event: LibraryShuffled seat={}", seat)
    }

    override fun visit(ev: GameEventScry) {
        val seat = bridge.seatOf(ev.player()) ?: return
        val arranged =
            bridge.cutCoordinator
                .promptRuntimes(seat)
                .grouping
                .pollArrangement(seat, GroupingContext.Scry_a0f6)
        frame.add(GameEvent.Scry(seat, arranged?.topIds.orEmpty(), arranged?.awayIds.orEmpty()))
        log.debug("event: Scry seat={} top={} bottom={}", seat, arranged?.topIds.orEmpty(), arranged?.awayIds.orEmpty())
    }

    override fun visit(ev: GameEventSurveil) {
        val seat = bridge.seatOf(ev.player()) ?: return
        val arranged =
            bridge.cutCoordinator
                .promptRuntimes(seat)
                .grouping
                .pollArrangement(seat, GroupingContext.Surveil)
        frame.add(GameEvent.Surveil(seat, arranged?.topIds.orEmpty(), arranged?.awayIds.orEmpty()))
        log.debug("event: Surveil seat={} lib={} gy={}", seat, arranged?.topIds.orEmpty(), arranged?.awayIds.orEmpty())
    }

    // Per-card surveil event — fired from Player.surveil() in our Forge fork
    // for each card moved to graveyard. Lets ZoneMoveLedger distinguish
    // surveil (Library→GY) from mill (Library→GY).
    override fun visit(ev: GameEventCardSurveiled) {
        val seat = bridge.seatOf(ev.card().controller) ?: return
        val sourceId = ev.causeCard()?.id
        frame.add(GameEvent.CardSurveiled(ForgeCardId(ev.card().id), seat, sourceId?.let { ForgeCardId(it) }))
        log.debug("event: CardSurveiled card={} seat={} source={}", ev.card().name, seat, sourceId?.let { ForgeCardId(it) })
    }

    /**
     * Token creation is announced from the token's zone change from no zone onto the battlefield, not from
     * Forge's token-created event: effects such as empower, recruit and token copies create tokens without
     * naming them in that event, and each token enters through exactly one zone change.
     */
    private fun addTokenCreated(
        card: Card,
        seat: SeatId,
    ) {
        val spawningAbility = card.tokenSpawningAbility?.rootAbility
        val resolvingAbility =
            bridge
                .getGame()
                ?.stack
                ?.peek()
                ?.spellAbility
                ?.takeIf { pendingStackAbilities.contextFor(it.id) != null }
        val sourceAbility =
            resolvingAbility
                ?.takeIf { spawningAbility == null || it.hostCard?.id == spawningAbility.hostCard?.id }
                ?: spawningAbility
        val sourceId = sourceAbility?.hostCard?.id
        val sourceAbilityId =
            sourceAbility
                ?.takeIf { it.isAbility && !it.isSpell }
                ?.id
                ?: 0
        if (sourceId != null && sourceAbilityId != 0) tokenParentAbilityIds[ForgeCardId(card.id)] = sourceAbilityId
        frame.add(
            GameEvent.TokenCreated(
                ForgeCardId(card.id),
                seat,
                sourceId?.let { ForgeCardId(it) },
                sourceAbilityId,
            ),
        )
        log.debug(
            "event: TokenCreated card={} seat={} source={} sourceAbilityId={}",
            card.name,
            seat,
            sourceId?.let { ForgeCardId(it) },
            sourceAbilityId,
        )
    }

    override fun visit(ev: GameEventControllerChanged) {
        val card = ev.card()
        val oldSeat = bridge.seatOf(ev.oldController()) ?: return
        val newSeat = bridge.seatOf(ev.newController()) ?: return
        frame.add(GameEvent.ControllerChanged(ForgeCardId(card.id), oldSeat, newSeat))
        log.debug("event: ControllerChanged card={} {} -> {}", card.name, oldSeat, newSeat)
    }

    // -- Group C: combat enrichment --

    override fun visit(ev: GameEventCombatEnded) {
        frame.add(GameEvent.CombatEnded)
        log.debug("event: CombatEnded")
    }

    // -- Group D: phase/turn events --

    override fun visit(ev: GameEventTurnBegan) {
        val seat = bridge.seatOf(ev.turnOwner()) ?: return
        frame.add(GameEvent.TurnStarted(seat))
        log.debug("event: TurnStarted seat={}", seat)
    }

    override fun visit(ev: GameEventTurnPhase) {
        val seat = bridge.seatOf(ev.playerTurn()) ?: return
        val phase = PlayerMapper.mapPhase(ev.phase()).number
        val step = PlayerMapper.mapStep(ev.phase()).number
        frame.add(GameEvent.PhaseChanged(seat, phase, step))
        log.debug("event: PhaseChanged seat={} phase={} step={}", seat, phase, step)
    }

    // -- helpers --

    private fun consumeExileUnderSource(forgeCardId: Int): ForgeCardId? {
        val id = ForgeCardId(forgeCardId)
        for (seat in bridge.allSeatIds()) {
            bridge
                .promptBridge(SeatId(seat))
                .journal
                .consumeExiledUnderSource(id)
                ?.let { return it }
        }
        return null
    }

    /**
     * Check if a card is marked as a legend rule SBA victim.
     *
     * [TargetingCoordinator.recordLegendVictim] records [PromptSideEffect.LegendVictim]
     * events into the [PromptJournal] of the active prompt bridge. We drain all seats'
     * journals via [PromptJournal.consumeLegendVictim] so the entry doesn't leak to future SBAs.
     */
    private fun isLegendRuleVictim(forgeCardId: Int): Boolean {
        val id = ForgeCardId(forgeCardId)
        for (seat in bridge.allSeatIds()) {
            if (bridge.promptBridge(SeatId(seat)).journal.consumeLegendVictim(id)) return true
        }
        return false
    }

    private fun consumeEnlistTapAffector(forgeCardId: ForgeCardId): ForgeCardId? {
        for (seat in bridge.allSeatIds()) {
            bridge
                .promptBridge(SeatId(seat))
                .journal
                .consumeEnlistTapAffector(forgeCardId)
                ?.let { return it }
        }
        return null
    }

    private fun peekEnlistedByAttacker(attackerForgeCardId: ForgeCardId): ForgeCardId? {
        for (seat in bridge.allSeatIds()) {
            bridge
                .promptBridge(SeatId(seat))
                .journal
                .peekEnlistedByAttacker(attackerForgeCardId)
                ?.let { return it }
        }
        return null
    }

    /**
     * Compute client color ordinals from a land's mana abilities.
     * Each mana ability contributes one client ordinal per color it produces.
     * Basic lands → single entry (e.g. [2] for Island).
     * Dual/multi-lands → multiple entries (e.g. [3, 5] for Jungle Hollow).
     * Uses [AbilityManaPart.mana] which resolves Combo/Chosen/ColorID keywords,
     * then maps each color through [ManaColorMapping.fromProduced] → ManaColor
     * proto ordinal (W=1, U=2, B=3, R=4, G=5).
     */
    private fun computeColorOrdinals(card: Card): List<Int> =
        card
            .getManaAbilities()
            .flatMap { sa ->
                val mana = sa.manaPart ?: return@flatMap emptyList()
                val produced = if (mana.isComboMana) mana.getComboColors(sa) else mana.origProduced
                produced.split(" ").mapNotNull { token ->
                    ManaColorMapping.fromProduced(token)?.number
                }
            }

    /** True if the card has a discard-replacement keyword (Madness, Mayhem) — these
     *  redirect Hand→GY discards to Hand→Exile but client still tags them as Discard.
     *  Reads directly from the live Forge [Card] via [CardView.id] so we don't
     *  depend on card-DB keyword tables (the Arena DB does not expose a
     *  keyword-name map, and BaseIds for Madness/Mayhem are not
     *  yet populated — see TODO in KEYWORD_BASE_IDS). */
    private fun hasDiscardReplacementKeyword(cardView: CardView): Boolean {
        val forgeCard = bridge.findCard(ForgeCardId(cardView.id)) ?: return false
        val keywords = forgeCard.rules?.mainPart?.keywords ?: return false
        return keywords.any { kw ->
            val u = kw.uppercase()
            u.startsWith("MADNESS") || u.startsWith("MAYHEM")
        }
    }
}

/** Retain operation facts while correlating a matching effect with its resolving stack owner. */
internal fun zoneMoveCause(
    cause: GameEventZoneChangeCause?,
    resolvingCause: GameEventZoneChangeCause?,
    isResolving: Boolean,
    explicitOwnerRegistered: Boolean,
    resolvingAbility: SpellAbility? = null,
): ZoneMoveCause? {
    val owner =
        resolvingCause?.takeIf {
            isResolving &&
                cause?.costPayment() != true &&
                !explicitOwnerRegistered &&
                (cause == null || cause.sourceCardId() == it.sourceCardId())
        }
    val observed = cause ?: owner ?: return null
    return ZoneMoveCause(
        sourceCardId = observed.sourceCardId().takeIf { it != 0 }?.let(::ForgeCardId),
        abilityForgeId = observed.abilityId(),
        rootAbilityForgeId = observed.rootAbilityId(),
        api = observed.api()?.name,
        costPayment = observed.costPayment(),
        stackAbilityForgeId = owner?.abilityId() ?: observed.stackAbilityId(),
        randomBottom = cause?.randomizesBottom(resolvingAbility) == true,
    )
}

/** ChangeZoneAllEffect orders or randomizes the batch according to the exact moving sub-ability. */
private fun GameEventZoneChangeCause.randomizesBottom(resolvingAbility: SpellAbility?): Boolean {
    if (api() != ApiType.ChangeZoneAll || costPayment()) return false
    val root = (resolvingAbility as? WrappedAbility)?.wrappedAbility ?: resolvingAbility
    val operation = generateSequence(root) { it.subAbility }.firstOrNull { it.id == abilityId() } ?: return false
    return operation.hasParam("RandomOrder") &&
        operation.getParam("Destination") == "Library" &&
        operation.getParam("LibraryPosition") == "-1"
}
