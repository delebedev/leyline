package leyline.game.snapshot

import forge.game.Game
import forge.game.card.Card
import forge.game.player.Player
import forge.game.spellability.SpellAbility
import leyline.bridge.CompanionAction
import leyline.bridge.displayLoyaltyActivationsRemaining
import leyline.bridge.getNonManaActivatedAbilities
import leyline.bridge.interaction.TargetGroupShapes
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.SeatId
import leyline.bridge.types.StackAbilityKey
import leyline.bridge.types.StaticChoiceIds
import leyline.bridge.types.WubrgColorMapping
import leyline.game.annotations.AbilityWordScanner
import leyline.game.annotations.CastAbilityWordScanner
import leyline.game.annotations.SeatDesignationRules
import leyline.game.data.BasicLandAbilities
import leyline.game.data.CardData
import leyline.game.data.CardRepository
import leyline.game.mapping.FrameIdResolver
import leyline.game.mapping.ObjectMapper
import leyline.game.mapping.ZoneIds
import leyline.game.state.AbilityRegistry
import leyline.game.state.AbilityRemoval
import leyline.game.state.GameBridge
import leyline.game.state.PlayerSpeedTrigger
import org.jetbrains.annotations.VisibleForTesting
import wotc.mtgo.gre.external.messaging.Messages.SubType
import wotc.mtgo.gre.external.messaging.Messages.SuperType
import wotc.mtgo.gre.external.messaging.Messages.Visibility
import wotc.mtgo.gre.external.messaging.Messages.ZoneType
import forge.game.zone.ZoneType as ForgeZoneType

private data class CardIdentity(
    val onBf: Boolean,
    val isFaceDownInExile: Boolean,
    val type: forge.card.CardTypeView,
    val resolvedName: String,
    val renamedTitleId: Int?,
    val copyToken: Boolean,
    val hasLiveTypeLine: Boolean,
    val liveTypeNumbers: List<Int>,
    val combatRole: CombatRole?,
    val attachedToInstanceId: Int?,
    val mergedState: MutateSnapshotSupport.MergedState,
    val preparedRole: PreparedRole,
    val preparedCopySourceInstanceId: Int?,
    val awaitingCastParentInstanceId: Int?,
    val permanentCopy: PermanentCopy?,
    val othersideGrpId: Int,
    val currentStateNameIsBackside: Boolean,
    val emblem: EmblemSnapshot?,
    val grpId: Int,
)

private data class CardLinks(
    val tokenSourceCardGrpId: Int,
    val tokenParentAbilityInstanceId: Int,
    val ownerSeat: SeatId,
    val controllerSeat: SeatId,
    val mayLookSeatIds: Set<SeatId>,
)

private data class CardShape(
    val isLand: Boolean,
    val isAdventureCard: Boolean,
    val isOmenCard: Boolean,
    val isRoom: Boolean,
    val hasManaAbilities: Boolean,
    val liveBasicLandManaAbilityGrpIds: List<Int>?,
    val manaProductionColors: List<Int>,
    val chosenType: String?,
    val chosenColorIds: List<Int>,
    val hasNonManaActivatedAbilities: Boolean,
    val abilityRemovals: List<AbilityRemoval>,
)

private data class CardDetails(
    val activationOccurrences: Map<SeatId, List<ActivatedAbilityOccurrence>>,
    val battleProtectorSeatId: SeatId?,
    val isProjectable: Boolean,
    val basicLandManaAbilityGrpId: Int,
    val imprintedCardIds: List<ForgeCardId>,
    val roomState: RoomState?,
    val chosenName: String?,
    val forgeCounters: List<ForgeCounterSnapshot>,
    val loyaltyActivationsRemaining: Int?,
    val grantedCastAbilityGrpId: Int?,
    val liveColorNumbers: List<Int>?,
    val liveSupertypeNumbers: List<Int>,
    val liveSubtypeNumbers: List<Int>,
    val plottedRole: PlottedRole,
    val isForetold: Boolean,
    val faceDownKind: FaceDownKind?,
    val commanderTax: Int,
    val commanderColorIdentity: List<Int>,
    val isLeftDoorUnlocked: Boolean,
    val isRightDoorUnlocked: Boolean,
)

/**
 * Produces a [GsmSnapshot] by reading [Game] + [GameBridge].
 *
 * The snapshot is the stable mapper input: seats, zones, objects, bound card
 * data, phase, stack, ability-word entries, and persistent annotation state are
 * captured once so downstream protocol mappers do not keep re-reading live
 * Forge state.
 */
object SnapshotCapture {
    private val log = org.slf4j.LoggerFactory.getLogger(SnapshotCapture::class.java)
    private val subtypeNumbers =
        SubType
            .values()
            .filter { it != SubType.UNRECOGNIZED }
            .associate {
                it.name
                    .substringBefore('_')
                    .filter(Char::isLetterOrDigit)
                    .lowercase() to it.number
            }
    private val supertypeNumbers =
        SuperType
            .values()
            .filter { it != SuperType.UNRECOGNIZED }
            .associate { it.name.substringBefore('_') to it.number }

    fun run(
        game: Game,
        bridge: GameBridge,
        matchId: String,
        gameStateId: Int,
    ): GsmSnapshot {
        val seats =
            bridge.seatIds.map { it.value }.mapNotNull { seatNum ->
                val player = bridge.getPlayer(SeatId(seatNum)) ?: return@mapNotNull null
                SeatSnapshot(
                    seatId = SeatId(seatNum),
                    teamId = bridge.seating.teamIdOf(SeatId(seatNum)),
                    life = player.life,
                    eliminated = player.hasLost(),
                    startingLife = player.startingLife,
                    maxHandSize = if (player.isUnlimitedHandSize) Int.MAX_VALUE else player.maxHandSize,
                    handLimitSources = handLimitSources(game, player),
                    speed = player.speed,
                    ringBearer = player.ringBearer?.takeIf { it.isInPlay && it.controller == player }?.let { ForgeCardId(it.id) },
                    dungeon = DungeonSnapshot.capture(player, bridge),
                    designations = SeatDesignationRules.designationsOf(player),
                    // Forge still names an eliminated monarch when the next player can't become the monarch.
                    isMonarch = player.isMonarch && !player.hasLost(),
                    manaPool = ManaSnapshotCapture.capturePool(player, bridge),
                    forgeCounters = if (bridge.engineSettings.publishForgeCounters) ForgeCounterSnapshot.capture(player) else emptyList(),
                    controllingSeat = player.controllingPlayer?.takeIf { player.isControlled }?.let(bridge::seatOf),
                    companion =
                        CompanionAction.chosenCard(player)?.let { source ->
                            val fid = ForgeCardId(source.id)
                            bridge.getOrAllocInstanceId(fid)
                            CompanionSnapshot(
                                card = captureBoundCard(source, game, bridge),
                                originalInstanceId =
                                    bridge
                                        .projectionIdentities()
                                        .instanceIdToKey
                                        .filterValues { it == fid }
                                        .keys
                                        .minOf { it.value },
                                available =
                                    player
                                        .getCardsIn(
                                            ForgeZoneType.Command,
                                        ).any { it.id == source.id && isSnapshotVisibleCard(it) },
                            )
                        },
                )
            }
        val zones = captureZones(game, bridge)
        val objects = captureObjects(game, bridge, zones)
        val boundCards = bindCards(objects, bridge)
        val phase = capturePhase(game, bridge)
        val stack = captureStack(game, bridge)
        val abilityWordEntries = computeAbilityWordEntries(game, bridge)
        val pendingTriggers = PendingTriggerCapture.run(game, bridge)
        // Day/Night state. `Game.getDayTime()` is null=neither, false=Day, true=Night.
        // APSC reads from `playerTurn` (turn-owner) since the spell-count tally is
        // owned by that player; priority can shift mid-turn but the tally doesn't.
        val dayTime: Boolean? = game.dayTime
        val activePlayerSpellsCastThisTurn: Int = game.phaseHandler.playerTurn?.spellsCastThisTurn ?: 0
        return GsmSnapshot.forTest(
            matchId = matchId,
            gameStateId = gameStateId,
            seats = seats,
            zones = zones,
            boundCards = boundCards,
            phase = phase,
            stack = stack,
            abilityWordEntries = abilityWordEntries,
            pendingTriggers = pendingTriggers,
            capturedAt =
                CaptureMarker(
                    gsIdBeforeCapture = -1,
                    wallClockMs = System.currentTimeMillis(),
                ),
            dayTime = dayTime,
            activePlayerSpellsCastThisTurn = activePlayerSpellsCastThisTurn,
        )
    }

