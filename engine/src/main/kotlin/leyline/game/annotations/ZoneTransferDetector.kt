package leyline.game.annotations

import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.GrpId
import leyline.bridge.types.InstanceId
import leyline.bridge.types.ProjectionKey
import leyline.bridge.types.SeatId
import leyline.bridge.types.SelectedAdditionalCost
import leyline.bridge.types.StackAbilityKey
import leyline.game.data.KeywordAbilityIds
import leyline.game.event.GameEvent
import leyline.game.event.Zone
import leyline.game.event.ZoneMove
import leyline.game.event.ZoneMovePublicFace
import leyline.game.mapping.ZoneIds
import leyline.game.state.InstanceIdRegistry
import leyline.game.state.ZoneHandoff
import leyline.game.state.ZoneHandoffProjection
import leyline.game.state.ZoneProjectionLifecycle
import org.slf4j.LoggerFactory
import wotc.mtgo.gre.external.messaging.Messages.*
import kotlin.collections.iterator

data class AppliedTransfer(
    val origId: Int,
    val newId: Int,
    val category: TransferCategory,
    val srcZoneId: Int,
    val destZoneId: Int,
    val forgeCardId: ForgeCardId? = null,
    val grpId: Int,
    val ownerSeatId: Int,
    /** InstanceId of the ability/spell that caused this transfer (for affectorId). */
    val affectorId: Int = 0,
    /** client ManaColor ordinals for land color production (W=1, U=2, B=3, R=4, G=5). */
    val colorOrdinals: List<Int> = emptyList(),
    /** True when this PlayLand transfer came from a modal DFC land face. */
    val isMdfcLandPlay: Boolean = false,
    val landPlaySeat: SeatId? = null,
    /** True if this transfer is an adventure spell cast (UserActionTaken actionType=16). */
    val isAdventureCast: Boolean = false,
    /** True if this transfer is an Omen spell cast (UserActionTaken actionType=24). */
    val isOmenCast: Boolean = false,
    /** Non-zero when this CastSpell transfer used an alternate cost (Madness, Flashback,
     *  Warp, Cycling, Impending). Carries the client ability grpId for the alt-cost. */
    val altCostAbilityGrpId: Int = 0,
    /** Cast-through ability identity when it differs from [altCostAbilityGrpId]. */
    val castAbilityGrpId: Int = altCostAbilityGrpId,
    /** Non-zero when the cast paid Kicker. Carries the per-card Kicker ability grpId. */
    val kickerAbilityGrpId: Int = 0,
    val additionalCostGrpId: Int = 0,
    val selectedCost: SelectedAdditionalCost? = null,
    /** Non-zero when the cast chose an X value. Drives CastingTimeOption type=ChooseX. */
    val chosenX: Int = 0,
    val openingHandAbilityInstanceId: Int = 0,
    val openingHandAbilityGrpId: Int = 0,
    val openingHandSeatId: Int = 0,
    internal val moveOrder: Int? = null,
    internal val randomizedReturn: Boolean = false,
)

/** A triggered or activated ability that just appeared on the stack (no previousZone entry).
 *
 *  [isActivatedAbility] — true when the source SpellCast event flagged the
 *  stack item as an activated ability (cycling, channel, unearth, …) rather
 *  than a triggered one. Activated abilities skip the persistent
 *  `TriggeringObject` annotation: that is reserved for triggers.
 *
 *  [activationZoneId] — when [isActivatedAbility] is true and the matching
 *  SpellCast event carried an explicit `activationZoneId`, prefer it over the
 *  snapshot-derived [sourceZoneId] (which can read 0 when the source card's
 *  pre-cost zone wasn't tracked through the snapshot diff — common for
 *  puzzle-injected starting states). Zero means "fall back to [sourceZoneId]". */
data class StackAbilityAppearance(
    val abilityInstanceId: Int,
    val sourceCardInstanceId: Int,
    val sourceZoneId: Int,
    val grpId: Int,
    val isActivatedAbility: Boolean = false,
    val isActivatedDiscover: Boolean = false,
    val activationZoneId: Int = 0,
    val triggeringObjectInstanceId: Int? = null,
    val triggeringObjectSuccessor: Int? = null,
    val triggeringObjectZoneId: Int = 0,
    val wardTargetingAbilityId: Int? = null,
    val voidTrigger: Boolean = false,
    /** A triggered ability being ordered; its TriggeringObject follows when it reaches the stack. */
    val inPending: Boolean = false,
)

/** A triggered ability that was on the stack and is now gone (resolved or fizzled). */
data class StackAbilityDisappearance(
    val abilityInstanceId: Int,
    val sourceCardInstanceId: Int,
    val grpId: Int,
    val hasFizzled: Boolean,
    /** Left Pending without reaching the stack; no resolution deletes it. */
    val fromPending: Boolean = false,
)

data class SnapshotTransferFallback(
    val forgeCardId: ForgeCardId?,
    val srcZoneId: Int,
    val destZoneId: Int,
)

/**
 * Result of zone-transfer detection.
 *
 * Contains patched copies of gameObjects/zones (with reallocated instanceIds
 * and Limbo entries) plus deferred side effects the caller must apply.
 */
data class TransferResult(
    /** Detected zone transfers for annotation building. */
    val transfers: List<AppliedTransfer>,
    /** GameObjects with instanceIds patched for zone transfers. */
    val patchedObjects: List<GameObjectInfo>,
    /** Zones with instanceIds patched + Limbo entries appended. */
    val patchedZones: List<ZoneInfo>,
    val lifecycle: ZoneProjectionLifecycle = ZoneProjectionLifecycle(),
    /** Triggered abilities that just appeared on the stack. */
    val stackAbilityAppearances: List<StackAbilityAppearance> = emptyList(),
    /** Triggered abilities that left the stack (resolved/fizzled). */
    val stackAbilityDisappearances: List<StackAbilityDisappearance> = emptyList(),
    /**
     * Planned id reallocations for zone-transferred cards. The enclosing
     * projection transition commits them after mapping succeeds.
     * Empty when no zone transfers occurred.
     */
    val idReallocations: List<InstanceIdRegistry.IdReallocation> = emptyList(),
    /** Degraded transfers with no matching ordered Forge zone operation. */
    val snapshotFallbacks: List<SnapshotTransferFallback> = emptyList(),
    /** Temporary headers and linked faces exposed only for this transfer frame. */
    val transientTransferObjectIds: Set<Int> = emptySet(),
)

internal data class ZoneTransferContext(
    val previousZones: Map<Int, Int>,
    val keyLookup: (InstanceId) -> ProjectionKey?,
    val idAllocator: (ForgeCardId) -> InstanceIdRegistry.IdReallocation,
    val idLookup: (ProjectionKey) -> InstanceId,
    /** Resolve grpId for a source card's ForgeCardId (for stack ability resolution annotations). */
    val grpIdResolver: (ForgeCardId) -> GrpId = { GrpId(0) },
    /** True when [ForgeCardId] is currently foretold. */
    val isForetoldLookup: (ForgeCardId) -> Boolean = { false },
    val pendingSpellCastLookup: (ForgeCardId) -> GameEvent.SpellCast? = { null },
    val pendingSpellResolutionLookup: (ForgeCardId) -> GameEvent.SpellResolved? = { null },
    /** True when a Forge card with this id exists. */
    val forgeCardKnown: (ForgeCardId) -> Boolean = { true },
    val stackAbilityLookup: (StackAbilityKey) -> StackAbilitySourceFacts? = { null },
    val paradigmSourceIidLookup: (ForgeCardId) -> Int? = { null },
    /** Cut-scoped source zone for stack lifecycle events. */
    val sourceZoneLookup: (ForgeCardId) -> Int? = { null },
    val zoneMoves: List<ZoneMove> = emptyList(),
    val redrawnArrivals: List<RedrawnArrival> = emptyList(),
)

/** A card put into a library, shuffled there and moved out again in one frame: the move in, and the ID it gave the card. */
internal data class RedrawnArrival(
    val move: ZoneMove,
    val realloc: InstanceIdRegistry.IdReallocation,
)

internal data class StackAbilitySourceFacts(
    val sourceCardId: ForgeCardId,
    val isActivatedAbility: Boolean,
)

/**
 * Stage 1 of the annotation pipeline: detect zone transfers and realloc instanceIds.
 *
 * Pure functions — no shared mutable state.
 */
@Suppress("LargeClass")
object ZoneTransferDetector {
    private val log = LoggerFactory.getLogger(ZoneTransferDetector::class.java)

    private fun logicalZone(zoneId: Int): Int = if (zoneId == ZoneIds.PHASED_OUT) ZoneIds.BATTLEFIELD else zoneId

