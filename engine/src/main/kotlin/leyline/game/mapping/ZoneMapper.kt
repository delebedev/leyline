package leyline.game.mapping

import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.InstanceId
import leyline.bridge.types.ProjectionKey
import leyline.bridge.types.SeatId
import leyline.bridge.types.StackAbilityKey
import leyline.game.data.CardData
import leyline.game.data.KeywordAbilityIds
import leyline.game.snapshot.EarthbendProjection
import leyline.game.snapshot.GsmSnapshot
import leyline.game.snapshot.StackEntry
import leyline.game.state.AbilityRegistry
import leyline.game.state.EffectTracker
import org.slf4j.LoggerFactory
import wotc.mtgo.gre.external.messaging.Messages.*

/**
 * Builds [ZoneInfo] protobuf messages and populates zone card lists.
 *
 * Handles player zones (hand, library, graveyard, sideboard), shared zones
 * (battlefield, stack, exile), and stack abilities. Uses [ObjectMapper] for
 * card/ability object construction.
 */
object ZoneMapper {
    private val log = LoggerFactory.getLogger(ZoneMapper::class.java)

    // --- Snapshot-based player zones ---

    /**
     * Add hand, library, and optionally graveyard/sideboard zones for a player from snapshot.
     *
     * Reads card lists and bound card values from [snap]. Missing bound cards are skipped.
     * When [gyZoneId] is null (e.g. deal-hand diff at mulligan time) no graveyard zone
     * is emitted. Reference data and instance identity are supplied explicitly.
     */
    @Suppress("detekt:LongMethod", "detekt:LongParameterList")
    internal fun addPlayerZonesFromSnapshot(
        seatId: SeatId,
        snap: GsmSnapshot,
        environment: StateProjectionEnvironment,
        instanceIdLookup: (ForgeCardId) -> InstanceId,
        zones: MutableList<ZoneInfo>,
        gameObjects: MutableList<GameObjectInfo>,
        handZoneId: Int,
        libZoneId: Int,
        gyZoneId: Int? = null,
        sbZoneId: Int? = null,
        viewingSeatId: Int = 0,
        revealForSeat: Int? = null,
        revealHand: Boolean = false,
        lookHand: Boolean = false,
        revealedCardIds: Set<ForgeCardId> = emptySet(),
        previousSnapshot: GsmSnapshot? = null,
        lookedAtLibraryCards: Set<ForgeCardId> = emptySet(),
        revealChooser: Int? = null,
        keywordSnapshot: Map<Int, List<EffectTracker.KeywordEntry>> = emptyMap(),
    ) {
        val revealAudience = revealChooser?.takeIf { lookHand }?.let(::setOf) ?: snap.seats.mapTo(mutableSetOf()) { it.seatId.value }
        val handViewers = teamSeats(seatId, snap)
        val canSeeHand = viewingSeatId == 0 || viewingSeatId in handViewers || revealHand
        val handVisibility = if (revealHand && !lookHand) Visibility.Public else Visibility.Private
        val handBuilder =
            ZoneInfo
                .newBuilder()
                .setZoneId(handZoneId)
                .setType(ZoneType.Hand)
                .setOwnerSeatId(seatId.value)
                .setVisibility(handVisibility)
                .addAllViewers(handZoneViewers(seatId, snap, revealHand, revealChooser.takeIf { lookHand }))
        for (fid in snap.zones[handZoneId]?.contents ?: emptyList()) {
            val instanceId = instanceIdLookup(fid).value
            handBuilder.addObjectInstanceIds(instanceId)
            val inspectionViewers =
                snap.objects[fid]
                    ?.mayLookSeatIds
                    .orEmpty()
                    .mapTo(linkedSetOf()) { it.value }
            // A partial reveal exposes only the supplied cards: the prompt addresses them by real
            // instance id, so each choosable card needs an object while the rest of the hand stays hidden.
            val revealViewers = if (revealHand || fid in revealedCardIds) revealAudience else emptySet()
            val permittedViewers = inspectionViewers + handViewers + revealViewers
            if (canSeeHand || viewingSeatId in inspectionViewers || fid in revealedCardIds) {
                addPlayerCardObjects(
                    snap,
                    fid,
                    instanceId,
                    handZoneId,
                    seatId,
                    environment,
                    instanceIdLookup,
                    handVisibility,
                    "hand",
                    gameObjects,
                    viewers = permittedViewers,
                )
            }
        }
        zones.add(handBuilder.build())

        addLibraryZoneFromSnapshot(
            seatId,
            snap,
            previousSnapshot,
            environment,
            instanceIdLookup,
            zones,
            gameObjects,
            libZoneId,
            revealForSeat == seatId.value,
            lookedAtLibraryCards,
        )

        if (gyZoneId != null) {
            val gyBuilder =
                ZoneInfo
                    .newBuilder()
                    .setZoneId(gyZoneId)
                    .setType(ZoneType.Graveyard)
                    .setOwnerSeatId(seatId.value)
                    .setVisibility(Visibility.Public)
            for (fid in snap.zones[gyZoneId]?.contents ?: emptyList()) {
                val instanceId = instanceIdLookup(fid).value
                gyBuilder.addObjectInstanceIds(instanceId)
                addPlayerCardObjects(
                    snap,
                    fid,
                    instanceId,
                    gyZoneId,
                    seatId,
                    environment,
                    instanceIdLookup,
                    Visibility.Public,
                    "graveyard",
                    gameObjects,
                    keywordSnapshot = keywordSnapshot,
                )
            }
            zones.add(gyBuilder.build())
        }

        if (sbZoneId != null) {
            val canSeeSideboard = viewingSeatId == 0 || viewingSeatId == seatId.value
            val sbBuilder =
                ZoneInfo
                    .newBuilder()
                    .setZoneId(sbZoneId)
                    .setType(ZoneType.Sideboard)
                    .setOwnerSeatId(seatId.value)
                    .setVisibility(Visibility.Private)
                    .addViewers(seatId.value)
            for (fid in snap.zones[sbZoneId]?.contents ?: emptyList()) {
                val instanceId = instanceIdLookup(fid).value
                val isCompanion = snap.seats.any { it.companion?.card?.forgeCardId == fid && it.companion.available }
                if (canSeeSideboard || isCompanion) {
                    sbBuilder.addObjectInstanceIds(instanceId)
                    addPlayerCardObjects(
                        snap,
                        fid,
                        instanceId,
                        sbZoneId,
                        seatId,
                        environment,
                        instanceIdLookup,
                        if (isCompanion) Visibility.Public else Visibility.Private,
                        "sideboard",
                        gameObjects,
                        viewers = if (isCompanion) emptySet() else setOf(seatId.value),
                    )
                }
            }
            zones.add(sbBuilder.build())
        }
    }