    private fun handLimitSources(
        game: Game,
        player: Player,
    ): Set<ForgeCardId> {
        val applied =
            game.staticEffects.effects.filter {
                player in it.affectedPlayers && (it.getParam("SetMaxHandSize") != null || it.getParam("RaiseMaxHandSize") != null)
            }
        if (player.isUnlimitedHandSize) {
            return applied
                .filter { it.getParam("SetMaxHandSize") == "Unlimited" && it.source.isInPlay }
                .mapTo(linkedSetOf()) { ForgeCardId(it.source.id) }
        }

        // Forge exposes the resulting maximum, not the value contributed by each layer.
        // Bind the finite result only to a lone, fixed battlefield rule.
        val rule = applied.singleOrNull() ?: return emptySet()
        val maximum = rule.getParam("SetMaxHandSize")
        val adjustment = rule.getParam("RaiseMaxHandSize")
        val amount = maximum ?: adjustment
        if (!rule.source.isInPlay || (maximum != null && adjustment != null) || amount?.toIntOrNull() == null) {
            return emptySet()
        }
        return setOf(ForgeCardId(rule.source.id))
    }

    /** Capture one transient card that is not yet reachable from a Forge zone. */
    internal fun captureBoundCard(
        card: Card,
        game: Game,
        bridge: GameBridge,
    ): BoundCard {
        val forgeId = ForgeCardId(card.id)
        val snapshot = captureCard(card, game.phaseHandler?.combat, bridge, PreparedLinkage.from(game))
        return bindCards(mapOf(forgeId to snapshot), bridge).getValue(forgeId)
    }

    /**
     * Pair every [CardSnapshot] with its static [leyline.game.data.CardData]
     * plus pre-resolved consumer queries (alt-cost rows, Mobilize/Decayed cleanup,
     * parent linkage, designations) so mappers don't re-call
     * `bridge.cardRepository.*` per consumer site.
     *
     * `data == null` for cards whose [CardSnapshot.grpId] has no DB row
     * (`EFFECT` pieces with grpId=0; tokens or unknown identities that the
     * resolver couldn't bind). [BoundCard.altCosts] is empty for those.
     */
    private fun bindCards(
        objects: Map<ForgeCardId, CardSnapshot>,
        bridge: GameBridge,
    ): Map<ForgeCardId, BoundCard> {
        val repo = bridge.cardRepository
        val out = linkedMapOf<ForgeCardId, BoundCard>()
        for ((fid, snap) in objects) {
            val data = if (snap.grpId > 0) repo.findByGrpId(snap.grpId) else null
            val altCosts = BoundCard.bindAltCosts(data, repo)
            val mobilizeCleanup = BoundCard.bindMobilizeCleanup(data, altCosts, repo)
            val decayedCleanup = BoundCard.bindDecayedCleanup(data, repo)
            val parentLinkage = bindParentLinkage(snap)
            val linkedFaces = BoundCard.bindLinkedFaces(data, repo)
            val designations =
                DesignationSet(
                    prepared = snap.preparedRole,
                    plotted = snap.plottedRole,
                    isSaddled = snap.isSaddled,
                    isSuspected = snap.isSuspected,
                    isSolved = snap.isSolved,
                    foretold = snap.isForetold,
                    isCommander = snap.isCommander,
                    commanderTax = snap.commanderTax,
                    commanderColorIdentity = snap.commanderColorIdentity,
                    isLeftDoorUnlocked = snap.isLeftDoorUnlocked,
                    isRightDoorUnlocked = snap.isRightDoorUnlocked,
                )
            out[fid] = BoundCard(fid, snap, data, altCosts, mobilizeCleanup, decayedCleanup, parentLinkage, designations, linkedFaces)
        }
        return out
    }

    /**
     * Collapse the parent-link instanceIds on [snap] into a single
     * [ParentLinkage] case, in this order: prepared copy, attachment, copy
     * awaiting cast. Returns null when the card has none. Prepared-copy wins
     * over attachment — the protocol semantic for "prepared exile copy that's
     * also attached" is unspecified either way; preferring the prepared
     * linkage keeps the cast-from-exile shape intact for the client.
     */
    private fun bindParentLinkage(snap: CardSnapshot): ParentLinkage? {
        if (snap.preparedRole is PreparedRole.Copy) {
            snap.preparedCopySourceInstanceId?.let { return ParentLinkage.PreparedCopy(it) }
        }
        snap.attachedToInstanceId?.let { return ParentLinkage.AttachedTo(it) }
        snap.awaitingCastParentInstanceId?.let { return ParentLinkage.AwaitingCast(it) }
        return null
    }

    /**
     * Resolve the other face's grpId for DFC cards. Returns 0 for non-DFC.
     *
     * Scope: **transform DFCs + meld pairs only** — Forge's `Card.isDoubleFaced`
     * predicate is `isTransformable() || isMeldable()`. MDFC, Adventure, Split,
     * Flip, Saga, Battle, and Room cards do NOT enter this branch; their grpId
     * resolution goes through [GrpIdResolver]'s primary/any-face fallback chain.
     *
     * Back-face cards (Luminous Phantom, Waildrifter, etc.) have `IsPrimaryCard=0`
     * in the Arena DB, so [findGrpIdByName]'s primary-only filter misses them.
     * Fall back to [findGrpIdByNameAnyFace] which lifts that filter.
     *
     * Visible for tests that pin the back-face fallback at the projection
     * boundary. Production callers go through [bindCards].
     */
    @VisibleForTesting
    internal fun resolveOthersideGrpId(
        card: Card,
        cards: CardRepository,
        permanentCopy: PermanentCopy? = null,
        printing: Int? = null,
    ): Int {
        if (!card.isDoubleFaced) return 0
        val onBack = if (permanentCopy != null) card.isBackSide else card.currentState.stateName == forge.card.CardStateName.Backside
        val otherStateName =
            if (onBack) {
                forge.card.CardStateName.Original
            } else {
                forge.card.CardStateName.Backside
            }
        val otherState =
            (if (permanentCopy != null) card.getOriginalState(otherStateName) else card.getState(otherStateName)) ?: return 0
        if (printing != null && (permanentCopy != null || !card.isCloned)) {
            if (onBack) return printing
            cards.findLinkedFaceByName(printing, otherState.name)?.let { return it }
        }
        return cards.findGrpIdByName(otherState.name)
            ?: cards.findGrpIdByNameAnyFace(otherState.name)
            ?: 0
    }

    // --- Phase And Stack Capture ---