    /**
     * Detect zone transfers — pure overload.
     * Takes [ZoneTransferContext] instead of a bridge for independent testability.
     *
     * Returns a [TransferResult] with patched copies of objects/zones.
     * Does not mutate [gameObjects] or [zones]. Uses [idAllocator]
     * for ID allocation but defers tracking side effects (retireToLimbo, recordZone)
     * to the caller via the result.
     */
    @Suppress(
        "LongMethod",
        // Detection branches per Forge zone-transfer category (cast, resolve,
        // exile, foretell, designation-related, mana-pay, etc.). Each new
        // category adds an arm.
        "CyclomaticComplexMethod",
    )
    internal fun detectZoneTransfers(
        gameObjects: List<GameObjectInfo>,
        zones: List<ZoneInfo>,
        events: List<GameEvent>,
        context: ZoneTransferContext,
    ): TransferResult {
        val previousZones = context.previousZones
        val keyLookup = context.keyLookup
        val forgeIdLookup: (InstanceId) -> ForgeCardId? = { keyLookup(it) as? ForgeCardId }
        val idAllocator = context.idAllocator
        val idLookup = context.idLookup
        val grpIdResolver = context.grpIdResolver
        val isForetoldLookup = context.isForetoldLookup
        val pendingSpellCastLookup = context.pendingSpellCastLookup
        val pendingSpellResolutionLookup = context.pendingSpellResolutionLookup
        val forgeCardKnown = context.forgeCardKnown
        val paradigmSourceIidLookup = context.paradigmSourceIidLookup
        val ledgerIntents = ZoneMoveLedger.fold(context.zoneMoves, events)
        val randomized = ZoneMoveLedger.randomizedReturns(context.zoneMoves)
        val pendingLedgerIntents = ledgerIntents.toMutableList()
        val projection = ZoneHandoffProjection(gameObjects, zones)
        val patchedObjects = projection.objects
        val patchedZones = projection.zones
        val transfers = mutableListOf<AppliedTransfer>()
        val snapshotFallbacks = mutableListOf<SnapshotTransferFallback>()
        val chains =
            publicTransferChains(projection, context, ledgerIntents, events) + redrawnArrivals(projection, context, ledgerIntents)
        val chainMoves = chains.flatten()
        val chainIntents = chainMoves.associate { (transfer, intent) -> transfer.newId to intent }
        val chainIds = chainMoves.mapTo(mutableSetOf()) { it.first.newId }
        transfers.addAll(chainMoves.map { it.first })

        for (i in patchedObjects.indices) {
            val obj = patchedObjects[i]
            if (obj.instanceId in chainIds) continue
            val prevZone = previousZones[obj.instanceId]?.let(::logicalZone)
            if (prevZone != null && prevZone != logicalZone(obj.zoneId)) {
                // A reveal follows the underlying card's zone. Its view never moves a card
                // and must not borrow a resolving spell's identity from a shared grpId.
                if (obj.type == GameObjectType.RevealedCard) {
                    projection.recordZone(obj.instanceId to obj.zoneId)
                    continue
                }
                if (prevZone == ZoneIds.STACK && obj.zoneId == ZoneIds.SUPPRESSED) {
                    projection.recordZone(obj.instanceId to obj.zoneId)
                    continue
                }
                // An ordered trigger moves from Pending onto the stack under the same ID.
                if (prevZone == ZoneIds.PENDING && obj.zoneId == ZoneIds.STACK && obj.type == GameObjectType.Ability) {
                    projection.recordZone(obj.instanceId to obj.zoneId)
                    continue
                }
                val forgeCardId =
                    forgeIdLookup(InstanceId(obj.instanceId))
                        ?: spellCastCardIdFor(obj.grpId, events, grpIdResolver)
                        ?: spellResolvedCardIdFor(obj.grpId, events, grpIdResolver)
                        ?: paradigmCopyCardIdFor(obj.instanceId, events)
                if (isCollapsedParadigmOriginal(obj, prevZone, forgeCardId, ledgerIntents)) {
                    val collapsedForgeCardId = forgeCardId ?: continue
                    addCollapsedParadigmOriginalTransfers(
                        projection = projection,
                        obj = obj,
                        objectIndex = i,
                        prevZone = prevZone,
                        forgeCardId = collapsedForgeCardId,
                        transfers = transfers,
                        idAllocator = idAllocator,
                    )
                    continue
                }
                val ledgerIntent =
                    forgeCardId?.let { id ->
                        pendingLedgerIntents.removeFirstOrNull { it.matches(id, prevZone, obj.zoneId) }
                    }
                val baseCategory =
                    if (obj.zoneId == ZoneIds.STACK && forgeCardId != null && pendingSpellCastLookup(forgeCardId) != null) {
                        TransferCategory.CastSpell
                    } else if (prevZone == ZoneIds.STACK && obj.zoneId != ZoneIds.EXILE && forgeCardId != null) {
                        val pendingResolution = pendingSpellResolutionLookup(forgeCardId)
                        when {
                            pendingResolution?.hasFizzled == true -> TransferCategory.Countered
                            pendingResolution != null -> TransferCategory.Resolve
                            else ->
                                categoryForTransfer(
                                    obj,
                                    prevZone,
                                    obj.zoneId,
                                    forgeCardId,
                                    events,
                                    ledgerIntent,
                                )
                        }
                    } else {
                        categoryForTransfer(
                            obj,
                            prevZone,
                            obj.zoneId,
                            forgeCardId,
                            events,
                            ledgerIntent,
                        )
                    }
                // Foretell override: a Hand→Exile transfer where the destination card
                // is foretold (Card.foretold==true && Card.isInZone(Exile)) is the
                // foretell action, not a generic Exile. Forge fires no card-specific
                // event for this — we detect it via the post-transfer card state.
                val isHandToExile =
                    (prevZone in ZoneIds.hands) &&
                        obj.zoneId == ZoneIds.EXILE
                val category =
                    if (isHandToExile && forgeCardId != null && isForetoldLookup(forgeCardId)) {
                        TransferCategory.Foretell
                    } else {
                        baseCategory
                    }
                if (ledgerIntent?.origin != TransferPlanOrigin.Event) {
                    snapshotFallbacks.add(SnapshotTransferFallback(forgeCardId, prevZone, obj.zoneId))
                    log.debug(
                        "snapshot transfer fallback card={} {}->{}",
                        forgeCardId,
                        prevZone,
                        obj.zoneId,
                    )
                }
                // Allocate new instanceId for zone transfer (protocol requires this).
                // Exception: Resolve (Stack→Battlefield) keeps the same instanceId.
                val handoff =
                    if (!keepsSameInstanceId(category, obj.zoneId) && forgeCardId != null) {
                        ZoneHandoff.fromRealloc(idAllocator(forgeCardId), obj.zoneId)
                    } else {
                        ZoneHandoff.keepingSameInstanceId(InstanceId(obj.instanceId), obj.zoneId)
                    }
                val origId = handoff.realloc.old.value
                val newId = handoff.realloc.new.value
                log.debug("zone transfer: iid {} → {} category={}", origId, newId, category)
                projection.apply(handoff, objectIndex = i)
                // Resolve affectorId: the ability instance that caused this transfer.
                // For surveil (and future mechanics), the source card's ability on the
                // stack has instanceId allocated against the SA-id-keyed surrogate
                // — see [StackAbilityKey.FromAbility]. Falls back to
                // source-card-keyed when no in-window SpellCast carries the SA id.
                val affectorId =
                    if (category == TransferCategory.SbaZeroToughness) {
                        0
                    } else if (category == TransferCategory.Warp ||
                        events.any { it is GameEvent.CompanionToHand && it.cardId == forgeCardId }
                    ) {
                        origId
                    } else if (ledgerIntent?.sourceCardId != null) {
                        moveAffectorId(ledgerIntent, events, context)
                    } else if (forgeCardId != null && events.isNotEmpty()) {
                        val sourceCardId = TransferCategoryResolver.affectorSourceFromEvents(forgeCardId, events)
                        if (sourceCardId != null) {
                            val abilityForgeId =
                                events
                                    .filterIsInstance<GameEvent.SpellCast>()
                                    .firstOrNull { it.cardId == sourceCardId && it.abilityForgeId != 0 }
                                    ?.abilityForgeId
                            val surrogate =
                                if (abilityForgeId != null) {
                                    StackAbilityKey.FromAbility(abilityForgeId)
                                } else {
                                    StackAbilityKey.FromCard(sourceCardId)
                                }
                            idLookup(surrogate).value
                        } else {
                            0
                        }
                    } else {
                        0
                    }

                val landPlayed =
                    if (category == TransferCategory.PlayLand) {
                        events.filterIsInstance<GameEvent.LandPlayed>().firstOrNull { it.cardId == forgeCardId }
                    } else {
                        null
                    }
                val landPlaySeat =
                    if (category == TransferCategory.PlayLand) {
                        landPlayed?.seatId ?: obj.controllerSeatId.takeIf { it > 0 }?.let(::SeatId)
                    } else {
                        null
                    }

                // Extract mana payment info + adventure flag + alt-cost info from
                // SpellCast events.
                val spellCastEvent =
                    if (category == TransferCategory.CastSpell && forgeCardId != null) {
                        events
                            .filterIsInstance<GameEvent.SpellCast>()
                            .firstOrNull { it.cardId == forgeCardId }
                            ?: pendingSpellCastLookup(forgeCardId)
                    } else {
                        null
                    }
                val transferGrpId =
                    spellCastEvent
                        ?.spellGrpId
                        ?.takeIf { category == TransferCategory.CastSpell && it != 0 }
                        ?: obj.grpId
                if (transferGrpId != obj.grpId) {
                    patchedObjects[i] = patchedObjects[i].toBuilder().setGrpId(transferGrpId).build()
                }
                val isAdventureCast = spellCastEvent?.isAdventure == true
                val isOmenCast = spellCastEvent?.isOmen == true
                val altCostAbilityGrpId = spellCastEvent?.altCostAbilityGrpId ?: 0
                val castAbilityGrpId = spellCastEvent?.castAbilityGrpId ?: altCostAbilityGrpId
                val kickerAbilityGrpId = spellCastEvent?.kickerAbilityGrpId ?: 0
                val additionalCostGrpId = spellCastEvent?.additionalCostGrpId ?: 0
                val selectedCost = spellCastEvent?.selectedCost
                val chosenX = spellCastEvent?.chosenX ?: 0
                val transferAffectorId =
                    if (category == TransferCategory.CastSpell && spellCastEvent?.isParadigmCopyCastEvent() == true) {
                        paradigmDelayedTriggerIid(events, idLookup).takeIf { it != 0 } ?: paradigmDelayedTriggerIid(patchedObjects)
                    } else {
                        affectorId
                    }
                val openingHandAction =
                    forgeCardId?.let { id ->
                        events.filterIsInstance<GameEvent.OpeningHandAction>().firstOrNull { it.cardId == id }
                    }
                val openingHandAbilityInstanceId =
                    openingHandAction
                        ?.let { idLookup(StackAbilityKey.FromAbility(it.abilityForgeId)).value }
                        ?: 0

                transfers.add(
                    AppliedTransfer(
                        origId = origId,
                        newId = newId,
                        category = category,
                        srcZoneId = prevZone,
                        destZoneId = obj.zoneId,
                        forgeCardId = forgeCardId,
                        grpId = transferGrpId,
                        ownerSeatId = obj.ownerSeatId,
                        affectorId = openingHandAbilityInstanceId.takeIf { it != 0 } ?: transferAffectorId,
                        colorOrdinals = landPlayed?.colorOrdinals.orEmpty(),
                        isMdfcLandPlay = landPlayed?.isMdfc == true,
                        landPlaySeat = landPlaySeat,
                        isAdventureCast = isAdventureCast,
                        isOmenCast = isOmenCast,
                        altCostAbilityGrpId = altCostAbilityGrpId,
                        castAbilityGrpId = castAbilityGrpId,
                        kickerAbilityGrpId = kickerAbilityGrpId,
                        additionalCostGrpId = additionalCostGrpId,
                        selectedCost = selectedCost,
                        chosenX = chosenX,
                        openingHandAbilityInstanceId = openingHandAbilityInstanceId,
                        openingHandAbilityGrpId = openingHandAction?.abilityGrpId ?: 0,
                        openingHandSeatId = openingHandAction?.seatId?.value ?: 0,
                        moveOrder = ledgerIntent?.move?.order,
                    ),
                )
            } else {
                projection.recordZone(obj.instanceId to obj.zoneId)
            }
        }

        // Post-pass: detect token sacrifices invisible to the main loop.
        detectDisappearedSacrifices(
            projection,
            context,
            events,
            previousZones,
            transfers,
            forgeIdLookup,
            idAllocator,
            pendingLedgerIntents,
        )

        // Post-pass: detect exile-return transforms (saga final chapter,
        // Fable of the Mirror-Breaker). Forge fires paired ChangeZone events
        // (BF→Exile, Exile→BF) during an atomic resolve. Net snapshot shows
        // the card still on BF so the main diff loop skips it, but the client
        // protocol requires the two zone-hop annotations.
        detectExileReturnRoundTrips(
            projection,
            context.zoneMoves,
            transfers,
            idAllocator,
            idLookup,
        )

        val gameObjectIds = patchedObjects.map { it.instanceId }.toSet()

        // Post-pass: detect transfers into hidden zones. Library / hidden-hand
        // cards can appear only in ZoneInfo.objectInstanceIds, with no
        // GameObjectInfo for the main loop to inspect.
        detectZoneOnlyTransfers(
            projection,
            events,
            ledgerIntents,
            pendingLedgerIntents,
            previousZones,
            gameObjectIds,
            transfers,
            snapshotFallbacks,
            forgeIdLookup,
            idAllocator,
            grpIdResolver,
            pendingSpellResolutionLookup,
            context,
        )
        transfers.addAll(projectSameLibraryReturns(projection, ledgerIntents, randomized, events, context))

        // Post-pass: detect triggered ability lifecycle on the stack.
        val mainLoopIds = transfers.map { it.origId }.toSet()
        val appearances =
            detectStackAbilityAppearances(
                patchedObjects,
                previousZones,
                mainLoopIds,
                keyLookup,
                idLookup,
                events,
                forgeCardKnown,
                context.stackAbilityLookup,
                paradigmSourceIidLookup,
                context.sourceZoneLookup,
                transfers,
            )
        val (disappearances, disappearedRetiredIds) =
            detectStackAbilityDisappearances(
                events,
                previousZones,
                gameObjectIds,
                mainLoopIds,
                keyLookup,
                idLookup,
                grpIdResolver,
                forgeCardKnown,
                context.stackAbilityLookup,
            )
        // Retire disappeared ability instanceIds to Limbo so annotation
        // references (affectedIds) remain resolvable by the validating sink.
        for (id in disappearedRetiredIds) {
            projection.retire(id)
        }

        detectEventOnlyParadigmCopyCasts(patchedObjects, previousZones, events, forgeIdLookup, idLookup).forEach { transfer ->
            // A copy published in exile before its cast already moved through the ordinary handoff.
            if (stampParadigmCopyCast(transfers, transfer.forgeCardId, transfer.affectorId) == null) {
                transfers.add(transfer)
                projection.recordZone(transfer.newId to transfer.destZoneId)
            }
        }
        detectCollapsedParadigmCopyTransfers(
            projection = projection,
            events = events,
            previousZones = previousZones,
            transfers = transfers,
            idAllocator = idAllocator,
            idLookup = idLookup,
            grpIdResolver = grpIdResolver,
        )

        // Record zones for instanceIds that appear only in zone objectInstanceIds
        // but not in gameObjects (e.g. library cards — hidden, no GameObjectInfo).
        val recordedZones = projection.lifecycle().zoneAssignments.toMutableSet()
        for (zone in patchedZones) {
            for (iid in zone.objectInstanceIdsList) {
                val zonePair = iid to zone.zoneId
                if (iid !in gameObjectIds && recordedZones.add(zonePair)) {
                    projection.recordZone(zonePair)
                }
            }
        }

        // Transfers of one frame follow Forge's move order, such as a discard before the draw it pays for.
        val moveOrdered = inMoveOrder(transfers)
        val orderedTransfers =
            if (chains.isEmpty()) {
                moveOrdered
            } else {
                withChainAffectors(moveOrdered, chainIntents, events, context)
            }
        val projectedTransfers =
            if (randomized.isEmpty()) {
                orderedTransfers
            } else {
                val retired = orderedTransfers.filter { it.moveOrder in randomized }.mapTo(mutableSetOf()) { it.origId }
                projection.unpairRetirements(retired)
                orderedTransfers.map { if (it.origId in retired) it.copy(randomizedReturn = true) else it }
            }
        return TransferResult(
            projectedTransfers,
            patchedObjects,
            patchedZones,
            projection.lifecycle(),
            stackAbilityAppearances = appearances,
            stackAbilityDisappearances = disappearances,
            snapshotFallbacks = snapshotFallbacks,
            transientTransferObjectIds = chains.mapTo(mutableSetOf()) { it.first().first.newId },
        )
    }