    @Suppress("detekt:LongParameterList")
    private fun addLibraryZoneFromSnapshot(
        seatId: SeatId,
        snap: GsmSnapshot,
        previousSnapshot: GsmSnapshot?,
        environment: StateProjectionEnvironment,
        instanceIdLookup: (ForgeCardId) -> InstanceId,
        zones: MutableList<ZoneInfo>,
        gameObjects: MutableList<GameObjectInfo>,
        libraryZoneId: Int,
        revealLibrary: Boolean,
        lookedAtCards: Set<ForgeCardId>,
    ) {
        val libraryContents = snap.zones[libraryZoneId]?.contents.orEmpty()
        val currentTop = libraryContents.firstOrNull()
        val previousTop =
            previousSnapshot
                ?.zones
                ?.get(libraryZoneId)
                ?.contents
                ?.firstOrNull()
        val previousInspectionViewers =
            if (previousSnapshot == null || previousTop == null) {
                emptySet()
            } else {
                previousSnapshot.objects[previousTop]?.mayLookSeatIds.orEmpty()
            }
        val library =
            ZoneInfo
                .newBuilder()
                .setZoneId(libraryZoneId)
                .setType(ZoneType.Library)
                .setOwnerSeatId(seatId.value)
                .setVisibility(Visibility.Hidden)
        for (fid in libraryContents) {
            val instanceId = instanceIdLookup(fid).value
            library.addObjectInstanceIds(instanceId)
            val inspectionViewers =
                (if (fid == currentTop) snap.objects[fid]?.mayLookSeatIds.orEmpty() else emptySet()) +
                    (if (fid in lookedAtCards) setOf(seatId) else emptySet())
            val inspectionWithdrawn =
                fid == previousTop &&
                    previousInspectionViewers.isNotEmpty() &&
                    inspectionViewers.isEmpty() &&
                    !revealLibrary
            if (inspectionWithdrawn) {
                gameObjects.add(hiddenCardObject(instanceId, libraryZoneId, seatId))
            } else if (revealLibrary || inspectionViewers.isNotEmpty()) {
                addPlayerCardObjects(
                    snap,
                    fid,
                    instanceId,
                    libraryZoneId,
                    seatId,
                    environment,
                    instanceIdLookup,
                    Visibility.Private,
                    "library",
                    gameObjects,
                    viewers = inspectionViewers.mapTo(linkedSetOf()) { it.value }.apply { if (revealLibrary) add(seatId.value) },
                )
            }
        }
        zones.add(library.build())
    }