    /**
     * A player controlling the card's controller sees hidden-zone information that player
     * sees (CR 723.4), such as their hand and a top library card they may look at.
     */
    private fun seesThroughControlledPlayer(
        card: Card,
        viewer: Player,
    ): Boolean {
        val controlled = card.controller ?: return false
        if (!controlled.isControlled || controlled.controllingPlayer != viewer) return false
        val zone = card.zone?.zoneType ?: return false
        return zone in CONTROLLED_VIEW_ZONES && card.view.canBeShownTo(controlled.view)
    }

    private val CONTROLLED_VIEW_ZONES = setOf(ForgeZoneType.Hand, ForgeZoneType.Library, ForgeZoneType.Exile)

    /**
     * Snapshot turn/phase/priority state from [game.phaseHandler].
     * [PhaseType] is a Forge enum value; safe to hold as immutable data.
     */
    private fun capturePhase(
        game: Game,
        bridge: GameBridge,
    ): PhaseSnapshot {
        val handler = game.phaseHandler
        return PhaseSnapshot(
            turn = handler.turn.coerceAtLeast(1),
            activePlayer = bridge.seatOf(handler.playerTurn) ?: SeatId(1),
            priorityPlayer = handler.priorityPlayer?.let { bridge.seatOf(it) ?: SeatId(1) },
            phase = handler.phase,
            combatNumber = handler.numCombat,
            next = handler.nextPhase(),
            activePlayers = if (handler.playerTurn == null) emptySet() else handler.activePlayers.mapNotNull(bridge::seatOf).toSet(),
        )
    }

    /**
     * Snapshot stack entries from [game.getStack()].
     *
     * Each entry captures the source card ID, owner/controller seats, and a pre-resolved
     * grpId so that [leyline.game.mapping.ZoneMapper.addStackAbilitiesFromSnapshot] never
     * needs a live Forge reference.
     */
    private fun captureStack(
        game: Game,
        bridge: GameBridge,
    ): StackSnapshot {
        val stack = game.getStack()
        val pending = capturePending(bridge)
        if (stack.isEmpty) return StackSnapshot(emptyList(), pending = pending)
        val entries = mutableListOf<StackEntry>()
        for (entry in stack) {
            val sourceCard = entry.sourceCard ?: continue
            val fid = ForgeCardId(sourceCard.id)
            val controller = entry.activatingPlayer
            val ownerSeat = bridge.seatOf(sourceCard.owner) ?: SeatId(1)
            val controllerSeat = bridge.seatOf(controller) ?: ownerSeat
            val isSpeed = PlayerSpeedTrigger.matches(entry.spellAbility.trigger)
            val sourceCardGrpId = if (isSpeed) ObjectMapper.TRIGGER_HOLDER_GRP_ID else resolveStackSourceCardGrpId(sourceCard, bridge)
            val runtimeTriggerId = entry.spellAbility.trigger?.id ?: 0
            val grpId =
                if (isSpeed) {
                    PlayerSpeedTrigger.GRP_ID
                } else {
                    StackAbilityGrpIdResolver.resolveEntryAbilityGrpId(entry.spellAbility, sourceCard, sourceCardGrpId, bridge)
                }
            val targets = entry.targetChoices?.targetCards?.map { ForgeCardId(it.id) } ?: emptyList()
            entries.add(
                StackEntry(
                    forgeCardId = fid,
                    controller = controllerSeat,
                    owner = ownerSeat,
                    grpId = grpId,
                    sourceCardGrpId = sourceCardGrpId,
                    isSpell = entry.isSpell,
                    isActivatedAbility = entry.spellAbility.isActivatedAbility,
                    targets = targets,
                    targetGroups =
                        TargetGroupShapes.groups(
                            entry.spellAbility,
                            seatOf = { bridge.seatOf(it)?.value },
                            identityOf = { bridge.resolveAbilityIdentity(sourceCard, it) },
                        ),
                    forgeAbilityId = entry.spellAbility?.id ?: 0,
                    runtimeTriggerId = runtimeTriggerId,
                    effectSourceForgeCardId = sourceCard.effectSource?.let { ForgeCardId(it.id) },
                    sourceTriggerHolderId = FrameIdResolver.speedTriggerHolderIid(ownerSeat).takeIf { isSpeed },
                    predictedDamage = PredictedDamage.of(entry.spellAbility, entry.isSpell, grpId, sourceCardGrpId, bridge.cardRepository),
                ),
            )
        }
        // A resolving effect can put a spell above itself while it still owns the next choice.
        val resolvingAbilityId = stack.resolvingAbility?.id
        // An ordered trigger leaves Pending once Forge puts it on the stack.
        val placed = entries.mapTo(HashSet()) { it.forgeAbilityId }
        return StackSnapshot(
            entries,
            entries.firstOrNull { it.forgeAbilityId == resolvingAbilityId },
            pending.filterNot { it.forgeAbilityId in placed },
        )
    }

    /** The triggered abilities each seat has ordered or is ordering and Forge has not yet placed; no targets yet. */
    private fun capturePending(bridge: GameBridge): List<StackEntry> =
        bridge.allSeatIds().flatMap { seat ->
            bridge.promptBridge(SeatId(seat)).orderingTriggers.mapNotNull { sa ->
                val sourceCard = sa.hostCard ?: return@mapNotNull null
                val ownerSeat = bridge.seatOf(sourceCard.owner) ?: SeatId(1)
                val isSpeed = PlayerSpeedTrigger.matches(sa.trigger)
                val sourceCardGrpId = if (isSpeed) ObjectMapper.TRIGGER_HOLDER_GRP_ID else resolveStackSourceCardGrpId(sourceCard, bridge)
                StackEntry(
                    forgeCardId = ForgeCardId(sourceCard.id),
                    controller = bridge.seatOf(sa.activatingPlayer ?: sourceCard.controller) ?: ownerSeat,
                    owner = ownerSeat,
                    grpId =
                        bridge.resolveAbilityIdentity(sourceCard, sa)?.abilityGrpId?.takeIf { it != 0 }
                            ?: StackAbilityGrpIdResolver.resolveEntryAbilityGrpId(sa, sourceCard, sourceCardGrpId, bridge),
                    sourceCardGrpId = sourceCardGrpId,
                    isSpell = false,
                    targets = emptyList(),
                    forgeAbilityId = sa.id,
                    runtimeTriggerId = sa.trigger?.id ?: 0,
                    sourceTriggerHolderId = FrameIdResolver.speedTriggerHolderIid(ownerSeat).takeIf { isSpeed },
                )
            }
        }

    private fun resolveStackSourceCardGrpId(
        sourceCard: Card,
        bridge: GameBridge,
    ): Int =
        EmblemSnapshot.rulesEmblemSourceGrpId(sourceCard)
            ?: bridge.resolveGrpId(sourceCard).takeIf { it != 0 }
            ?: sourceCard.effectSource?.let(bridge::resolveGrpId)?.takeIf { it != 0 }
            ?: 0

    private fun captureZones(
        game: Game,
        bridge: GameBridge,
    ): Map<Int, ZoneSnapshot> {
        val result = linkedMapOf<Int, ZoneSnapshot>()
        for (seatNum in bridge.seatIds.map { it.value }) {
            val player = bridge.getPlayer(SeatId(seatNum)) ?: continue
            capturePlayerZone(player, seatNum, ForgeZoneType.Hand, result)
            capturePlayerZone(player, seatNum, ForgeZoneType.Library, result)
            capturePlayerZone(player, seatNum, ForgeZoneType.Graveyard, result)
            capturePlayerZone(player, seatNum, ForgeZoneType.Sideboard, result)
        }
        captureSharedZone(game, bridge, ForgeZoneType.Battlefield, result)
        captureSharedZone(game, bridge, ForgeZoneType.Stack, result)
        result[ZoneIds.SUPPRESSED] = MutateSnapshotSupport.captureMergedZone(game, bridge)
        captureSharedZone(game, bridge, ForgeZoneType.Exile, result)
        captureSharedZone(game, bridge, ForgeZoneType.Command, result)
        for (player in game.players) {
            val companion = CompanionAction.chosenCard(player) ?: continue
            val fid = ForgeCardId(companion.id)
            if (fid !in result[ZoneIds.COMMAND]?.contents.orEmpty()) continue
            val sideboard = ZoneIds.sideboardOf(bridge.seatOf(player)!!.value)
            result[sideboard] = result.getValue(sideboard).let { it.copy(contents = it.contents + fid) }
            result[ZoneIds.COMMAND] = result.getValue(ZoneIds.COMMAND).let { it.copy(contents = it.contents - fid) }
        }
        return result
    }