    /** Preserve a complete two-hop path through an observed public face. */
    @Suppress("ElseCaseInsteadOfExhaustiveWhen") // Only damage events can identify a departed source.
    private fun publicTransferChains(
        projection: ZoneHandoffProjection,
        context: ZoneTransferContext,
        intents: List<ZoneMoveIntent>,
        events: List<GameEvent>,
    ): List<List<Pair<AppliedTransfer, ZoneMoveIntent>>> {
        val candidates = intents.groupBy { it.move.cardId }.values.filter { it.size == 2 && it.first().move.publicFace != null }
        if (candidates.isEmpty()) return emptyList()
        val departingDamageSources =
            events
                .mapNotNull { event ->
                    when (event) {
                        is GameEvent.DamageDealtToCard -> event.sourceCardId to event.precedingZoneMoves
                        is GameEvent.DamageDealtToPlayer -> event.sourceCardId to event.precedingZoneMoves
                        else -> null
                    }
                }.groupBy({ it.first }, { it.second })
        val objectIndices = projection.objects.withIndex().associate { (index, obj) -> obj.instanceId to index }
        val destinations =
            projection.zones
                .filter { it.zoneId != ZoneIds.LIMBO }
                .flatMap { zone ->
                    zone.objectInstanceIdsList.mapNotNull { iid ->
                        (context.keyLookup(InstanceId(iid)) as? ForgeCardId)?.let {
                            it to
                                (iid to zone.zoneId)
                        }
                    }
                }.toMap()
        return candidates.mapNotNull { (first, second) ->
            val cardId = first.move.cardId
            val (iid, destination) = destinations[cardId] ?: return@mapNotNull null
            val source = context.previousZones[iid] ?: return@mapNotNull null
            val middle = first.move.to.protocolZone(first.move.toSeat) ?: return@mapNotNull null
            val face = first.move.publicFace ?: return@mapNotNull null
            // A delayed hit from a departed source needs last known information outside this staged lifetime.
            val damageAfterDeparture = departingDamageSources[cardId].orEmpty().any { it == null || it > second.move.order }
            if (middle == ZoneIds.BATTLEFIELD && damageAfterDeparture) return@mapNotNull null
            if (source == middle || middle == destination) return@mapNotNull null
            val exactPath =
                first.move.order < second.move.order &&
                    first.move.from.protocolZone(first.move.fromSeat) == source &&
                    second.move.from.protocolZone(second.move.fromSeat) == middle &&
                    second.move.to.protocolZone(second.move.toSeat) == destination
            // Stack casts and resolutions have dedicated projection paths.
            if (!exactPath || ZoneIds.STACK in listOf(source, middle, destination)) return@mapNotNull null

            val index = objectIndices[iid]
            if (index != null && projection.objects[index].zoneId != destination) return@mapNotNull null
            val landPlayed = events.filterIsInstance<GameEvent.LandPlayed>().firstOrNull { it.cardId == cardId }
            val handoffs = listOf(middle, destination).map { ZoneHandoff.fromRealloc(context.idAllocator(cardId), it) }
            projection.applyChain(handoffs, objectIndex = index)
            projection.objects.add(
                intermediateObject(
                    handoffs
                        .first()
                        .realloc.new.value,
                    face,
                ),
            )
            listOf(first, second).zip(handoffs).map { (intent, handoff) ->
                val play = landPlayed.takeIf { intent.category == TransferCategory.PlayLand }
                AppliedTransfer(
                    origId = handoff.realloc.old.value,
                    newId = handoff.realloc.new.value,
                    category = intent.category,
                    srcZoneId = if (intent == first) source else middle,
                    destZoneId = handoff.zoneAssignment.second,
                    forgeCardId = cardId,
                    grpId = face.grpId.value,
                    ownerSeatId = face.ownerSeat.value,
                    colorOrdinals = play?.colorOrdinals.orEmpty(),
                    isMdfcLandPlay = play?.isMdfc == true,
                    landPlaySeat = play?.seatId,
                    moveOrder = intent.move.order,
                ) to intent
            }
        }
    }

    /**
     * The move into the library of a card that a shuffle hid and a later draw took out again. The draw
     * itself starts from the shuffle's new ID and is found like any other.
     * protocol: Shuffle.redraw
     */
    private fun redrawnArrivals(
        projection: ZoneHandoffProjection,
        context: ZoneTransferContext,
        intents: List<ZoneMoveIntent>,
    ): List<List<Pair<AppliedTransfer, ZoneMoveIntent>>> =
        context.redrawnArrivals.mapNotNull { (move, realloc) ->
            val source = context.previousZones[realloc.old.value]?.let(::logicalZone) ?: return@mapNotNull null
            val library = move.to.protocolZone(move.toSeat) ?: return@mapNotNull null
            val intent = intents.firstOrNull { it.move.order == move.order } ?: return@mapNotNull null
            projection.retire(realloc.old.value)
            val transfer =
                AppliedTransfer(
                    origId = realloc.old.value,
                    newId = realloc.new.value,
                    category = intent.category,
                    srcZoneId = source,
                    destZoneId = library,
                    forgeCardId = move.cardId,
                    grpId = context.grpIdResolver(move.cardId).value,
                    ownerSeatId = move.toSeat?.value ?: 0,
                    moveOrder = move.order,
                )
            listOf(transfer to intent)
        }

    private fun intermediateObject(
        iid: Int,
        face: ZoneMovePublicFace,
    ): GameObjectInfo =
        GameObjectInfo
            .newBuilder()
            .setInstanceId(iid)
            .setType(GameObjectType.Card)
            .setZoneId(ZoneIds.LIMBO)
            .setGrpId(face.grpId.value)
            .setOverlayGrpId(face.grpId.value)
            .setOwnerSeatId(face.ownerSeat.value)
            .setControllerSeatId(face.controllerSeat.value)
            .setVisibility(Visibility.Public)
            .build()

    /** Sorts the transfers that carry a Forge move order among their own slots; the rest keep their place. */
    private fun inMoveOrder(transfers: List<AppliedTransfer>): List<AppliedTransfer> {
        val ordered = transfers.filter { it.moveOrder != null }.sortedBy { it.moveOrder }.iterator()
        return transfers.map { if (it.moveOrder != null) ordered.next() else it }
    }