    /**
     * Hand zone viewers: the owner, the opponent while the hand is revealed, and a seat
     * controlling the owner (CR 723.4). Hand card objects follow each card's mayLookSeatIds.
     */
    internal fun handZoneViewers(
        seatId: SeatId,
        snap: GsmSnapshot,
        revealHand: Boolean,
        privateViewer: Int? = null,
    ): Set<Int> =
        buildSet {
            addAll(teamSeats(seatId, snap))
            if (revealHand) {
                if (privateViewer != null) add(privateViewer) else snap.seats.forEach { add(it.seatId.value) }
            }
            snap.seats
                .firstOrNull { it.seatId == seatId }
                ?.controllingSeat
                ?.let { add(it.value) }
        }

    private fun teamSeats(
        seatId: SeatId,
        snap: GsmSnapshot,
    ): Set<Int> {
        val team = snap.seats.firstOrNull { it.seatId == seatId }?.teamId ?: return setOf(seatId.value)
        return snap.seats.filter { it.teamId == team }.mapTo(mutableSetOf()) { it.seatId.value }
    }

    internal fun hiddenCardObject(
        instanceId: Int,
        zoneId: Int,
        owner: SeatId,
    ): GameObjectInfo =
        GameObjectInfo
            .newBuilder()
            .setInstanceId(instanceId)
            .setType(GameObjectType.Card)
            .setZoneId(zoneId)
            .setVisibility(Visibility.Hidden)
            .setOwnerSeatId(owner.value)
            .setControllerSeatId(owner.value)
            .build()

    /**
     * Build [GameObjectInfo] for a card in a player zone (hand/library/graveyard) from snapshot.
     * Returns null when the snapshot has no entry for [fid] (card not findable at capture time —
     * e.g. freshly-moved cards whose Forge IDs are not yet bridged). Callers skip nulls.
     */
    @Suppress("detekt:LongParameterList")
    private fun buildPlayerCard(
        snap: GsmSnapshot,
        fid: ForgeCardId,
        instanceId: Int,
        zoneId: Int,
        seatId: SeatId,
        environment: StateProjectionEnvironment,
        visibility: Visibility,
        zoneName: String,
        keywordSnapshot: Map<Int, List<EffectTracker.KeywordEntry>>,
    ): GameObjectInfo? {
        val cardSnap =
            snap.objects[fid] ?: run {
                log.warn("no snapshot for {} card {} — skipping game object", zoneName, fid)
                return null
            }
        return ObjectMapper.buildFromSnapshot(
            cardSnap,
            instanceId,
            zoneId,
            seatId.value,
            environment.cardProto,
            visibility,
            keywordSnapshot = keywordSnapshot,
            parentLinkage = snap.boundCards[fid]?.parentLinkage,
        )
    }

    @Suppress("detekt:LongParameterList")
    internal fun addPlayerCardObjects(
        snap: GsmSnapshot,
        fid: ForgeCardId,
        instanceId: Int,
        zoneId: Int,
        seatId: SeatId,
        environment: StateProjectionEnvironment,
        instanceIdLookup: (ForgeCardId) -> InstanceId,
        visibility: Visibility,
        zoneName: String,
        gameObjects: MutableList<GameObjectInfo>,
        viewers: Set<Int> = emptySet(),
        keywordSnapshot: Map<Int, List<EffectTracker.KeywordEntry>> = emptyMap(),
    ) {
        val card =
            buildPlayerCard(snap, fid, instanceId, zoneId, seatId, environment, visibility, zoneName, keywordSnapshot)
                ?: return
        gameObjects.add(if (viewers.isEmpty()) card else card.toBuilder().addAllViewers(viewers).build())
        val disturbIndex = gameObjects.size
        addDisturbBackObject(snap, fid, instanceId, zoneId, seatId, environment, instanceIdLookup, visibility, gameObjects)
        if (viewers.isNotEmpty() && gameObjects.size > disturbIndex) {
            gameObjects[disturbIndex] = gameObjects[disturbIndex].toBuilder().addAllViewers(viewers).build()
        }
    }