    private fun capturePlayerZone(
        player: forge.game.player.Player,
        seatNum: Int,
        fz: ForgeZoneType,
        out: MutableMap<Int, ZoneSnapshot>,
    ) {
        val zone = player.getZone(fz) ?: return
        val arenaZoneId = playerZoneId(seatNum, fz) ?: return
        val arenaType = arenaTypeFor(fz)
        val visibility = visibilityFor(fz)
        out[arenaZoneId] =
            ZoneSnapshot(
                id = arenaZoneId,
                type = arenaType,
                owner = SeatId(seatNum),
                visibility = visibility,
                contents = zone.cards.filter(::isSnapshotVisibleCard).map { ForgeCardId(it.id) },
            )
    }

    private fun captureSharedZone(
        game: Game,
        bridge: GameBridge,
        fz: ForgeZoneType,
        out: MutableMap<Int, ZoneSnapshot>,
    ) {
        val arenaZoneId = sharedZoneId(fz) ?: return
        val arenaType = arenaTypeFor(fz)
        out[arenaZoneId] =
            ZoneSnapshot(
                id = arenaZoneId,
                type = arenaType,
                owner = null,
                visibility = Visibility.Public,
                contents = sharedZoneCards(game, bridge, fz).filter(::isSnapshotVisibleCard).map { ForgeCardId(it.id) },
            )
    }

    /**
     * Cards in a shared zone, phased-out ones included. Forge drops a player who lost from
     * [Game.getPlayers] before the game ends; in a two-player game their objects stay where they are
     * through the game-over states (CR 104.2a, 800.4a applies only to multiplayer). The battlefield and
     * exile, where a prepared permanent's copy waits, are read across every registered player; the
     * command zone and the stack read the remaining players, as during play. Exile adds a card copy
     * waiting to be cast, which Forge keeps off the zone's card list as a token.
     */
    private fun sharedZoneCards(
        game: Game,
        bridge: GameBridge,
        fz: ForgeZoneType,
    ): List<Card> =
        if (fz == ForgeZoneType.Battlefield) {
            game.registeredPlayers.flatMap { it.getCardsIn(fz, false) }
        } else if (fz == ForgeZoneType.Exile) {
            val listed = game.registeredPlayers.flatMap { it.getCardsIn(fz, false) }
            val copy = bridge.copyAwaitingCast?.takeIf { it.isInZone(fz) && it !in listed }
            if (copy == null) listed else listed + copy
        } else if (fz == ForgeZoneType.Stack) {
            stackZoneCards(game)
        } else {
            game.getCardsIncludePhasingIn(fz).toList()
        }

    /**
     * The stack zone's cards, with every spell Forge's stack holds. Forge models a prepared
     * spell's copy as a token, and its token rule takes the cast copy off the stack zone's card
     * list while the spell stays on the stack and resolves; the copy still names the stack as
     * its zone.
     */
    private fun stackZoneCards(game: Game): List<Card> {
        val listed = game.getCardsIncludePhasingIn(ForgeZoneType.Stack).toList()
        val listedIds = listed.mapTo(HashSet()) { it.id }
        val held =
            game.stack
                .filter { it.isSpell }
                .mapNotNull { it.sourceCard }
                .filter { it.id !in listedIds && it.isInZone(ForgeZoneType.Stack) }
        return if (held.isEmpty()) listed else listed + held
    }

    /** Forge effect helpers model delayed/resolution machinery, not client-visible cards. */
    internal fun isSnapshotVisibleCard(card: Card): Boolean =
        card.isEmblem || EmblemSnapshot.isRulesEmblem(card) || !card.isImmutable() || card.getEffectSource() == null

    // --- Object Capture ---

    /**
     * Build [CardSnapshot] for every card referenced by any captured zone.
     *
     * Cards appearing in multiple zones (shouldn't happen in practice but safe to handle)
     * are captured once — first zone wins.
     */
    private fun captureObjects(
        game: Game,
        bridge: GameBridge,
        zones: Map<Int, ZoneSnapshot>,
    ): Map<ForgeCardId, CardSnapshot> {
        val combat = game.phaseHandler?.combat
        val liveZoneCards = liveZoneCardsByZoneAndId(game, bridge)
        // Pre-pass: walk the live battlefield once, build the prepared linkage in
        // both directions:
        //   sourceToCopy: source ForgeCardId → copy ForgeCardId
        //   copyToSource: copy ForgeCardId  → source ForgeCardId
        // Concentrates the source/copy lookup at one site so per-card snapshotting
        // doesn't re-read `Card.prepared.firstRemembered` and risk diverging from
        // this map. Stays identity-stable across Forge's `Card.id` reallocation on
        // cast (the source's `firstRemembered` always points at Forge's current
        // copy Card object, which matches whatever the Copy snapshot will see).
        val linkage = PreparedLinkage.from(game)
        val seen = linkedMapOf<ForgeCardId, CardSnapshot>()
        for (zone in zones.values) {
            for (fid in zone.contents) {
                if (fid in seen) continue
                val card = bridge.findCard(fid) ?: liveZoneCards[zone.id to fid] ?: continue
                seen[fid] = captureCard(card, combat, bridge, linkage)
            }
        }
        return seen
    }

    private fun liveZoneCardsByZoneAndId(
        game: Game,
        bridge: GameBridge,
    ): Map<Pair<Int, ForgeCardId>, Card> {
        val cards = linkedMapOf<Pair<Int, ForgeCardId>, Card>()
        for (seatNum in bridge.seatIds.map { it.value }) {
            val player = bridge.getPlayer(SeatId(seatNum)) ?: continue
            for (zoneType in listOf(ForgeZoneType.Hand, ForgeZoneType.Library, ForgeZoneType.Graveyard, ForgeZoneType.Sideboard)) {
                val zoneId = playerZoneId(seatNum, zoneType) ?: continue
                player.getZone(zoneType)?.cards?.forEach { cards[zoneId to ForgeCardId(it.id)] = it }
            }
        }
        cards.putAll(MutateSnapshotSupport.liveCardsByZoneId(game, bridge))
        val sharedZoneTypes =
            listOf(
                ForgeZoneType.Battlefield,
                ForgeZoneType.Stack,
                ForgeZoneType.Exile,
                ForgeZoneType.Command,
            )
        for (zoneType in sharedZoneTypes) {
            val zoneId = sharedZoneId(zoneType) ?: continue
            sharedZoneCards(game, bridge, zoneType).forEach { cards[zoneId to ForgeCardId(it.id)] = it }
        }
        return cards
    }