    private fun withChainAffectors(
        transfers: List<AppliedTransfer>,
        chainIntents: Map<Int, ZoneMoveIntent>,
        events: List<GameEvent>,
        context: ZoneTransferContext,
    ): List<AppliedTransfer> {
        val castIids =
            transfers
                .filter { it.category == TransferCategory.CastSpell }
                .mapNotNull { t ->
                    t.forgeCardId?.let { it to t.newId }
                }.toMap()
        return transfers.map { transfer ->
            val intent = chainIntents[transfer.newId] ?: return@map transfer
            transfer.copy(affectorId = moveAffectorId(intent, events, context, castIids))
        }
    }

    private fun Zone.protocolZone(seat: SeatId?): Int? =
        when (this) {
            Zone.Hand -> seat?.let(ZoneIds::handOf)
            Zone.Library -> seat?.let(ZoneIds::libraryOf)
            Zone.Graveyard -> seat?.let(ZoneIds::graveyardOf)
            Zone.Battlefield -> ZoneIds.BATTLEFIELD
            Zone.Exile -> ZoneIds.EXILE
            Zone.Stack -> ZoneIds.STACK
            Zone.Command -> ZoneIds.COMMAND
            Zone.Sideboard -> seat?.let(ZoneIds::sideboardOf)
            Zone.Other -> null
        }

    private fun moveAffectorId(
        ledgerIntent: ZoneMoveIntent,
        events: List<GameEvent>,
        context: ZoneTransferContext,
        castIids: Map<ForgeCardId, Int> = emptyMap(),
    ): Int {
        if (ledgerIntent.category == TransferCategory.SbaZeroToughness) return 0
        val sourceCardId = ledgerIntent.sourceCardId ?: return 0
        val intentAbilityIds =
            setOf(
                ledgerIntent.sourceAbilityForgeId,
                ledgerIntent.rootAbilityForgeId,
                ledgerIntent.stackAbilityForgeId,
            ) - 0
        val lifecycleAbilities =
            events.mapNotNull { event ->
                when (event) {
                    is GameEvent.SpellCast ->
                        event
                            .takeIf {
                                event.cardId == sourceCardId && (event.isAbility || event.isTrigger)
                            }?.let {
                                Triple(it.abilityForgeId, it.rootAbilityForgeId, it.stackAbilityForgeId)
                            }

                    is GameEvent.SpellResolved ->
                        event
                            .takeIf {
                                event.cardId == sourceCardId && (event.isAbility || event.isTrigger)
                            }?.let {
                                Triple(it.abilityForgeId, it.rootAbilityForgeId, it.stackAbilityForgeId)
                            }

                    else -> null
                }
            }
        val stackAbilityForgeId =
            lifecycleAbilities
                .firstOrNull { (abilityId, rootId, stackId) ->
                    intentAbilityIds.any { it == abilityId || it == rootId || it == stackId }
                }?.first
        // A resolving ability with no lifecycle event in this frame is still on the stack in the
        // viewer's previous frame: name that instance, not the source card.
        // protocol: Discover.reveal-affector
        val onStackAbilityIid =
            if (stackAbilityForgeId == null) {
                context.previousZones.entries
                    .firstOrNull { (iid, zone) ->
                        zone == ZoneIds.STACK &&
                            context.keyLookup(InstanceId(iid)).let { key ->
                                key is StackAbilityKey.FromAbility && key.forgeAbilityId in intentAbilityIds
                            }
                    }?.key
            } else {
                null
            }
        if (onStackAbilityIid != null) return onStackAbilityIid
        val sourceIdentity =
            if (stackAbilityForgeId != null) {
                StackAbilityKey.FromAbility(stackAbilityForgeId)
            } else {
                sourceCardId
            }
        return if (sourceIdentity == sourceCardId) {
            context.previousZones.entries
                .firstOrNull { (iid, zone) ->
                    zone == ZoneIds.STACK &&
                        context.keyLookup(InstanceId(iid)) == sourceCardId
                }?.key
                ?: castIids[sourceCardId]
                ?: context.idLookup(sourceIdentity).value
        } else {
            context.idLookup(sourceIdentity).value
        }
    }

    /**
     * Gives an already detected cast of a Paradigm copy (its own Exile to Stack handoff, or a
     * `CastSpell`) the Paradigm cast details, with the delayed trigger as affector when one is known.
     * Returns the stamped transfer, or null when the copy has none yet.
     */
    private fun stampParadigmCopyCast(
        transfers: MutableList<AppliedTransfer>,
        cardId: ForgeCardId?,
        affectorId: Int,
    ): AppliedTransfer? {
        if (cardId == null) return null
        val index =
            transfers.indexOfFirst {
                it.forgeCardId == cardId &&
                    (it.category == TransferCategory.CastSpell || (it.srcZoneId == ZoneIds.EXILE && it.destZoneId == ZoneIds.STACK))
            }
        if (index < 0) return null
        val existing = transfers[index]
        return existing
            .copy(
                category = TransferCategory.CastSpell,
                affectorId = affectorId.takeIf { it != 0 } ?: existing.affectorId,
                altCostAbilityGrpId = 149,
                castAbilityGrpId = KeywordAbilityIds.PARADIGM_DELAYED_TRIGGER,
            ).also { transfers[index] = it }
    }

    private fun detectEventOnlyParadigmCopyCasts(
        objects: List<GameObjectInfo>,
        previousZones: Map<Int, Int>,
        events: List<GameEvent>,
        forgeIdLookup: (InstanceId) -> ForgeCardId?,
        idLookup: (ProjectionKey) -> InstanceId,
    ): List<AppliedTransfer> {
        val affectorId = paradigmDelayedTriggerIid(events, idLookup).takeIf { it != 0 } ?: paradigmDelayedTriggerIid(objects)
        val copyCastIds =
            events
                .filterIsInstance<GameEvent.SpellCast>()
                .filter {
                    !it.isAbility &&
                        !it.isTrigger &&
                        it.altCostAbilityGrpId == 149 &&
                        it.castAbilityGrpId == KeywordAbilityIds.PARADIGM_DELAYED_TRIGGER
                }.map { it.cardId }
                .toSet()
        val copyCastsWithStackIids =
            events
                .filterIsInstance<GameEvent.SpellCast>()
                .filter { it.isParadigmCopyCastEvent() && it.stackInstanceId != 0 }
                .map { it.cardId }
                .toSet()
        return objects.mapNotNull { obj ->
            if (obj.zoneId != ZoneIds.STACK) return@mapNotNull null
            if (previousZones.containsKey(obj.instanceId)) return@mapNotNull null
            val forgeCardId = forgeIdLookup(InstanceId(obj.instanceId)) ?: return@mapNotNull null
            if (forgeCardId in copyCastsWithStackIids) return@mapNotNull null
            val isParadigmStackCopy = obj.isCopy && obj.hasParadigmAbility()
            if (forgeCardId !in copyCastIds && !isParadigmStackCopy) return@mapNotNull null
            AppliedTransfer(
                origId = obj.instanceId,
                newId = obj.instanceId,
                category = TransferCategory.CastSpell,
                srcZoneId = ZoneIds.EXILE,
                destZoneId = ZoneIds.STACK,
                forgeCardId = forgeCardId,
                grpId = obj.grpId,
                ownerSeatId = obj.ownerSeatId,
                affectorId = affectorId,
                altCostAbilityGrpId = 149,
                castAbilityGrpId = KeywordAbilityIds.PARADIGM_DELAYED_TRIGGER,
            )
        }
    }

    @Suppress("LongParameterList")
    private fun detectCollapsedParadigmCopyTransfers(
        projection: ZoneHandoffProjection,
        events: List<GameEvent>,
        previousZones: Map<Int, Int>,
        transfers: MutableList<AppliedTransfer>,
        idAllocator: (ForgeCardId) -> InstanceIdRegistry.IdReallocation,
        idLookup: (ProjectionKey) -> InstanceId,
        grpIdResolver: (ForgeCardId) -> GrpId,
    ) {
        val patchedObjects = projection.objects
        val affectorId = paradigmDelayedTriggerIid(events, idLookup).takeIf { it != 0 } ?: paradigmDelayedTriggerIid(patchedObjects)
        val resolvedCopyIds =
            events
                .filterIsInstance<GameEvent.SpellResolved>()
                .filter { it.isParadigmCopy && !it.hasFizzled && it.stackInstanceId != 0 }
                .associateBy { it.cardId }
        val stackIdsByCard = mutableMapOf<ForgeCardId, Int>()
        for (cast in events.filterIsInstance<GameEvent.SpellCast>().filter { it.isParadigmCopyCastEvent() }) {
            val currentId = cast.stackInstanceId
            if (currentId == 0) continue
            if (previousZones[currentId] == ZoneIds.STACK) continue
            stampParadigmCopyCast(transfers, cast.cardId, affectorId)?.let {
                stackIdsByCard[cast.cardId] = it.newId
                continue
            }
            val handoff = ZoneHandoff.fromRealloc(paradigmCopyStackRealloc(cast.cardId, currentId, idAllocator), ZoneIds.STACK)
            val exileId = handoff.realloc.old.value
            val stackId = handoff.realloc.new.value
            stackIdsByCard[cast.cardId] = stackId
            projection.retire(exileId)

            patchedObjects.indexOfFirst { it.instanceId == currentId }.takeIf { it >= 0 }?.let { index ->
                patchedObjects[index] = patchedObjects[index].toBuilder().setInstanceId(stackId).build()
            }
            projection.replaceInZone(ZoneIds.STACK, currentId, stackId)
            transfers.add(
                AppliedTransfer(
                    origId = exileId,
                    newId = stackId,
                    category = TransferCategory.CastSpell,
                    srcZoneId = ZoneIds.EXILE,
                    destZoneId = ZoneIds.STACK,
                    forgeCardId = cast.cardId,
                    grpId = grpIdResolver(cast.cardId).value,
                    ownerSeatId = cast.seatId.value,
                    affectorId = affectorId,
                    altCostAbilityGrpId = 149,
                    castAbilityGrpId = KeywordAbilityIds.PARADIGM_DELAYED_TRIGGER,
                ),
            )
            if (cast.cardId !in resolvedCopyIds) projection.recordZone(stackId to ZoneIds.STACK)
        }

        for (resolved in resolvedCopyIds.values) {
            val castStackId = stackIdsByCard[resolved.cardId] ?: resolved.stackInstanceId
            if (transfers.any { it.origId == castStackId && it.srcZoneId == ZoneIds.STACK && it.destZoneId == ZoneIds.EXILE }) {
                continue
            }
            val handoff = ZoneHandoff.fromRealloc(idAllocator(resolved.cardId), ZoneIds.EXILE)
            // The cast event's stack id predates the cast handoff's rename; the registry holds the live one.
            val stackId =
                handoff.realloc.old.value
                    .takeIf { it != handoff.realloc.new.value } ?: castStackId
            val exileId = handoff.realloc.new.value
            transfers.add(
                AppliedTransfer(
                    origId = stackId,
                    newId = exileId,
                    category = TransferCategory.Exile,
                    srcZoneId = ZoneIds.STACK,
                    destZoneId = ZoneIds.EXILE,
                    forgeCardId = resolved.cardId,
                    grpId = grpIdResolver(resolved.cardId).value,
                    ownerSeatId = 0,
                ),
            )
            projection.retire(stackId)

            projection.appendToZone(ZoneIds.EXILE, exileId)
            projection.recordZone(exileId to ZoneIds.EXILE)
        }
    }