    @Suppress("detekt:LongParameterList")
    private fun addDisturbBackObject(
        snap: GsmSnapshot,
        fid: ForgeCardId,
        sourceInstanceId: Int,
        zoneId: Int,
        seatId: SeatId,
        environment: StateProjectionEnvironment,
        instanceIdLookup: (ForgeCardId) -> InstanceId,
        visibility: Visibility,
        gameObjects: MutableList<GameObjectInfo>,
    ) {
        val bound = snap.boundCards[fid] ?: return
        if (bound.altCost(KeywordAbilityIds.DISTURB) == null) return
        val cardSnap = snap.objects[fid] ?: return
        if (cardSnap.othersideGrpId == 0) return
        val backInstanceId = instanceIdLookup(FrameIdResolver.disturbBackForgeId(fid)).value
        gameObjects.add(
            ObjectMapper.buildDisturbBackObject(
                cardSnap,
                backInstanceId,
                sourceInstanceId,
                zoneId,
                seatId.value,
                environment.cardProto,
                visibility,
            ),
        )
    }

    // --- Snapshot-based shared zones ---

    /** Project one shared zone from immutable card values and stable reference data. */
    internal fun addSharedZoneCardsFromSnapshot(
        snap: GsmSnapshot,
        arenaZoneId: Int,
        environment: StateProjectionEnvironment,
        instanceIdLookup: (ForgeCardId) -> InstanceId,
        zones: MutableList<ZoneInfo>,
        gameObjects: MutableList<GameObjectInfo>,
        keywordSnapshot: Map<Int, List<EffectTracker.KeywordEntry>> = emptyMap(),
        earthbendProjection: (ForgeCardId) -> EarthbendProjection? = { null },
        grantedAbilitySnapshot: Map<Int, List<EffectTracker.TrackedGrantedAbility>> = emptyMap(),
    ) {
        val projected =
            StateZoneProjection.projectSharedZone(
                snap = snap,
                arenaZoneId = arenaZoneId,
                environment = environment,
                instanceIdLookup = instanceIdLookup,
                keywordSnapshot = keywordSnapshot,
                earthbendProjection = earthbendProjection,
                grantedAbilitySnapshot = grantedAbilitySnapshot,
            ) ?: return
        zones.removeIf { it.zoneId == arenaZoneId }
        zones += projected.zone
        gameObjects += projected.gameObjects
    }