    private fun captureActivationOccurrences(
        card: Card,
        bridge: GameBridge,
    ): Map<SeatId, List<ActivatedAbilityOccurrence>> {
        if (card.isFaceDown || card.spellAbilities.none { it.isActivatedAbility && !it.isManaAbility() }) return emptyMap()
        val originalPlayers = card.allSpellAbilities.associateWith { it.activatingPlayer }
        val dataLookup: (Card) -> CardData? = { source ->
            bridge.cardRepository.findByGrpId(bridge.resolveGrpId(source, bridge.instanceId(source)))
        }
        val registryLookup: (Card, CardData?) -> AbilityRegistry? = bridge::abilityRegistryFor
        try {
            return card.game.registeredPlayers
                .mapNotNull { player ->
                    val seat = bridge.seatOf(player) ?: return@mapNotNull null
                    if (card.isInZone(ForgeZoneType.Library) &&
                        card.game.players.none { card in it.getZone(ForgeZoneType.Library).getCardsPlayerCanActivate(player) }
                    ) {
                        return@mapNotNull null
                    }
                    val abilities = getNonManaActivatedAbilities(card, player)
                    if (abilities.size < 2) return@mapNotNull null
                    val seen = mutableSetOf<Pair<Int, Int?>>()
                    val occurrences =
                        abilities.mapIndexed { index, ability ->
                            val identity =
                                AbilityRegistry.resolveActivated(
                                    card,
                                    ability,
                                    dataLookup,
                                    registryLookup,
                                    missingRowLedger = bridge.abilityIdentities.ledger,
                                )
                            val first =
                                seen.add(
                                    AbilityRegistry.activationOfferGrpId(ability, identity.abilityGrpId) to identity.uniqueAbilityId,
                                )
                            // A repeated resolved identity needs its own handle: generated alternative costs, and
                            // equal grants from several copies of one static (two Puresteel Paladins' equip {0}).
                            ActivatedAbilityOccurrence(
                                index,
                                identity.definition.definitionId,
                                identity.abilityGrpId,
                                identity.uniqueAbilityId,
                                isAlternative = !first && (!ability.isBasicSpell || identity.abilityGrpId != 0),
                            )
                        }
                    if (occurrences.none { it.isAlternative }) null else seat to occurrences
                }.toMap()
        } finally {
            originalPlayers.forEach { (ability, player) -> ability.setActivatingPlayer(player) }
        }
    }

    /**
     * Read all live Forge [Card] fields and pack them into an immutable [CardSnapshot].
     *
     * This is the single point where Forge Card reads occur for the ObjectMapper path.
     * [bridge] is needed to resolve instance IDs for combat targets/blockers.
     * [bridge] resolves Forge players to protocol seats for combat target player IDs.
     *
     * Keep this in small pieces. As one function it compiled to a 33 KB Wasm body in the browser build,
     * which Safari 18's optimizing tier failed to run (it threw `RangeError: Maximum call stack size exceeded`).
     */
    @Suppress("LongMethod", "CyclomaticComplexMethod") // Mostly the CardSnapshot field list.
    private fun captureCard(
        card: Card,
        combat: forge.game.combat.Combat?,
        bridge: GameBridge,
        preparedLinkage: PreparedLinkage,
    ): CardSnapshot {
        val identity = captureIdentity(card, combat, bridge, preparedLinkage)
        val links = captureLinks(card, identity.preparedRole, bridge)
        val shape = captureShape(card, identity, bridge)
        val details = captureDetails(card, identity, shape.isRoom, bridge)
        return CardSnapshot(
            forgeCardId = ForgeCardId(card.id),
            name = identity.resolvedName,
            activationOccurrences = details.activationOccurrences,
            grpId = identity.grpId,
            owner = links.ownerSeat,
            controller = links.controllerSeat,
            battleProtectorSeatId = details.battleProtectorSeatId,
            mayLookSeatIds = links.mayLookSeatIds,
            isProjectable = details.isProjectable,
            emblem = identity.emblem,
            basicLandManaAbilityGrpId = details.basicLandManaAbilityGrpId,
            liveBasicLandManaAbilityGrpIds = shape.liveBasicLandManaAbilityGrpIds,
            landTypesRemoveIntrinsicAbilities = identity.onBf && card.hasRemoveIntrinsic(),
            effectSourceForgeCardId = card.effectSource?.let { ForgeCardId(it.id) },
            hasParadigmKeyword = card.hasKeyword("Paradigm"),
            imprintedCardIds = details.imprintedCardIds,
            isLand = shape.isLand,
            isAdventureCard = shape.isAdventureCard,
            isOmenCard = shape.isOmenCard,
            isRoom = shape.isRoom,
            roomState = details.roomState,
            isSaga = card.isSaga,
            hasManaAbilities = shape.hasManaAbilities,
            manaProductionColors = shape.manaProductionColors,
            chosenType = shape.chosenType,
            chosenName = details.chosenName,
            chosenColorIds = shape.chosenColorIds,
            hasNonManaActivatedAbilities = shape.hasNonManaActivatedAbilities,
            isOnBattlefield = identity.onBf,
            renamedTitleId = identity.renamedTitleId,
            permanentCopy = identity.permanentCopy,
            abilityRemovals = shape.abilityRemovals,
            isPhasedOut = card.isPhasedOut,
            // Face-down exile inspection retains catalog P/T instead of the live 2/2 stencil.
            netPower = if (identity.type.isCreature && !identity.isFaceDownInExile) card.netPower else null,
            netToughness = if (identity.type.isCreature && !identity.isFaceDownInExile) card.netToughness else null,
            tapped = if (identity.onBf) card.isTapped else false,
            hasSickness = identity.onBf && identity.type.isCreature && card.hasSickness(),
            damage = if (identity.onBf && identity.type.isCreature) card.damage else 0,
            forgeCounters = details.forgeCounters,
            currentLoyalty = if (identity.onBf && identity.type.isPlaneswalker) card.currentLoyalty else 0,
            loyaltyActivationsRemaining = details.loyaltyActivationsRemaining,
            isOnAdventure = card.isOnAdventure,
            endOfTurnLeavePlay = card.isToken && card.hasSVar("EndOfTurnLeavePlay"),
            grantedCastAbilityGrpId = details.grantedCastAbilityGrpId,
            evokePaid =
                (identity.onBf || card.isInZone(ForgeZoneType.Stack)) &&
                    card.castSA?.isEvoke == true,
            isToken = card.isToken,
            isCopyToken = card.gamePieceType == forge.card.GamePieceType.COPIED_SPELL || identity.copyToken,
            liveColorNumbers = details.liveColorNumbers,
            tokenSourceCardGrpId = links.tokenSourceCardGrpId,
            tokenParentAbilityInstanceId = links.tokenParentAbilityInstanceId,
            attachedToInstanceId = identity.attachedToInstanceId,
            preparedCopySourceInstanceId = identity.preparedCopySourceInstanceId,
            awaitingCastParentInstanceId = identity.awaitingCastParentInstanceId,
            liveCardTypeNumbers = identity.liveTypeNumbers,
            hasLiveTypeLine = identity.hasLiveTypeLine,
            liveSupertypeNumbers = details.liveSupertypeNumbers,
            liveSubtypeNumbers = details.liveSubtypeNumbers,
            isDoubleFaced = card.isDoubleFaced,
            othersideGrpId = identity.othersideGrpId,
            currentStateNameIsBackside = identity.currentStateNameIsBackside,
            combatRole = identity.combatRole,
            preparedRole = identity.preparedRole,
            plottedRole = details.plottedRole,
            isSaddled = identity.onBf && card.isSaddled,
            isSuspected = identity.onBf && card.isSuspected,
            isSolved = identity.onBf && card.isSolved,
            classLevel = if (identity.onBf && !card.isFaceDown && card.isClassCard) card.classLevel else null,
            isForetold = details.isForetold,
            isFaceDownInExile = identity.isFaceDownInExile,
            faceDownKind = details.faceDownKind,
            isFaceDown = card.isFaceDown,
            isCommander = card.isCommander,
            commanderTax = details.commanderTax,
            commanderColorIdentity = details.commanderColorIdentity,
            isLeftDoorUnlocked = details.isLeftDoorUnlocked,
            isRightDoorUnlocked = details.isRightDoorUnlocked,
            mergedToInstanceId = identity.mergedState.targetInstanceId,
            mergedComponentAbilityGrpIds = identity.mergedState.componentAbilityGrpIds,
            mergedComponentAbilityOriginalCardGrpIds = identity.mergedState.componentAbilityOriginalCardGrpIds,
            isMergedPermanent = identity.mergedState.isMergedPermanent,
            isTopMergedComponent = identity.mergedState.isTopComponent,
        )
    }