    private fun GameEvent.SpellCast.isParadigmCopyCastEvent(): Boolean =
        !isAbility &&
            !isTrigger &&
            altCostAbilityGrpId == 149 &&
            castAbilityGrpId == KeywordAbilityIds.PARADIGM_DELAYED_TRIGGER

    private fun paradigmCopyStackRealloc(
        cardId: ForgeCardId,
        currentStackId: Int,
        idAllocator: (ForgeCardId) -> InstanceIdRegistry.IdReallocation,
    ): InstanceIdRegistry.IdReallocation {
        val first = idAllocator(cardId)
        if (first.old.value != first.new.value || first.new.value != currentStackId) return first

        val second = idAllocator(cardId)
        return InstanceIdRegistry.IdReallocation(InstanceId(currentStackId), second.new)
    }

    private fun paradigmCopyCardIdFor(
        instanceId: Int,
        events: List<GameEvent>,
    ): ForgeCardId? =
        events
            .filterIsInstance<GameEvent.SpellCast>()
            .firstOrNull { it.stackInstanceId == instanceId && it.isParadigmCopyCastEvent() }
            ?.cardId

    private fun paradigmDelayedTriggerIid(
        events: List<GameEvent>,
        idLookup: (ProjectionKey) -> InstanceId,
    ): Int {
        val abilityForgeId =
            events
                .filterIsInstance<GameEvent.SpellCast>()
                .firstOrNull { it.isTrigger && it.abilityGrpId == KeywordAbilityIds.PARADIGM_DELAYED_TRIGGER }
                ?.abilityForgeId
                ?: events
                    .filterIsInstance<GameEvent.SpellResolved>()
                    .firstOrNull { it.isTrigger && it.abilityGrpId == KeywordAbilityIds.PARADIGM_DELAYED_TRIGGER }
                    ?.abilityForgeId
        return abilityForgeId
            ?.takeIf { it != 0 }
            ?.let { idLookup(StackAbilityKey.FromAbility(it)).value }
            ?: 0
    }

    private fun paradigmDelayedTriggerIid(objects: List<GameObjectInfo>): Int =
        objects
            .firstOrNull {
                it.zoneId == ZoneIds.STACK &&
                    it.type == GameObjectType.Ability &&
                    it.grpId == KeywordAbilityIds.PARADIGM_DELAYED_TRIGGER
            }?.instanceId ?: 0

    /** Infer category for a zone transfer annotation from zone IDs. */
    @Suppress("CyclomaticComplexMethod", "UnusedParameter")
    fun inferCategory(
        obj: GameObjectInfo,
        srcZone: Int,
        destZone: Int,
    ): TransferCategory =
        when {
            srcZone != ZoneIds.STACK && (destZone in ZoneIds.libraries) -> TransferCategory.Put
            srcZone in ZoneIds.hands ->
                when (destZone) {
                    ZoneIds.STACK -> TransferCategory.CastSpell
                    ZoneIds.BATTLEFIELD -> TransferCategory.PlayLand
                    else -> TransferCategory.ZoneTransfer
                }
            srcZone == ZoneIds.STACK && destZone == ZoneIds.BATTLEFIELD -> TransferCategory.Resolve
            srcZone == ZoneIds.BATTLEFIELD ->
                when (destZone) {
                    in ZoneIds.graveyards -> TransferCategory.Destroy
                    ZoneIds.EXILE -> TransferCategory.Exile
                    else -> TransferCategory.ZoneTransfer
                }
            srcZone in ZoneIds.libraries ->
                when (destZone) {
                    ZoneIds.BATTLEFIELD -> TransferCategory.Put
                    else -> TransferCategory.ZoneTransfer
                }
            srcZone in ZoneIds.sideboards ->
                when (destZone) {
                    in ZoneIds.hands -> TransferCategory.Put
                    else -> TransferCategory.ZoneTransfer
                }
            srcZone in ZoneIds.graveyards ->
                when (destZone) {
                    in ZoneIds.hands, ZoneIds.BATTLEFIELD -> TransferCategory.Return
                    ZoneIds.EXILE -> TransferCategory.Exile
                    else -> TransferCategory.ZoneTransfer
                }
            srcZone == ZoneIds.EXILE ->
                when (destZone) {
                    in ZoneIds.hands, ZoneIds.BATTLEFIELD -> TransferCategory.Return
                    ZoneIds.STACK -> TransferCategory.CastSpell
                    else -> TransferCategory.ZoneTransfer
                }
            else -> TransferCategory.ZoneTransfer
        }

    private fun categoryForTransfer(
        obj: GameObjectInfo,
        srcZone: Int,
        destZone: Int,
        forgeCardId: ForgeCardId?,
        events: List<GameEvent>,
        ledgerIntent: ZoneMoveIntent?,
    ): TransferCategory {
        if (srcZone == ZoneIds.STACK && destZone == ZoneIds.EXILE && isParadigmStackSpell(obj, forgeCardId, events)) {
            return TransferCategory.Exile
        }
        val eventCategory = ledgerIntent?.takeIf { it.origin == TransferPlanOrigin.Event }?.category
        return eventCategory ?: fallbackCategory(forgeCardId, events, obj, srcZone, destZone)
    }

    private fun isParadigmStackSpell(
        obj: GameObjectInfo,
        forgeCardId: ForgeCardId?,
        events: List<GameEvent>,
    ): Boolean =
        obj.hasParadigmAbility() ||
            events.any { it is GameEvent.SpellResolved && it.cardId == forgeCardId && it.isParadigmCopy }

    private fun GameObjectInfo.hasParadigmAbility(): Boolean = uniqueAbilitiesList.any { it.grpId == KeywordAbilityIds.PARADIGM }

    private fun spellCastCardIdFor(
        grpId: Int,
        events: List<GameEvent>,
        grpIdResolver: (ForgeCardId) -> GrpId,
    ): ForgeCardId? =
        events
            .filterIsInstance<GameEvent.SpellCast>()
            .firstOrNull { grpIdResolver(it.cardId).value == grpId }
            ?.cardId

    private fun spellResolvedCardIdFor(
        grpId: Int,
        events: List<GameEvent>,
        grpIdResolver: (ForgeCardId) -> GrpId,
    ): ForgeCardId? =
        events
            .filterIsInstance<GameEvent.SpellResolved>()
            .firstOrNull { grpIdResolver(it.cardId).value == grpId }
            ?.cardId

    private fun fallbackCategory(
        forgeCardId: ForgeCardId?,
        events: List<GameEvent>,
        obj: GameObjectInfo,
        srcZone: Int,
        destZone: Int,
    ): TransferCategory {
        val inferred = inferCategory(obj, srcZone, destZone)
        val eventCategory = forgeCardId?.takeIf { events.isNotEmpty() }?.let { TransferCategoryResolver.categoryFromEvents(it, events) }
        return if (
            eventCategory != null &&
            eventCategory != inferred &&
            eventCategory in CAST_OR_RESOLVE &&
            inferred in CAST_OR_RESOLVE
        ) {
            inferred
        } else {
            eventCategory ?: inferred
        }
    }

    private val CAST_OR_RESOLVE = setOf(TransferCategory.CastSpell, TransferCategory.Resolve)

    private fun isCollapsedParadigmOriginal(
        obj: GameObjectInfo,
        prevZone: Int,
        forgeCardId: ForgeCardId?,
        ledgerIntents: List<ZoneMoveIntent>,
    ): Boolean {
        val handToExile = (prevZone in ZoneIds.hands) && obj.zoneId == ZoneIds.EXILE
        if (!handToExile || forgeCardId == null || !obj.hasParadigmAbility()) return false
        val cardMoves = ledgerIntents.filter { it.move.cardId == forgeCardId }
        return cardMoves.any { it.move.from == Zone.Hand && it.move.to == Zone.Stack && it.category == TransferCategory.CastSpell } &&
            cardMoves.any { it.move.from == Zone.Stack && it.move.to == Zone.Exile && it.category == TransferCategory.Exile }
    }

    @Suppress("LongParameterList")
    private fun addCollapsedParadigmOriginalTransfers(
        projection: ZoneHandoffProjection,
        obj: GameObjectInfo,
        objectIndex: Int,
        prevZone: Int,
        forgeCardId: ForgeCardId,
        transfers: MutableList<AppliedTransfer>,
        idAllocator: (ForgeCardId) -> InstanceIdRegistry.IdReallocation,
    ) {
        val stackHandoff = ZoneHandoff.fromRealloc(idAllocator(forgeCardId), ZoneIds.STACK)
        val exileHandoff = ZoneHandoff.fromRealloc(idAllocator(forgeCardId), ZoneIds.EXILE)
        val handId = stackHandoff.realloc.old.value
        val stackId = stackHandoff.realloc.new.value
        val exileId = exileHandoff.realloc.new.value

        projection.applyChain(listOf(stackHandoff, exileHandoff), projectedInstanceId = obj.instanceId, objectIndex = objectIndex)

        transfers.add(
            AppliedTransfer(
                origId = handId,
                newId = stackId,
                category = TransferCategory.CastSpell,
                srcZoneId = prevZone,
                destZoneId = ZoneIds.STACK,
                forgeCardId = forgeCardId,
                grpId = obj.grpId,
                ownerSeatId = obj.ownerSeatId,
            ),
        )
        transfers.add(
            AppliedTransfer(
                origId = stackId,
                newId = exileId,
                category = TransferCategory.Exile,
                srcZoneId = ZoneIds.STACK,
                destZoneId = ZoneIds.EXILE,
                forgeCardId = forgeCardId,
                grpId = obj.grpId,
                ownerSeatId = obj.ownerSeatId,
            ),
        )
    }