    /**
     * Add [GameObjectType.Ability] entries for stack items not already represented
     * as cards in the stack zone. Reads from [snap.stack] — no live Forge reference needed.
     * Cards and abilities share the snapshot's top-first order.
     *
     * Uses [StackAbilityKey] so triggers from one card have separate instances.
     * Entries with no Forge ability ID use a source-card key.
     */
    internal fun addStackAbilitiesFromSnapshot(
        snap: GsmSnapshot,
        instanceIdLookup: (ProjectionKey) -> InstanceId,
        activatedSourceLookup: (Int) -> Int?,
        paradigmSourceStackIidLookup: (ForgeCardId) -> Int?,
        zones: MutableList<ZoneInfo>,
        gameObjects: MutableList<GameObjectInfo>,
    ) {
        fun abilityObject(
            entry: StackEntry,
            zoneId: Int,
        ): GameObjectInfo {
            val abilityKey = StackAbilityKey.of(entry.forgeAbilityId, entry.forgeCardId)
            val grpId = entry.grpId.takeIf { it != 0 } ?: 0
            // Degraded fallback: when [SnapshotCapture] couldn't resolve the source
            // card's Arena printing (synthetic test card, unrecognized token), reuse
            // the ability grpId rather than emit 0. This re-collapses grpId ==
            // objectSourceGrpId — the exact bug the field split was introduced to
            // fix — so warn loudly so a debug session knows to look here, not at
            // the resolver.
            val sourceCardGrpId =
                entry.sourceCardGrpId.takeIf { it != 0 } ?: run {
                    log.warn(
                        "stack ability sourceCardGrpId=0 for forgeCardId={}; " +
                            "falling back to ability grpId={} — collapsing the field split",
                        entry.forgeCardId,
                        grpId,
                    )
                    grpId
                }
            val abilityId = instanceIdLookup(abilityKey).value
            // An activation keeps its parent even if a cost has moved the source since creation.
            val parentInstanceId =
                when {
                    grpId == KeywordAbilityIds.PARADIGM_DELAYED_TRIGGER -> paradigmSourceStackIidLookup(entry.forgeCardId) ?: 0
                    entry.sourceTriggerHolderId != null -> entry.sourceTriggerHolderId.value
                    entry.isActivatedAbility -> activatedSourceLookup(abilityId) ?: instanceIdLookup(entry.forgeCardId).value
                    else -> instanceIdLookup(entry.forgeCardId).value
                }
            return ObjectMapper.buildAbilityObject(
                grpId = grpId,
                sourceCardGrpId = sourceCardGrpId,
                instanceId = abilityId,
                ownerSeatId = entry.owner.value,
                controllerSeatId = if (entry.isActivatedAbility) entry.controller.value else entry.owner.value,
                parentInstanceId = parentInstanceId,
                zoneId = zoneId,
            )
        }

        // Triggered abilities being ordered wait in the Pending zone, under the IDs the
        // stack gives them once they are placed.
        if (snap.stack.pending.isNotEmpty()) {
            val pendingObjects = snap.stack.pending.map { abilityObject(it, ZoneIds.PENDING) }
            gameObjects.addAll(pendingObjects)
            val pendingZone = zones.find { it.zoneId == ZoneIds.PENDING }
            if (pendingZone != null) {
                zones[zones.indexOf(pendingZone)] =
                    pendingZone.toBuilder().addAllObjectInstanceIds(pendingObjects.map { it.instanceId }).build()
            }
        }
        if (snap.stack.entries.isEmpty()) return

        val zoneBuilder = zones.find { it.zoneId == ZoneIds.STACK }?.toBuilder() ?: return
        zones.removeIf { it.zoneId == ZoneIds.STACK }
        val cardInstanceIds = zoneBuilder.objectInstanceIdsList.toSet()
        val orderedInstanceIds = mutableListOf<Int>()

        for (entry in snap.stack.entries) {
            // Spell cards are already projected by addSharedZoneCardsFromSnapshot.
            // A lingering stack entry must not revive a card that left the zone.
            if (entry.isSpell) {
                val cardInstanceId = instanceIdLookup(entry.forgeCardId).value
                if (cardInstanceId in cardInstanceIds) orderedInstanceIds.add(cardInstanceId)
                continue
            }
            val ability = abilityObject(entry, ZoneIds.STACK)
            orderedInstanceIds.add(ability.instanceId)
            gameObjects.add(ability)
        }
        // Cards awaiting a stack entry remain above admitted entries.
        zoneBuilder.clearObjectInstanceIds().addAllObjectInstanceIds(cardInstanceIds - orderedInstanceIds.toSet())
        zoneBuilder.addAllObjectInstanceIds(orderedInstanceIds)
        zones.add(zoneBuilder.build())
    }

    /**
     * Pick the chapter-specific ability grpId from a [CardData], independent of
     * the Forge stack entry.
     *
     * Chapter abilities are trigger rows (client `Abilities.Category` = 2)
     * listed in chapter order. Read-ahead sagas (e.g. the DMU cycle) lead
     * [CardData.abilityIds] with a shared static "Read ahead" row
     * (Category = 3), so a positional index into [CardData.abilityIds] would
     * misresolve chapter I. Filtering to trigger rows resolves the chapter
     * grpIds regardless of leading non-chapter abilities.
     */
    internal fun chapterGrpIdFromCardData(
        cardData: CardData,
        chapterIdx: Int,
    ): Int? {
        require(cardData.abilityCategories.size == cardData.abilityIds.size) {
            "abilityCategories must align 1:1 with abilityIds for chapter resolution"
        }
        val chapterGrpIds =
            cardData.abilityIds
                .zip(cardData.abilityCategories)
                .filter { (_, category) -> category == AbilityRegistry.TRIGGER_CATEGORY }
                .map { (ability, _) -> ability.first }
        return chapterGrpIds.getOrNull(chapterIdx - 1)
    }