    private fun captureIdentity(
        card: Card,
        combat: forge.game.combat.Combat?,
        bridge: GameBridge,
        preparedLinkage: PreparedLinkage,
    ): CardIdentity {
        val onBf = card.isInZone(ForgeZoneType.Battlefield)
        // Exile inspection uses original characteristics; viewer projection hides
        // that identity from seats without Forge's inspection permission.
        val isFaceDownInExile = card.isFaceDown && card.isInZone(ForgeZoneType.Exile)
        val originalState =
            if (isFaceDownInExile) card.getOriginalState(forge.card.CardStateName.Original) else null
        val type = originalState?.type ?: card.type
        val resolvedName = originalState?.name?.takeIf { it.isNotEmpty() } ?: card.name
        val renamedTitleId =
            resolvedName
                .takeIf { onBf && card.hasNameOverwrite() }
                ?.let(bridge.cardRepository::findTitleIdForOverwrittenName)

        // Tokens can start with a chosen subtype or copy exceptions without a type-changing effect.
        val copyToken = card.isToken && card.copiedPermanent != null
        val hasLiveTypeLine =
            card.isFaceDown ||
                card.isCloned ||
                card.isBestowed ||
                (onBf && (card.isToken || card.changedCardTypes.iterator().hasNext()))
        val liveTypeNumbers =
            type.coreTypes
                .mapNotNull { coreTypeToProto[it] }
                .sortedBy { it.number }
                .map { it.number }

        // Combat role — only for battlefield creatures
        val combatRole: CombatRole? =
            if (combat != null && onBf && type.isCreature) {
                resolveCombatRole(card, combat, bridge)
            } else {
                null
            }

        // Attachment — pre-resolve the parent instanceId here so ObjectMapper
        // doesn't need bridge access at projection time.
        val attachedToInstanceId =
            card.attachedTo?.let(bridge::instanceId)
        val mergedState = MutateSnapshotSupport.mergedState(card, bridge, bridge.cardRepository)

        val ownForgeId = ForgeCardId(card.id)
        val preparedRole = resolvePreparedRole(card, onBf, ownForgeId, preparedLinkage)
        val preparedCopySourceInstanceId =
            (preparedRole as? PreparedRole.Copy)?.sourceForgeCardId?.let {
                bridge.getOrAllocInstanceId(it).value
            }
        val awaitingCastParentInstanceId =
            card.takeIf { it === bridge.copyAwaitingCast }?.game?.stack?.resolvingAbility?.takeIf { !it.isSpell }?.let {
                bridge.getOrAllocInstanceId(StackAbilityKey.of(it.id, ForgeCardId(it.hostCard.id))).value
            }

        // DFC fields — pre-resolve the other face's grpId here, so the
        // projection step ([ObjectMapper.buildFromSnapshot]) reads from
        // [CardSnapshot.othersideGrpId] without bridge access.
        val printing = bridge.deckPrintings[card]
        val permanentCopy = if (onBf) PermanentCopy.capture(card, bridge.cardRepository, printing) else null
        val othersideGrpId = resolveOthersideGrpId(card, bridge.cardRepository, permanentCopy, printing)
        val currentStateNameIsBackside =
            card.currentState?.stateName == forge.card.CardStateName.Backside

        // Before the instance lookup below: a later monarch's card takes the instance of the emblem already shown.
        val emblem = EmblemSnapshot.capture(card, bridge)

        // grpId — single resolution path. [GrpIdResolver] handles every case
        // (EFFECT → 0, tokens via registry/preparedCopy/copyPermanent/standard,
        // foretold via original-state name, regular via primary/any-face).
        val instanceId = bridge.getOrAllocInstanceId(ownForgeId).value
        val grpId =
            permanentCopy?.copiedGrpId?.value ?: bridge.resolveGrpId(card, instanceId)
        return CardIdentity(
            onBf = onBf,
            isFaceDownInExile = isFaceDownInExile,
            type = type,
            resolvedName = resolvedName,
            renamedTitleId = renamedTitleId,
            copyToken = copyToken,
            hasLiveTypeLine = hasLiveTypeLine,
            liveTypeNumbers = liveTypeNumbers,
            combatRole = combatRole,
            attachedToInstanceId = attachedToInstanceId,
            mergedState = mergedState,
            preparedRole = preparedRole,
            preparedCopySourceInstanceId = preparedCopySourceInstanceId,
            awaitingCastParentInstanceId = awaitingCastParentInstanceId,
            permanentCopy = permanentCopy,
            othersideGrpId = othersideGrpId,
            currentStateNameIsBackside = currentStateNameIsBackside,
            emblem = emblem,
            grpId = grpId,
        )
    }

    private fun captureLinks(
        card: Card,
        preparedRole: PreparedRole,
        bridge: GameBridge,
    ): CardLinks {
        val isEngineToken = card.isToken && preparedRole !is PreparedRole.Copy
        val tokenAbility = card.tokenSpawningAbility
        val tokenSourceCard = tokenAbility?.hostCard?.takeIf { isEngineToken && tokenAbility.isAbility }
        val tokenSourceCardGrpId =
            tokenSourceCard?.let { source ->
                val sourceIid = bridge.instanceId(source)
                bridge.resolveGrpId(source, sourceIid)
            } ?: 0
        val tokenParentAbilityInstanceId =
            if (isEngineToken) {
                bridge.tokenParentInstanceId(ForgeCardId(card.id)) ?: tokenParentInstanceId(card, tokenAbility, bridge) ?: 0
            } else {
                0
            }

        val ownerSeat = bridge.seatOf(card.owner) ?: SeatId(1)
        val controllerSeat = bridge.seatOf(card.controller) ?: ownerSeat
        val mayLookSeatIds =
            bridge.seatIds.filterTo(linkedSetOf()) { seatId ->
                bridge.getPlayer(seatId)?.let { card.mayPlayerLook(it) || seesThroughControlledPlayer(card, it) } == true
            }
        return CardLinks(
            tokenSourceCardGrpId = tokenSourceCardGrpId,
            tokenParentAbilityInstanceId = tokenParentAbilityInstanceId,
            ownerSeat = ownerSeat,
            controllerSeat = controllerSeat,
            mayLookSeatIds = mayLookSeatIds,
        )
    }