    /** Rekey a randomized return even when its exile lifetime was never published. */
    private fun projectSameLibraryReturns(
        projection: ZoneHandoffProjection,
        intents: List<ZoneMoveIntent>,
        randomized: Set<Int>,
        events: List<GameEvent>,
        context: ZoneTransferContext,
    ): List<AppliedTransfer> {
        if (randomized.isEmpty()) return emptyList()
        val lastMoves = intents.associateBy { it.move.cardId }
        return buildList {
            for (zone in projection.zones.filter { it.zoneId in ZoneIds.libraries }) {
                for (iid in zone.objectInstanceIdsList) {
                    if (context.previousZones[iid] != zone.zoneId) continue
                    val card = context.keyLookup(InstanceId(iid)) as? ForgeCardId ?: continue
                    val intent = lastMoves[card] ?: continue
                    if (intent.move.order !in randomized || intent.move.toSeat?.value != zone.ownerSeatId) continue
                    val handoff = ZoneHandoff.fromRealloc(context.idAllocator(card), zone.zoneId)
                    projection.apply(handoff, objectIndex = visibleReturnObjectIndex(projection, iid))
                    add(
                        AppliedTransfer(
                            origId = iid,
                            newId = handoff.realloc.new.value,
                            category = intent.category,
                            srcZoneId = ZoneIds.EXILE,
                            destZoneId = zone.zoneId,
                            forgeCardId = card,
                            grpId = context.grpIdResolver(card).value,
                            ownerSeatId = zone.ownerSeatId,
                            affectorId = moveAffectorId(intent, events, context),
                            moveOrder = intent.move.order,
                        ),
                    )
                }
            }
        }
    }

    private fun visibleReturnObjectIndex(
        projection: ZoneHandoffProjection,
        iid: Int,
    ): Int? {
        val index = projection.objects.indexOfFirst { it.instanceId == iid }
        if (index < 0) return null
        if (projection.objects[index].visibility != Visibility.Hidden) return index
        // A withdrawn-look placeholder would mark the card's new hidden slot.
        projection.objects.removeAt(index)
        return null
    }

    @Suppress("LongMethod", "LongParameterList")
    private fun detectZoneOnlyTransfers(
        projection: ZoneHandoffProjection,
        events: List<GameEvent>,
        ledgerIntents: List<ZoneMoveIntent>,
        pendingLedgerIntents: MutableList<ZoneMoveIntent>,
        previousZones: Map<Int, Int>,
        gameObjectIds: Set<Int>,
        transfers: MutableList<AppliedTransfer>,
        snapshotFallbacks: MutableList<SnapshotTransferFallback>,
        forgeIdLookup: (InstanceId) -> ForgeCardId?,
        idAllocator: (ForgeCardId) -> InstanceIdRegistry.IdReallocation,
        grpIdResolver: (ForgeCardId) -> GrpId,
        pendingSpellResolutionLookup: (ForgeCardId) -> GameEvent.SpellResolved?,
        context: ZoneTransferContext,
    ) {
        val patchedZones = projection.zones
        val currentZoneById =
            patchedZones
                .asSequence()
                .flatMap { zone -> zone.objectInstanceIdsList.asSequence().map { iid -> iid to zone.zoneId } }
                .toMap()
        for ((iid, destZone) in currentZoneById) {
            if (!isZoneOnlyTransferCandidate(iid, destZone, gameObjectIds, transfers)) continue
            val prevZone = previousZones[iid] ?: continue
            if (prevZone == destZone) continue

            val forgeCardId = forgeIdLookup(InstanceId(iid)) ?: continue
            val ownerSeatId = ownerSeatIdForZone(destZone) ?: ownerSeatIdForZone(prevZone) ?: 0
            if (isCollapsedCastResolveToLibrary(ledgerIntents, forgeCardId, prevZone, destZone)) {
                // The final hidden snapshot collapses Hand->Stack->Library.
                // Ordered Forge moves remain authoritative for both legs.
                val castHandoff = ZoneHandoff.fromRealloc(idAllocator(forgeCardId), ZoneIds.STACK)
                val resolveHandoff = ZoneHandoff.fromRealloc(idAllocator(forgeCardId), destZone)
                val handId = castHandoff.realloc.old.value
                val stackId = castHandoff.realloc.new.value
                val libraryId = resolveHandoff.realloc.new.value
                val pendingResolution = pendingSpellResolutionLookup(forgeCardId)
                val grpId = pendingResolution?.spellGrpId?.takeIf { it != 0 } ?: grpIdResolver(forgeCardId).value

                projection.applyChain(listOf(castHandoff, resolveHandoff), projectedInstanceId = iid)

                transfers.add(
                    AppliedTransfer(
                        origId = handId,
                        newId = stackId,
                        category = TransferCategory.CastSpell,
                        srcZoneId = prevZone,
                        destZoneId = ZoneIds.STACK,
                        forgeCardId = forgeCardId,
                        grpId = grpId,
                        ownerSeatId = ownerSeatId,
                    ),
                )
                transfers.add(
                    AppliedTransfer(
                        origId = stackId,
                        newId = libraryId,
                        category = TransferCategory.Resolve,
                        srcZoneId = ZoneIds.STACK,
                        destZoneId = destZone,
                        forgeCardId = forgeCardId,
                        grpId = grpId,
                        ownerSeatId = ownerSeatId,
                    ),
                )
                log.debug(
                    "zone-only cast-resolve transfer: iid {} -> stack {} -> library {}",
                    handId,
                    stackId,
                    libraryId,
                )
                continue
            }
            val ledgerIntent = pendingLedgerIntents.removeFirstOrNull { it.matches(forgeCardId, prevZone, destZone) }
            val pendingResolution =
                pendingSpellResolutionLookup(forgeCardId)
                    ?.takeIf { prevZone == ZoneIds.STACK }
            val category = zoneOnlyTransferCategory(prevZone, destZone, forgeCardId, events, ledgerIntent, pendingResolution)
            if (ledgerIntent?.origin != TransferPlanOrigin.Event) {
                snapshotFallbacks.add(SnapshotTransferFallback(forgeCardId, prevZone, destZone))
                log.debug("snapshot transfer fallback card={} {}->{}", forgeCardId, prevZone, destZone)
            }
            val spellCastEvent =
                if (category == TransferCategory.CastSpell) {
                    events
                        .filterIsInstance<GameEvent.SpellCast>()
                        .firstOrNull { it.cardId == forgeCardId }
                } else {
                    null
                }
            val handoff =
                if (!keepsSameInstanceId(category, destZone)) {
                    ZoneHandoff.fromRealloc(idAllocator(forgeCardId), destZone)
                } else {
                    ZoneHandoff.keepingSameInstanceId(InstanceId(iid), destZone)
                }
            val origId = handoff.realloc.old.value
            val newId = handoff.realloc.new.value

            projection.apply(handoff)
            // protocol: Discover.residue
            val affectorId = ledgerIntent?.takeIf { it.sourceCardId != null }?.let { moveAffectorId(it, events, context) } ?: 0
            transfers.add(
                AppliedTransfer(
                    origId = origId,
                    moveOrder = ledgerIntent?.move?.order,
                    newId = newId,
                    affectorId = affectorId,
                    category = category,
                    srcZoneId = prevZone,
                    destZoneId = destZone,
                    forgeCardId = forgeCardId,
                    grpId = pendingResolution?.spellGrpId?.takeIf { it != 0 } ?: grpIdResolver(forgeCardId).value,
                    ownerSeatId = ownerSeatId,
                    isAdventureCast = spellCastEvent?.isAdventure == true,
                    altCostAbilityGrpId = spellCastEvent?.altCostAbilityGrpId ?: 0,
                    kickerAbilityGrpId = spellCastEvent?.kickerAbilityGrpId ?: 0,
                    additionalCostGrpId = spellCastEvent?.additionalCostGrpId ?: 0,
                    selectedCost = spellCastEvent?.selectedCost,
                    chosenX = spellCastEvent?.chosenX ?: 0,
                ),
            )
            log.debug("zone-only transfer: iid {} -> {} category={}", origId, newId, category)
        }
    }

    private fun isZoneOnlyTransferCandidate(
        iid: Int,
        destZone: Int,
        gameObjectIds: Set<Int>,
        transfers: List<AppliedTransfer>,
    ): Boolean = iid !in gameObjectIds && destZone != ZoneIds.LIMBO && transfers.none { it.origId == iid || it.newId == iid }

    private fun keepsSameInstanceId(
        category: TransferCategory,
        destinationZoneId: Int,
    ): Boolean = category == TransferCategory.Resolve && destinationZoneId == ZoneIds.BATTLEFIELD

    private fun isCollapsedCastResolveToLibrary(
        ledgerIntents: List<ZoneMoveIntent>,
        forgeCardId: ForgeCardId,
        prevZone: Int,
        destZone: Int,
    ): Boolean {
        val handToLibrary =
            (prevZone in ZoneIds.hands) &&
                (destZone in ZoneIds.libraries)
        if (!handToLibrary) return false
        val cardMoves = ledgerIntents.filter { it.move.cardId == forgeCardId }
        return cardMoves.any { it.move.from == Zone.Hand && it.move.to == Zone.Stack && it.category == TransferCategory.CastSpell } &&
            cardMoves.any { it.move.from == Zone.Stack && it.move.to == Zone.Library && it.category == TransferCategory.Resolve }
    }

    private fun zoneOnlyTransferCategory(
        prevZone: Int,
        destZone: Int,
        forgeCardId: ForgeCardId,
        events: List<GameEvent>,
        ledgerIntent: ZoneMoveIntent?,
        pendingResolution: GameEvent.SpellResolved?,
    ): TransferCategory =
        when {
            pendingResolution?.hasFizzled == true -> TransferCategory.Countered
            pendingResolution != null -> TransferCategory.Resolve
            else ->
                categoryForTransfer(
                    GameObjectInfo.getDefaultInstance(),
                    prevZone,
                    destZone,
                    forgeCardId,
                    events,
                    ledgerIntent,
                )
        }

    private fun ownerSeatIdForZone(zoneId: Int): Int? = ZoneIds.ownerOf(zoneId)

    private inline fun <T> MutableList<T>.removeFirstOrNull(predicate: (T) -> Boolean): T? {
        val index = indexOfFirst(predicate)
        return if (index == -1) null else removeAt(index)
    }