    // --- Initial game zones ---

    /**
     * Player zones for initial bundle: empty hand, full library, empty graveyard/sideboard.
     *
     * Pre-deal state: library zone shows all deck cards (hand + library zones combined,
     * since no cards have been dealt yet). Reads card lists from [snap].
     */
    internal fun addInitialPlayerZonesFromSnapshot(
        seatId: SeatId,
        snap: GsmSnapshot,
        instanceIdLookup: (ForgeCardId) -> InstanceId,
        zones: MutableList<ZoneInfo>,
        handZoneId: Int,
        libZoneId: Int,
        gyZoneId: Int,
        sbZoneId: Int,
        viewingSeatId: Int = 0,
    ) {
        // Hand — empty, with viewer
        zones.add(
            ZoneInfo
                .newBuilder()
                .setZoneId(handZoneId)
                .setType(ZoneType.Hand)
                .setOwnerSeatId(seatId.value)
                .setVisibility(Visibility.Private)
                .addAllViewers(teamSeats(seatId, snap))
                .build(),
        )
        // Library — all cards (hand + library combined = full deck, pre-deal)
        val libBuilder =
            ZoneInfo
                .newBuilder()
                .setZoneId(libZoneId)
                .setType(ZoneType.Library)
                .setOwnerSeatId(seatId.value)
                .setVisibility(Visibility.Hidden)
        for (fid in snap.zones[libZoneId]?.contents ?: emptyList()) {
            libBuilder.addObjectInstanceIds(instanceIdLookup(fid).value)
        }
        for (fid in snap.zones[handZoneId]?.contents ?: emptyList()) {
            libBuilder.addObjectInstanceIds(instanceIdLookup(fid).value)
        }
        zones.add(libBuilder.build())
        // Graveyard — empty
        zones.add(makeZone(gyZoneId, ZoneType.Graveyard, seatId.value, Visibility.Public))
        val sbBuilder =
            ZoneInfo
                .newBuilder()
                .setZoneId(sbZoneId)
                .setType(ZoneType.Sideboard)
                .setOwnerSeatId(seatId.value)
                .setVisibility(Visibility.Private)
                .addViewers(seatId.value)
        val canSeeSideboard = viewingSeatId == 0 || viewingSeatId == seatId.value
        for (fid in snap.zones[sbZoneId]?.contents ?: emptyList()) {
            val instanceId = instanceIdLookup(fid).value
            if (canSeeSideboard) sbBuilder.addObjectInstanceIds(instanceId)
        }
        zones.add(sbBuilder.build())
    }

    // --- Helpers ---

    /** Build a basic ZoneInfo with no cards. */
    internal fun makeZone(
        zoneId: Int,
        type: ZoneType,
        ownerSeatId: Int,
        visibility: Visibility,
    ): ZoneInfo =
        ZoneInfo
            .newBuilder()
            .setZoneId(zoneId)
            .setType(type)
            .setOwnerSeatId(ownerSeatId)
            .setVisibility(visibility)
            .build()

    /**
     * Forge stores cards in arrival order. Public discard zones are projected
     * newest-first for the client while all engine-side ordering stays intact.
     */
    internal fun clientOrderedZone(zone: ZoneInfo): ZoneInfo {
        if (zone.type != ZoneType.Exile && zone.type != ZoneType.Graveyard) return zone
        return zone
            .toBuilder()
            .clearObjectInstanceIds()
            .addAllObjectInstanceIds(zone.objectInstanceIdsList.reversed())
            .build()
    }

    /** Private zone with viewers=[ownerSeatId] (hand, sideboard). */
    internal fun makePrivateZone(
        zoneId: Int,
        type: ZoneType,
        ownerSeatId: Int,
    ): ZoneInfo =
        ZoneInfo
            .newBuilder()
            .setZoneId(zoneId)
            .setType(type)
            .setOwnerSeatId(ownerSeatId)
            .setVisibility(Visibility.Private)
            .addViewers(ownerSeatId)
            .build()
}