    private fun captureShape(
        card: Card,
        identity: CardIdentity,
        bridge: GameBridge,
    ): CardShape {
        val onBf = identity.onBf
        val type = identity.type
        val grpId = identity.grpId
        val mergedState = identity.mergedState
        // ActionMapper shape flags — read once here, not in the mapper.
        val isLand = type.isLand
        val isAdventureCard = card.isAdventureCard
        val isOmenCard =
            card.hasState(forge.card.CardStateName.Secondary) &&
                card.getState(forge.card.CardStateName.Secondary).type.hasSubtype("Omen")
        val isRoom = card.isRoom
        val manaAbilities = card.manaAbilities
        val liveBasicLandManaAbilityGrpIds =
            if (onBf) {
                if (isLand) manaAbilities.mapNotNull { BasicLandAbilities.byTypeDerivedManaAbility(card, it) }.distinct() else emptyList()
            } else {
                null
            }
        val manaProductionColors = ManaSnapshotCapture.captureProductionColors(card, onBf)
        val chosenType = card.chosenType.takeIf { onBf && it.isNotBlank() }
        val chosenColorIds =
            if (onBf && card.hasChosenColor()) {
                card.chosenColors.mapNotNull { StaticChoiceIds.colorIdForName(it) }
            } else {
                emptyList()
            }
        val hasNonManaActivatedAbilities =
            card.spellAbilities.any { sa ->
                sa.isActivatedAbility && !sa.isManaAbility()
            }

        // A face-down permanent's removals hide its grants but are never resolved against
        // printed rows, which would name the hidden card's abilities.
        val abilityRemovals =
            when {
                !onBf -> emptyList()
                card.isFaceDown -> AbilityRemoval.read(card)
                else ->
                    AbilityRemoval
                        .read(card)
                        .takeIf { it.isNotEmpty() }
                        ?.let { removals ->
                            val printedRows = bridge.cardProto.staticAbilityGrpIds(grpId) + mergedState.componentAbilityGrpIds
                            removals.map { it.resolvedAgainst(printedRows, bridge.cardRepository) }
                        }.orEmpty()
            }
        return CardShape(
            isLand = isLand,
            isAdventureCard = isAdventureCard,
            isOmenCard = isOmenCard,
            isRoom = isRoom,
            hasManaAbilities = manaAbilities.isNotEmpty(),
            liveBasicLandManaAbilityGrpIds = liveBasicLandManaAbilityGrpIds,
            manaProductionColors = manaProductionColors,
            chosenType = chosenType,
            chosenColorIds = chosenColorIds,
            hasNonManaActivatedAbilities = hasNonManaActivatedAbilities,
            abilityRemovals = abilityRemovals,
        )
    }

    @Suppress("CyclomaticComplexMethod") // One independent branch per attribute; see captureCard.
    private fun captureDetails(
        card: Card,
        identity: CardIdentity,
        isRoom: Boolean,
        bridge: GameBridge,
    ): CardDetails {
        val onBf = identity.onBf
        val type = identity.type
        val grpId = identity.grpId
        val emblem = identity.emblem
        val hasLiveTypeLine = identity.hasLiveTypeLine
        return CardDetails(
            activationOccurrences = captureActivationOccurrences(card, bridge),
            battleProtectorSeatId = if (onBf && card.isBattle) card.protectingPlayer?.let(bridge::seatOf) else null,
            isProjectable =
                emblem != null ||
                    card.gamePieceType == forge.card.GamePieceType.DUNGEON ||
                    card.gamePieceType == forge.card.GamePieceType.SCHEME ||
                    card.gamePieceType == forge.card.GamePieceType.CARD ||
                    card.gamePieceType == forge.card.GamePieceType.COPIED_SPELL ||
                    card.isToken,
            basicLandManaAbilityGrpId = BasicLandAbilities.byForgeSubtypeNames(type.subtypes) ?: 0,
            imprintedCardIds = if (onBf) card.imprintedCards.map { ForgeCardId(it.id) } else emptyList(),
            roomState = if (onBf && isRoom && !card.isFaceDown) RoomState.capture(card, grpId, bridge.cardRepository) else null,
            chosenName = if (onBf && !card.isFaceDown) card.namedCards.distinct().singleOrNull() else null,
            forgeCounters =
                if (bridge.engineSettings.publishForgeCounters && (onBf || !card.isFaceDown)) {
                    ForgeCounterSnapshot.capture(card)
                } else {
                    emptyList()
                },
            loyaltyActivationsRemaining =
                if (onBf && type.isPlaneswalker && !card.isPhasedOut) card.displayLoyaltyActivationsRemaining() else null,
            grantedCastAbilityGrpId = card.castSA?.let { bridge.abilityIdentities.grantedKeywordAbilityGrpId(it) },
            // Copy effects and unlocked doors can change colors without a color-changing layer.
            liveColorNumbers =
                if (onBf || card.isToken) {
                    WubrgColorMapping.cardColorNumbersFromMagicMask(card.color.color.toInt())
                } else {
                    null
                },
            liveSupertypeNumbers = if (hasLiveTypeLine) type.supertypes.mapNotNull { supertypeNumbers[it.name] } else emptyList(),
            liveSubtypeNumbers =
                if (hasLiveTypeLine) {
                    type.subtypes.mapNotNull {
                        subtypeNumbers[it.filter(Char::isLetterOrDigit).lowercase()]
                    }
                } else {
                    emptyList()
                },
            plottedRole = if (Plotted.isPlotted(card)) PlottedRole.Plotted else PlottedRole.None,
            isForetold = Foretell.isForetold(card),
            faceDownKind = FaceDown.kind(card),
            commanderTax = commanderTax(card),
            commanderColorIdentity = commanderColorIdentity(card),
            // Door state is meaningful only on battlefield rooms — Forge keeps
            // `unlockedRooms` populated on retired stack/limbo card states the
            // same way it keeps `isPrepared` / `isPlotted` lingering. Filter to
            // `onBf && card.isRoom` to anchor the Designation pAnn on the live
            // battlefield permanent.
            isLeftDoorUnlocked =
                onBf &&
                    card.isRoom &&
                    forge.card.CardStateName.LeftSplit in card.unlockedRooms,
            isRightDoorUnlocked =
                onBf &&
                    card.isRoom &&
                    forge.card.CardStateName.RightSplit in card.unlockedRooms,
        )
    }

    private fun commanderTax(card: Card): Int {
        if (!card.isCommander) return 0
        return card.owner.getCommanderCast(card.realCommander ?: card) * 2
    }

    /**
     * The stack object that resolves while a token is created: a spell, including through its sub-ability,
     * or the creating ability. An ability's ID is the one its TokenCreated row names. A spell's ID is read
     * before its move off the stack reallocates it, and projection state keeps that ID for the token's lifetime.
     */
    private fun tokenParentInstanceId(
        token: Card,
        spawningAbility: SpellAbility?,
        bridge: GameBridge,
    ): Int? {
        bridge.eventCollector?.tokenParentAbilityId(ForgeCardId(token.id))?.let { abilityId ->
            return bridge.getOrAllocInstanceId(StackAbilityKey.FromAbility(abilityId)).value
        }
        val root = spawningAbility?.rootAbility ?: return null
        return when {
            root.isSpell -> root.hostCard?.let { bridge.instanceId(it) }
            root.isAbility && root.id != 0 ->
                bridge.getOrAllocInstanceId(StackAbilityKey.FromAbility(root.id)).value
            else -> null
        }
    }

    private fun commanderColorIdentity(card: Card): List<Int> {
        if (!card.isCommander) return emptyList()
        val mask =
            card.rules.colorIdentity.color
                .toInt()
        return WubrgColorMapping.manaColorNumbersFromMagicMask(mask)
    }