    /** A runtime ability number can identify an event, while a source key identifies a card. */
    private fun resolveStackAbilitySourceCard(
        key: StackAbilityKey,
        events: List<GameEvent>,
        eventFilter: (GameEvent) -> Boolean,
        forgeCardKnown: (ForgeCardId) -> Boolean,
    ): ForgeCardId? =
        when (key) {
            is StackAbilityKey.FromCard -> key.source.takeIf(forgeCardKnown)
            is StackAbilityKey.FromAbility ->
                events.firstOrNull { eventFilter(it) && abilityForgeIdOf(it) == key.forgeAbilityId }?.let(::cardIdOf)
        }

    @Suppress("ElseCaseInsteadOfExhaustiveWhen")
    private fun abilityForgeIdOf(ev: GameEvent): Int? =
        when (ev) {
            is GameEvent.SpellCast -> ev.abilityForgeId.takeIf { it != 0 }
            is GameEvent.SpellResolved -> ev.abilityForgeId.takeIf { it != 0 }
            else -> null
        }

    @Suppress("ElseCaseInsteadOfExhaustiveWhen")
    private fun cardIdOf(ev: GameEvent): ForgeCardId? =
        when (ev) {
            is GameEvent.SpellCast -> ev.cardId
            is GameEvent.SpellResolved -> ev.cardId
            else -> null
        }

    // --- private helpers ---

    /**
     * Detect abilities that just appeared on the stack or, for a trigger being ordered, in Pending.
     * These are [GameObjectType.Ability] objects in either zone with no [previousZones] entry.
     *
     * Also repoints `parentId` in [patchedObjects] when a permanent's own trigger appears as it enters
     * or dies: [enteringTriggerSource] names the arrived battlefield instance, and
     * [TriggeringObjectProjection.deathInFrame] the old one. Run this only once [transfers] holds
     * every move of the frame, and on the list the frame publishes.
     */
    @Suppress("CyclomaticComplexMethod", "LongParameterList")
    private fun detectStackAbilityAppearances(
        patchedObjects: MutableList<GameObjectInfo>,
        previousZones: Map<Int, Int>,
        mainLoopIds: Set<Int>,
        keyLookup: (InstanceId) -> ProjectionKey?,
        idLookup: (ProjectionKey) -> InstanceId,
        events: List<GameEvent>,
        forgeCardKnown: (ForgeCardId) -> Boolean,
        stackAbilityLookup: (StackAbilityKey) -> StackAbilitySourceFacts?,
        paradigmSourceIidLookup: (ForgeCardId) -> Int?,
        sourceZoneLookup: (ForgeCardId) -> Int?,
        transfers: List<AppliedTransfer>,
    ): List<StackAbilityAppearance> {
        val appearances = mutableListOf<StackAbilityAppearance>()
        val holders = patchedObjects.filter { it.type == GameObjectType.TriggerHolder }.associateBy { it.instanceId }
        for ((index, obj) in patchedObjects.withIndex()) {
            if (obj.type != GameObjectType.Ability) continue
            // A triggered ability being ordered first appears in Pending, and keeps its ID on the stack.
            if (obj.zoneId != ZoneIds.STACK && obj.zoneId != ZoneIds.PENDING) continue
            if (obj.instanceId in mainLoopIds) continue
            if (previousZones.containsKey(obj.instanceId)) continue

            val key = keyLookup(InstanceId(obj.instanceId)) as? StackAbilityKey ?: continue
            val stackFacts = stackAbilityLookup(key)
            val sourceCardForgeId =
                stackFacts?.sourceCardId
                    ?: resolveStackAbilitySourceCard(
                        key,
                        events,
                        eventFilter = { ev -> ev is GameEvent.SpellCast },
                        forgeCardKnown = forgeCardKnown,
                    ) ?: continue
            // Discriminate trigger vs activated. The matching SpellCast event
            // (same source card, isAbility set by the collector) tells us
            // which lifecycle path applies. Activated abilities skip the
            // persistent TriggeringObject — that annotation is trigger-only.
            val matchingCast =
                events
                    .filterIsInstance<GameEvent.SpellCast>()
                    .firstOrNull {
                        it.cardId == sourceCardForgeId &&
                            StackAbilityKey.of(it.abilityForgeId, it.cardId) == key
                    }
            val isActivated = matchingCast?.let { it.isAbility && !it.isTrigger } ?: stackFacts?.isActivatedAbility ?: false
            val isParadigmTrigger = matchingCast?.abilityGrpId == KeywordAbilityIds.PARADIGM_DELAYED_TRIGGER
            val death = TriggeringObjectProjection.deathInFrame(matchingCast, transfers, patchedObjects)
            val sourceHolder = holders[obj.parentId]
            val ownDeath = death?.takeIf { it.ownsTrigger && sourceHolder == null }
            val originalSource =
                when {
                    sourceHolder != null -> sourceHolder.instanceId
                    ownDeath != null -> ownDeath.battlefieldId
                    isParadigmTrigger -> paradigmSourceIidLookup(sourceCardForgeId) ?: idLookup(sourceCardForgeId).value
                    else -> matchingCast?.sourceInstanceIdAtCast?.value ?: idLookup(sourceCardForgeId).value
                }
            val arrival =
                if (!isActivated && sourceHolder == null && !isParadigmTrigger && ownDeath == null) {
                    enteringTriggerSource(sourceCardForgeId, obj.parentId, originalSource, transfers, patchedObjects)
                } else {
                    null
                }
            val sourceCardIid = arrival ?: originalSource
            if (arrival != null || ownDeath != null) {
                patchedObjects[index] = obj.toBuilder().setParentId(sourceCardIid).build()
            }
            val sourceZoneId =
                sourceHolder?.zoneId ?: matchingCast
                    ?.activationZoneId
                    ?.takeIf { it != 0 }
                    ?: matchingCast?.let { sourceZoneLookup(it.cardId) }
                    ?: patchedObjects
                        .firstOrNull {
                            it.instanceId == sourceCardIid &&
                                it.zoneId == ZoneIds.BATTLEFIELD &&
                                previousZones[sourceCardIid] == ZoneIds.STACK
                        }?.zoneId
                    ?: previousZones[sourceCardIid]
                    ?: firstSeenSourceZone(sourceCardIid, patchedObjects, transfers)
            val activationZone =
                if (isActivated) matchingCast?.activationZoneId ?: sourceZoneId else 0
            val triggeringObjectIid =
                matchingCast?.triggeringObjectInstanceId?.value
                    ?: matchingCast?.triggeringObjectCardId?.let { idLookup(it).value }
            val triggeringObjectZone =
                matchingCast?.triggeringObjectCardId?.let(sourceZoneLookup)
                    ?: triggeringObjectZoneId(triggeringObjectIid, patchedObjects, previousZones)

            appearances.add(
                StackAbilityAppearance(
                    abilityInstanceId = obj.instanceId,
                    sourceCardInstanceId = sourceCardIid,
                    sourceZoneId = if (arrival != null || ownDeath != null) ZoneIds.BATTLEFIELD else sourceZoneId,
                    grpId = obj.grpId,
                    isActivatedAbility = isActivated,
                    isActivatedDiscover = matchingCast?.isActivatedDiscover == true,
                    activationZoneId = activationZone,
                    triggeringObjectInstanceId = death?.battlefieldId ?: triggeringObjectIid,
                    triggeringObjectSuccessor = death?.successor,
                    triggeringObjectZoneId = if (death != null) ZoneIds.BATTLEFIELD else triggeringObjectZone,
                    wardTargetingAbilityId = matchingCast?.wardTargetingAbilityId,
                    voidTrigger = matchingCast?.voidTrigger == true,
                    inPending = obj.zoneId == ZoneIds.PENDING,
                ),
            )
            log.debug(
                "stack ability appeared: iid={} grpId={} source={} activated={}",
                obj.instanceId,
                obj.grpId,
                sourceCardIid,
                isActivated,
            )
        }
        return appearances
    }

    /**
     * A trigger of an entering permanent can be observed before its new ID is committed.
     * Follow only that source's direct arrival, never an activation or a departed source.
     */
    private fun enteringTriggerSource(
        card: ForgeCardId,
        parent: Int,
        source: Int,
        transfers: List<AppliedTransfer>,
        objects: List<GameObjectInfo>,
    ): Int? {
        val arrival =
            transfers.singleOrNull {
                it.forgeCardId == card &&
                    it.origId == parent &&
                    it.srcZoneId != ZoneIds.BATTLEFIELD &&
                    it.destZoneId == ZoneIds.BATTLEFIELD
            } ?: return null
        // Pending can precede the cast event. The registry may already name the successor.
        if (source != parent && source != arrival.newId) return null
        return arrival.newId.takeIf { id -> objects.any { it.instanceId == id && it.zoneId == ZoneIds.BATTLEFIELD } }
    }

    /**
     * Zone of a trigger source first seen in this frame. A source that left the battlefield here
     * triggered there; any other, such as a card returned under a new instance ID whose enters
     * trigger is already pending, triggered where it is now. A source outside the frame takes the
     * battlefield default that [leyline.game.state.MechanicSourceFacts.sourceZone] uses when the
     * trigger's cast drains (protocol: TriggeringObject.source-zone).
     */
    private fun firstSeenSourceZone(
        sourceCardIid: Int,
        patchedObjects: List<GameObjectInfo>,
        transfers: List<AppliedTransfer>,
    ): Int {
        val leftBattlefield = transfers.any { it.newId == sourceCardIid && logicalZone(it.srcZoneId) == ZoneIds.BATTLEFIELD }
        if (leftBattlefield) return ZoneIds.BATTLEFIELD
        return patchedObjects.firstOrNull { it.instanceId == sourceCardIid }?.zoneId ?: ZoneIds.BATTLEFIELD
    }

    private fun triggeringObjectZoneId(
        triggeringObjectIid: Int?,
        patchedObjects: List<GameObjectInfo>,
        previousZones: Map<Int, Int>,
    ): Int {
        if (triggeringObjectIid == null) return 0
        return patchedObjects.firstOrNull { it.instanceId == triggeringObjectIid }?.zoneId
            ?: previousZones[triggeringObjectIid]
            ?: 0
    }

    /**
     * Detect triggered abilities that left the stack (resolved or fizzled), or left Pending
     * without reaching the stack. Finds instanceIds in [previousZones] that were on the stack
     * or in Pending but are absent from current objects.
     *
     * Returns (disappearances, retiredInstanceIds). Caller folds retired IDs into
     * [TransferResult] and appends them to Limbo — keeps this function pure.
     */
    @Suppress("LongParameterList")
    private fun detectStackAbilityDisappearances(
        events: List<GameEvent>,
        previousZones: Map<Int, Int>,
        currentInstanceIds: Set<Int>,
        mainLoopIds: Set<Int>,
        keyLookup: (InstanceId) -> ProjectionKey?,
        idLookup: (ProjectionKey) -> InstanceId,
        grpIdResolver: (ForgeCardId) -> GrpId,
        forgeCardKnown: (ForgeCardId) -> Boolean,
        stackAbilityLookup: (StackAbilityKey) -> StackAbilitySourceFacts?,
    ): Pair<List<StackAbilityDisappearance>, List<Int>> {
        val resolvedEvents = events.filterIsInstance<GameEvent.SpellResolved>()
        val disappearances = mutableListOf<StackAbilityDisappearance>()
        val newRetiredIds = mutableListOf<Int>()

        for ((instanceId, zoneId) in previousZones) {
            if (zoneId != ZoneIds.STACK && zoneId != ZoneIds.PENDING) continue
            if (instanceId in currentInstanceIds) continue
            if (instanceId in mainLoopIds) continue

            val key = keyLookup(InstanceId(instanceId)) as? StackAbilityKey ?: continue
            val stackFacts = stackAbilityLookup(key)
            val sourceCardForgeId =
                stackFacts?.sourceCardId
                    ?: resolveStackAbilitySourceCard(
                        key,
                        events,
                        eventFilter = { ev -> ev is GameEvent.SpellResolved },
                        forgeCardKnown = forgeCardKnown,
                    ) ?: continue
            val sourceCardIid = idLookup(sourceCardForgeId).value
            val grpId = grpIdResolver(sourceCardForgeId).value

            // Correlate with SpellResolved event for fizzle detection.
            val resolvedEv = resolvedEvents.firstOrNull { it.cardId == sourceCardForgeId }
            val hasFizzled = resolvedEv?.hasFizzled == true

            newRetiredIds.add(instanceId)
            disappearances.add(
                StackAbilityDisappearance(
                    abilityInstanceId = instanceId,
                    sourceCardInstanceId = sourceCardIid,
                    grpId = grpId,
                    hasFizzled = hasFizzled,
                    fromPending = zoneId == ZoneIds.PENDING,
                ),
            )
            log.debug("stack ability disappeared: iid={} grpId={} fizzled={}", instanceId, grpId, hasFizzled)
        }
        return disappearances to newRetiredIds
    }

    /**
     * Detect exile-return round-trips: Forge fired paired ChangeZone events
     * (BF→Exile, Exile→BF) for the same card within one resolve — typical of
     * saga final-chapter transforms (`DB$ ChangeZone | Origin$ Battlefield |
     * Destination$ Exile | SubAbility$ ChangeZone | ... | Origin$ Exile |
     * Destination$ Battlefield | Transformed$ True`).
     *
     * The main snapshot-diff loop misses these because the net state shows
     * the card still on Battlefield. Emit synthetic [TransferCategory.Exile]
     * and [TransferCategory.Return] transfers with two fresh allocations so
     * the client sees the expected ObjectIdChanged + ZoneTransfer pairs.
     *
     * Expected shape:
     * `ObjectIdChanged(A→B)` + `ZT(B, BF→Exile, "Exile")` +
     * `ObjectIdChanged(B→C)` + `ZT(C, Exile→BF, "Return")`.
     */
    @Suppress("LongParameterList")
    private fun detectExileReturnRoundTrips(
        projection: ZoneHandoffProjection,
        zoneMoves: List<ZoneMove>,
        transfers: MutableList<AppliedTransfer>,
        idAllocator: (ForgeCardId) -> InstanceIdRegistry.IdReallocation,
        idLookup: (ProjectionKey) -> InstanceId,
    ) {
        val patchedObjects = projection.objects
        // Dedupe by ForgeCardId: if a card bounces exile→return multiple times in
        // one resolve (delayed-trigger + chapter interactions), we only synthesize
        // once — the later pairs would try to retire already-retired iids.
        val exiled =
            zoneMoves
                .filter { it.from == Zone.Battlefield && it.to == Zone.Exile }
                .distinctBy { it.cardId }
        if (exiled.isEmpty()) return

        for (ev in exiled) {
            // Match a subsequent Exile→BF move for the same Forge card.
            val returned =
                zoneMoves.any {
                    it.cardId == ev.cardId && it.order > ev.order && it.from == Zone.Exile && it.to == Zone.Battlefield
                }
            if (!returned) continue

            val currentIid = idLookup(ev.cardId).value
            val objIdx = patchedObjects.indexOfFirst { it.instanceId == currentIid }
            if (objIdx < 0) continue
            val currentObj = patchedObjects[objIdx]
            if (currentObj.zoneId != ZoneIds.BATTLEFIELD) continue

            // Skip if the main loop or another post-pass already accounted for this.
            if (transfers.any { it.origId == currentIid || it.newId == currentIid }) continue

            // Allocate two fresh instanceIds: one for the Exile step, one for Return.
            val exileAlloc = idAllocator(ev.cardId)
            val exileIid = exileAlloc.new.value
            val returnAlloc = idAllocator(ev.cardId)
            val returnIid = returnAlloc.new.value

            transfers.add(
                AppliedTransfer(
                    origId = currentIid,
                    newId = exileIid,
                    category = TransferCategory.Exile,
                    srcZoneId = ZoneIds.BATTLEFIELD,
                    destZoneId = ZoneIds.EXILE,
                    forgeCardId = ev.cardId,
                    grpId = currentObj.grpId,
                    ownerSeatId = currentObj.ownerSeatId,
                    affectorId = 0,
                ),
            )
            transfers.add(
                AppliedTransfer(
                    origId = exileIid,
                    newId = returnIid,
                    category = TransferCategory.Return,
                    srcZoneId = ZoneIds.EXILE,
                    destZoneId = ZoneIds.BATTLEFIELD,
                    forgeCardId = ev.cardId,
                    grpId = currentObj.grpId,
                    ownerSeatId = currentObj.ownerSeatId,
                    affectorId = 0,
                ),
            )

            projection.applyChain(
                listOf(ZoneHandoff.fromRealloc(exileAlloc, ZoneIds.EXILE), ZoneHandoff.fromRealloc(returnAlloc, ZoneIds.BATTLEFIELD)),
                objectIndex = objIdx,
            )

            // Synthesize intermediate GameObjectInfos for the retired iids so
            // ZoneTransfer annotations referencing them resolve against a real
            // object (matches tribute-to-horobi.md gsId 145: both 288 and 318
            // persist in Limbo alongside 319 on BF for animation continuity).
            patchedObjects.add(
                currentObj
                    .toBuilder()
                    .setInstanceId(currentIid)
                    .setZoneId(ZoneIds.LIMBO)
                    .build(),
            )
            patchedObjects.add(
                currentObj
                    .toBuilder()
                    .setInstanceId(exileIid)
                    .setZoneId(ZoneIds.LIMBO)
                    .build(),
            )

            log.debug(
                "exile-return transform: forgeCardId={} currentIid={} exileIid={} returnIid={}",
                ev.cardId.value,
                currentIid,
                exileIid,
                returnIid,
            )
        }
    }

    private fun detectDisappearedSacrifices(
        projection: ZoneHandoffProjection,
        context: ZoneTransferContext,
        events: List<GameEvent>,
        previousZones: Map<Int, Int>,
        transfers: MutableList<AppliedTransfer>,
        forgeIdLookup: (InstanceId) -> ForgeCardId?,
        idAllocator: (ForgeCardId) -> InstanceIdRegistry.IdReallocation,
        pendingLedgerIntents: MutableList<ZoneMoveIntent>,
    ) {
        val patchedObjects = projection.objects
        val patchedZones = projection.zones
        val currentInstanceIds = patchedObjects.map { it.instanceId }.toSet()
        val sacrificeEvents = events.filterIsInstance<GameEvent.CardSacrificed>()
        if (sacrificeEvents.isEmpty()) return
        // Skip instanceIds already processed by the main transfer loop to avoid
        // double-processing regular (non-token) sacrifices that are still in gameObjects.
        val mainLoopOrigIds = transfers.map { it.origId }.toSet()

        for ((instanceId, zoneId) in previousZones) {
            if (zoneId != ZoneIds.BATTLEFIELD) continue
            if (instanceId in mainLoopOrigIds) continue
            val forgeCardId = forgeIdLookup(InstanceId(instanceId)) ?: continue
            val sacrificeEv = sacrificeEvents.firstOrNull { it.cardId == forgeCardId } ?: continue

            val stillOnBattlefield = instanceId in currentInstanceIds
            val ownerSeat = sacrificeEv.seatId
            val destZone = ZoneIds.graveyardOf(ownerSeat)
            val handoff = ZoneHandoff.fromRealloc(idAllocator(forgeCardId), destZone)
            val origId = handoff.realloc.old.value
            val newId = handoff.realloc.new.value

            // If still in gameObjects, strip it so the client sees it leave.
            val resolvedGrpId =
                if (stillOnBattlefield) {
                    val idx = patchedObjects.indexOfFirst { it.instanceId == instanceId }
                    val grp =
                        if (idx >= 0) {
                            val g = patchedObjects[idx].grpId
                            patchedObjects.removeAt(idx)
                            g
                        } else {
                            0
                        }
                    removeFromZone(patchedZones, ZoneIds.BATTLEFIELD, instanceId)
                    projection.appendToZone(destZone, newId)
                    grp
                } else {
                    0
                }

            projection.apply(handoff)
            // A replacement effect can exile the token instead, so any departure of this token is its sacrifice.
            val intent = pendingLedgerIntents.removeFirstOrNull { it.move.cardId == forgeCardId && it.move.from == Zone.Battlefield }

            transfers.add(
                AppliedTransfer(
                    origId = origId,
                    newId = newId,
                    category = TransferCategory.Sacrifice,
                    srcZoneId = ZoneIds.BATTLEFIELD,
                    destZoneId = destZone,
                    forgeCardId = forgeCardId,
                    grpId = resolvedGrpId,
                    affectorId = intent?.let { moveAffectorId(it, events, context) } ?: 0,
                    ownerSeatId = ownerSeat.value,
                    moveOrder = intent?.move?.order,
                ),
            )
            log.debug("disappeared token: iid {} → {} category=Sacrifice", origId, newId)
        }
    }

    /** Remove an instanceId from a zone's objectInstanceIds list (no-op if not found). */
    private fun removeFromZone(
        zones: MutableList<ZoneInfo>,
        zoneId: Int,
        instanceId: Int,
    ) {
        val idx = zones.indexOfFirst { it.zoneId == zoneId }
        if (idx < 0) return
        val zone = zones[idx]
        val ids = zone.objectInstanceIdsList.filter { it != instanceId }
        zones[idx] =
            zone
                .toBuilder()
                .clearObjectInstanceIds()
                .addAllObjectInstanceIds(ids)
                .build()
    }
}