    /**
     * Resolve the [PreparedRole] for [card]. Both Source and Copy directions read
     * from the same [linkage] map, so a card never disagrees with itself across the
     * Source/Copy boundary.
     */
    private fun resolvePreparedRole(
        card: Card,
        onBattlefield: Boolean,
        ownForgeId: ForgeCardId,
        linkage: PreparedLinkage,
    ): PreparedRole =
        when {
            onBattlefield && card.isPrepared -> {
                val copy = linkage.copyOf(ownForgeId)
                if (copy == null) {
                    // `setPrepared(eff)` is the last step of the AlterAttribute Prepared
                    // path in Forge, after `eff.addRemembered(prepared)`. An observable
                    // snapshot with `isPrepared==true` should always have
                    // `firstRemembered != null`. If we hit the null branch the engine
                    // was observed mid-effect — log and degrade to None so we don't
                    // anchor a Designation pAnn on a Source we can't link.
                    log.warn(
                        "isPrepared=true with firstRemembered=null for forgeId={} ({}); skipping Source role",
                        card.id,
                        card.name,
                    )
                    PreparedRole.None
                } else {
                    PreparedRole.Source(copy)
                }
            }
            PreparedSpell.isCopy(card) ->
                PreparedRole.Copy(linkage.sourceOf(ownForgeId))
            else -> PreparedRole.None
        }

    private fun resolveCombatRole(
        card: Card,
        combat: forge.game.combat.Combat,
        bridge: GameBridge,
    ): CombatRole? {
        if (combat.isAttacking(card)) {
            val defender = combat.getDefenderByAttacker(card)
            // Forge uses an unregistered card for an attacking band whose defender left combat.
            val defenderRemoved = defender is Card && defender.id < 0
            val targetInstanceId =
                when {
                    defender is Player -> bridge.seatOf(defender)?.value ?: 0
                    defender is Card && !defenderRemoved -> bridge.instanceId(defender)
                    else -> 0
                }
            return CombatRole.Attacker(
                targetInstanceId = targetInstanceId,
                isBlocked = combat.getBandOfAttacker(card)?.isBlocked(),
                defenderRemoved = defenderRemoved,
                attackerTimestamp = card.gameTimestamp,
            )
        }
        if (combat.isBlocking(card)) {
            val attackerIds =
                combat.getAttackersBlockedBy(card).map { atk ->
                    bridge.instanceId(atk)
                }
            return CombatRole.Blocker(attackerInstanceIds = attackerIds)
        }
        return null
    }

    // Delegate to the canonical mapping in ObjectMapper — single source of truth.
    private val coreTypeToProto get() = leyline.game.mapping.ObjectMapper.coreTypeToProto

    // --- Zone ID helpers (unchanged from before) ---

    private fun playerZoneId(
        seat: Int,
        fz: ForgeZoneType,
    ): Int? =
        when (fz) {
            ForgeZoneType.Hand -> ZoneIds.handOf(seat)
            ForgeZoneType.Library -> ZoneIds.libraryOf(seat)
            ForgeZoneType.Graveyard -> ZoneIds.graveyardOf(seat)
            ForgeZoneType.Sideboard -> ZoneIds.sideboardOf(seat)
            ForgeZoneType.Battlefield,
            ForgeZoneType.Exile,
            ForgeZoneType.Flashback,
            ForgeZoneType.Command,
            ForgeZoneType.Stack,
            ForgeZoneType.Ante,
            ForgeZoneType.Merged,
            ForgeZoneType.SchemeDeck,
            ForgeZoneType.PlanarDeck,
            ForgeZoneType.AttractionDeck,
            ForgeZoneType.Junkyard,
            ForgeZoneType.ContraptionDeck,
            ForgeZoneType.StickerSheets,
            ForgeZoneType.Subgame,
            ForgeZoneType.ExtraHand,
            ForgeZoneType.None,
            -> null
        }

    private fun sharedZoneId(fz: ForgeZoneType): Int? =
        when (fz) {
            ForgeZoneType.Battlefield -> ZoneIds.BATTLEFIELD
            ForgeZoneType.Stack -> ZoneIds.STACK
            ForgeZoneType.Merged -> ZoneIds.SUPPRESSED
            ForgeZoneType.Exile -> ZoneIds.EXILE
            ForgeZoneType.Command -> ZoneIds.COMMAND
            ForgeZoneType.Hand,
            ForgeZoneType.Library,
            ForgeZoneType.Graveyard,
            ForgeZoneType.Flashback,
            ForgeZoneType.Sideboard,
            ForgeZoneType.Ante,
            ForgeZoneType.SchemeDeck,
            ForgeZoneType.PlanarDeck,
            ForgeZoneType.AttractionDeck,
            ForgeZoneType.Junkyard,
            ForgeZoneType.ContraptionDeck,
            ForgeZoneType.StickerSheets,
            ForgeZoneType.Subgame,
            ForgeZoneType.ExtraHand,
            ForgeZoneType.None,
            -> null
        }

    private fun arenaTypeFor(fz: ForgeZoneType): ZoneType =
        when (fz) {
            ForgeZoneType.Hand -> ZoneType.Hand
            ForgeZoneType.Library -> ZoneType.Library
            ForgeZoneType.Graveyard -> ZoneType.Graveyard
            ForgeZoneType.Sideboard -> ZoneType.Sideboard
            ForgeZoneType.Command -> ZoneType.Command
            ForgeZoneType.Battlefield -> ZoneType.Battlefield
            ForgeZoneType.Stack -> ZoneType.Stack
            ForgeZoneType.Merged -> ZoneType.Suppressed
            ForgeZoneType.Exile -> ZoneType.Exile
            ForgeZoneType.Flashback,
            ForgeZoneType.Ante,
            ForgeZoneType.SchemeDeck,
            ForgeZoneType.PlanarDeck,
            ForgeZoneType.AttractionDeck,
            ForgeZoneType.Junkyard,
            ForgeZoneType.ContraptionDeck,
            ForgeZoneType.StickerSheets,
            ForgeZoneType.Subgame,
            ForgeZoneType.ExtraHand,
            ForgeZoneType.None,
            -> ZoneType.UNRECOGNIZED
        }

    private fun visibilityFor(fz: ForgeZoneType): Visibility =
        when (fz) {
            ForgeZoneType.Hand,
            ForgeZoneType.Library,
            ForgeZoneType.Sideboard,
            -> Visibility.Private
            ForgeZoneType.Battlefield,
            ForgeZoneType.Exile,
            ForgeZoneType.Flashback,
            ForgeZoneType.Command,
            ForgeZoneType.Stack,
            ForgeZoneType.Graveyard,
            ForgeZoneType.Ante,
            ForgeZoneType.Merged,
            ForgeZoneType.SchemeDeck,
            ForgeZoneType.PlanarDeck,
            ForgeZoneType.AttractionDeck,
            ForgeZoneType.Junkyard,
            ForgeZoneType.ContraptionDeck,
            ForgeZoneType.StickerSheets,
            ForgeZoneType.Subgame,
            ForgeZoneType.ExtraHand,
            ForgeZoneType.None,
            -> Visibility.Public
        }

    /**
     * Pre-run [leyline.game.annotations.AbilityWordScanner] at capture time so the diff
     * pipeline reads from snap instead of `game.registeredPlayers`.
     */
    private fun computeAbilityWordEntries(
        game: Game,
        bridge: GameBridge,
    ): List<AbilityWordScanner.AbilityWordEntry> {
        val bfCards =
            game.registeredPlayers.flatMap {
                it.getZone(ForgeZoneType.Battlefield).cards.toList()
            }
        val handCards =
            game.registeredPlayers.flatMap {
                it.getZone(ForgeZoneType.Hand).cards.toList()
            }
        return AbilityWordScanner.scan(
            battlefieldCards = bfCards,
            handCards = handCards,
            instanceIdResolver = { fid -> bridge.getOrAllocInstanceId(fid) },
            registryResolver = { card ->
                val grpId = bridge.cardGrpId(card) ?: 0
                val cardData = bridge.cardRepository.findByGrpId(grpId)
                bridge.abilityRegistryFor(card, cardData)
            },
        ) + CastAbilityWordScanner.scan(game, bridge)
    }
}
