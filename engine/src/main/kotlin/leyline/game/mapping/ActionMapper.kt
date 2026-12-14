package leyline.game.mapping

import forge.card.CardStateName
import forge.card.mana.ManaCost
import forge.game.card.Card
import forge.game.player.Player
import forge.game.spellability.LandAbility
import forge.game.spellability.SpellAbility
import leyline.bridge.ActionAvailability
import leyline.bridge.ActionManaCosts
import leyline.bridge.AdditionalCostChoices
import leyline.bridge.Affordability
import leyline.bridge.CompanionAction
import leyline.bridge.OfferAccounting
import leyline.bridge.OfferSuppression
import leyline.bridge.PriorityActionCandidates
import leyline.bridge.buildMdfcBackLandAbility
import leyline.bridge.getAllCastableAbilities
import leyline.bridge.getNonManaActivatedAbilities
import leyline.bridge.handoff.DisambiguatedActionCatalog
import leyline.bridge.handoff.GameActionBridge.ActionOffer
import leyline.bridge.handoff.PlayerAction
import leyline.bridge.handoff.disambiguateActionCatalog
import leyline.bridge.handoff.forgeAbility
import leyline.bridge.hasAdditionalCostChoice
import leyline.bridge.isSuspendHandAction
import leyline.bridge.offerShape
import leyline.bridge.types.AbilityLookup
import leyline.bridge.types.AbilityLookupMiss
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.GrpId
import leyline.bridge.types.InstanceId
import leyline.bridge.types.SeatId
import leyline.game.data.CardData
import leyline.game.data.CardRepository
import leyline.game.data.KeywordAbilityIds
import leyline.game.snapshot.ActivatedAbilityOccurrence
import leyline.game.snapshot.AltCostBinding
import leyline.game.snapshot.BoundCard
import leyline.game.snapshot.GsmSnapshot
import leyline.game.snapshot.LinkedFaceRole
import leyline.game.state.AbilityIdentityLedger
import leyline.game.state.AbilityRegistry
import leyline.game.state.GameBridge
import org.slf4j.LoggerFactory
import wotc.mtgo.gre.external.messaging.Messages.*

/**
 * Projects Forge priority choices into client [Action] / [ActionsAvailableReq]
 * values and pairs each executable action with its engine-side [ActionOffer].
 *
 * [buildProjectionFromSnapshot] is the production boundary. Zone membership,
 * object identity, and bound card metadata come from one immutable
 * [GsmSnapshot]. The matching window's live player, abilities, and
 * [PriorityActionCandidates] supply legality, costs, and executable commands.
 * The returned [ActionProjection.actions] and [ActionProjection.offers]
 * preserve the same order, allowing a client response to resolve back to the
 * exact window-scoped command.
 *
 * [buildNaiveActionsFromSnapshot] is the presentation-only permissive action
 * list embedded in opponent-turn / remote / transition GSMs. It reads zone
 * membership and card identity from the immutable snapshot and creates no
 * executable offers, so priority-window publication must use the snapshot
 * projection path.
 *
 * Action emission order is protocol-significant: the client associates display
 * text with the first compatible action shape. Keep Cast before Activate for a
 * hand card and preserve each zone rail's declared order.
 */
@Suppress("LargeClass") // action emission spans multiple zones and wire shapes.
object ActionMapper {
    private val log = LoggerFactory.getLogger(ActionMapper::class.java)

    /**
     * Protocol actions and their positionally aligned, window-scoped executable commands.
     * [accounting] is each priority candidate's outcome when the projection was asked to account for them.
     */
    data class ActionProjection(
        val actions: ActionsAvailableReq,
        val offers: List<ActionOffer>,
        val accounting: OfferAccounting.Result? = null,
    )

    private class BuiltProjection(
        val projection: ActionProjection,
        val candidates: PriorityActionCandidates?,
        val accounting: OfferAccounting,
    )

    private fun canExecute(
        sa: SpellAbility,
        player: Player,
    ): Boolean = ActionAvailability.canExecute(sa, player)

    /**
     * Naive action list for opponent-turn / remote-frame GSM embedding: Cast
     * for all non-lands, inactive Play for all lands in hand, ActivateMana for
     * untapped battlefield permanents — no canPlay/canPay checks.
     *
     * Client expects the human's potential actions embedded during the AI's
     * turn regardless of phase. Zone membership, card identity, and grpIds
     * come from the immutable [GsmSnapshot]; the live bridge is consulted for
     * Forge card objects and identity only, never for zone iteration (the
     * same boundary [buildProjectionFromSnapshot] uses). This keeps the
     * permissive wire shape and ordering the client relies on without a
     * second general action builder iterating live Player zones.
     */
    fun buildNaiveActionsFromSnapshot(
        seatId: Int,
        snap: GsmSnapshot,
        bridge: GameBridge,
    ): ActionsAvailableReq {
        val game = bridge.getGame() ?: return naiveActions(seatId, snap, bridge)
        return ActionAvailability.stableTapChecks(game) { naiveActions(seatId, snap, bridge) }
    }

    @Suppress("CyclomaticComplexMethod") // inherent complexity — action types × zone rails
    private fun naiveActions(
        seatId: Int,
        snap: GsmSnapshot,
        bridge: GameBridge,
    ): ActionsAvailableReq {
        val builder = ActionsAvailableReq.newBuilder()
        val player = bridge.getPlayer(SeatId(seatId)) ?: return passOnlyActions()
        val hand = snap.zones[ZoneIds.handOf(seatId)]?.contents.orEmpty()
        val battlefield =
            snap.zones[ZoneIds.BATTLEFIELD]
                ?.contents
                .orEmpty()
                .filter { snap.objects[it]?.isPhasedOut != true }

        // Battlefield permanents: ActivateMana for untapped sources (own only).
        for (fid in battlefield) {
            val cardSnap = snap.objects[fid] ?: continue
            if (cardSnap.controller.value != seatId) continue
            if (cardSnap.tapped || !cardSnap.hasManaAbilities) continue
            val forgeCard = bridge.findCard(fid) ?: continue
            val instanceId = bridge.getOrAllocInstanceId(fid).value
            builder.addAllActions(
                ActivatedActionEmitter.buildActivateManaAction(
                    forgeCard,
                    instanceId,
                    cardSnap.grpId,
                    { c -> snap.boundCards[ForgeCardId(c.id)]?.data },
                    { c, d -> bridge.abilityRegistryFor(c, d) },
                ),
            )
        }

        // Hand cards: Lands → inactive Play actions.
        for (fid in hand) {
            val cardSnap = snap.objects[fid] ?: continue
            if (!cardSnap.isLand) continue
            val instanceId = bridge.getOrAllocInstanceId(fid).value
            emitPlayLandAction(builder, instanceId, cardSnap.grpId, canPlay = false)
        }

        // Hand cards: non-land spells (Cast before Activate_add3 — client uses
        // emission order for text assignment), then CastAdventure per card.
        for (fid in hand) {
            val cardSnap = snap.objects[fid] ?: continue
            if (cardSnap.isLand) continue
            val forgeCard = bridge.findCard(fid) ?: continue
            val instanceId = bridge.getOrAllocInstanceId(fid).value
            val grpId = cardSnap.grpId
            val castable = getAllCastableAbilities(forgeCard, player, checkTiming = false)
            builder.addActions(
                buildNaiveCastAction(
                    card = forgeCard,
                    sa = choosePrimaryHandCastAbility(forgeCard, castable),
                    instanceId = instanceId,
                    grpId = grpId,
                    player = player,
                    cardData = snap.boundCards[fid]?.data,
                ),
            )
            if (cardSnap.isAdventureCard) {
                val adventureSa = forgeCard.getState(CardStateName.Secondary)?.nonManaAbilities?.firstOrNull()
                val advAction = adventureSa?.let { buildAdventureAction(it, player, instanceId, grpId, checkLegality = false) }
                if (advAction != null) {
                    builder.addActions(advAction)
                }
            }
        }

        // Modal DFC back faces (spell side only — the land side is never
        // playable in naive mode).
        for (fid in hand) {
            val cardSnap = snap.objects[fid] ?: continue
            val forgeCard = bridge.findCard(fid) ?: continue
            addMdfcFaceActions(
                card = forgeCard,
                player = player,
                instanceId = bridge.getOrAllocInstanceId(fid).value,
                parentGrpId = cardSnap.grpId,
                cardRepository = bridge.cardRepository,
                builder = builder,
                checkLegality = false,
            )
        }

        // Pass + FloatMana always available
        builder.addActions(Action.newBuilder().setActionType(ActionType.Pass))
        builder.addActions(Action.newBuilder().setActionType(ActionType.FloatMana))

        log.trace(
            "buildNaiveActionsFromSnapshot: seat={} mana={} lands={} casts={} total={}",
            seatId,
            builder.actionsList.count { it.actionType == ActionType.ActivateMana },
            builder.actionsList.count { it.actionType == ActionType.Play_add3 },
            builder.actionsList.count { it.actionType == ActionType.Cast },
            builder.actionsCount,
        )
        return builder.build()
    }

    /**
     * Build [ActionsAvailableReq] from a pre-captured [GsmSnapshot].
     *
     * Zone iteration and card-identity reads come from the snapshot (immutable,
     * race-free). Candidate legality comes from [PriorityActionCandidates].
     * This is the production action-emission path; permissive opponent-turn /
     * remote-frame embedding uses [buildNaiveActionsFromSnapshot].
     */
    fun buildFromSnapshot(
        seatId: Int,
        snap: GsmSnapshot,
        bridge: GameBridge,
        activationOccurrences: Map<ForgeCardId, Map<SeatId, List<ActivatedAbilityOccurrence>>> = emptyMap(),
    ): ActionsAvailableReq = buildProjectionFromSnapshot(seatId, snap, bridge, activationOccurrences = activationOccurrences).actions

    /**
     * Unsure verdicts reach the client as ordinary active actions; each one is
     * recorded in [GameBridge.affordabilityDiagnostics].
     *
     * With [accountCandidates], the projection also resolves each priority
     * candidate to its [OfferAccounting] outcome while the window's Forge state
     * is still current.
     */
    fun buildProjectionFromSnapshot(
        seatId: Int,
        snap: GsmSnapshot,
        bridge: GameBridge,
        priorityCandidates: PriorityActionCandidates? = null,
        activationOccurrences: Map<ForgeCardId, Map<SeatId, List<ActivatedAbilityOccurrence>>> = emptyMap(),
        accountCandidates: Boolean = bridge.engineSettings.dev.offerDiff,
    ): ActionProjection {
        val unsure = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<SpellAbility, Boolean>())
        val built =
            ActionAvailability.observing({ sa, verdict -> if (verdict == Affordability.Unsure) unsure += sa }) {
                val project = { buildProjection(seatId, snap, bridge, priorityCandidates, activationOccurrences) }
                bridge.getGame()?.let { ActionAvailability.stableTapChecks(it, project) } ?: project()
            }
        for (offer in built.projection.offers) {
            val ability = offer.forgeAbility()
            if (ability != null && ability in unsure) bridge.affordabilityDiagnostics.recordOfferedWhileUnsure(ability)
        }
        val catalog = disambiguateActionCatalog(built.projection.offers)
        val projection = distinguishable(built.projection, catalog, bridge)
        if (!accountCandidates) return projection
        return projection.copy(accounting = built.accounting.result(built.candidates, projection.offers, catalog.dropped))
    }

    /**
     * Drops each offer the client cannot tell apart from an earlier one, from both the offers and the actions, so
     * the request, the embedded state actions and the executable offers stay equal. The ledger counts every drop.
     */
    private fun distinguishable(
        projection: ActionProjection,
        catalog: DisambiguatedActionCatalog,
        bridge: GameBridge,
    ): ActionProjection {
        if (catalog.dropped.isEmpty()) return projection
        bridge.abilityIdentities.ledger.recordIndistinguishableOffers(catalog.dropped)
        val actions =
            projection.actions
                .toBuilder()
                .clearActions()
                .addAllActions(catalog.offers.map { it.action })
                .build()
        return ActionProjection(actions, catalog.offers)
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod", "NoNameShadowing") // action families × zone-specific shapes.
    private fun buildProjection(
        receiverSeatId: Int,
        snap: GsmSnapshot,
        bridge: GameBridge,
        priorityCandidates: PriorityActionCandidates?,
        activationOccurrences: Map<ForgeCardId, Map<SeatId, List<ActivatedAbilityOccurrence>>>,
    ): BuiltProjection {
        // A controlling seat is offered the controlled player's actions with that player's resources (CR 723.5a).
        val seatId = snap.prioritySeatDecidedBy(SeatId(receiverSeatId)).value
        val builder = ActionsAvailableReq.newBuilder()
        val offers = mutableListOf<ActionOffer>()
        val player = bridge.getPlayer(SeatId(seatId))
        val candidates = priorityCandidates ?: bridge.getGame()?.let { game -> player?.let { PriorityActionCandidates.query(game, it) } }
        val accounting = OfferAccounting(player)

        fun bindOffer(
            action: Action,
            command: PlayerAction,
            stackAbilityGrpId: Int? = null,
            forgeAbilityId: Int? = null,
            spellGrpId: Int? = null,
        ) {
            val castCandidates =
                (command as? PlayerAction.CastSpell)
                    ?.ability
                    ?.hostCard
                    ?.let { candidates?.forCard(it)?.casts }
                    .orEmpty()
            offers += ActionOffer(action, command, stackAbilityGrpId, forgeAbilityId, spellGrpId, castCandidates.toList())
        }

        fun addOffer(
            action: Action,
            command: PlayerAction,
            stackAbilityGrpId: Int? = null,
            forgeAbilityId: Int? = null,
            spellGrpId: Int? = null,
        ) {
            builder.addActions(action)
            bindOffer(action, command, stackAbilityGrpId, forgeAbilityId, spellGrpId)
        }

        val handZoneId = ZoneIds.handOf(seatId)
        val hand = snap.zones[handZoneId]?.contents.orEmpty()
        val battlefield =
            snap.zones[ZoneIds.BATTLEFIELD]
                ?.contents
                .orEmpty()
                .filter { snap.objects[it]?.isPhasedOut != true }

        fun autoTapForCost(
            player: Player,
            ability: SpellAbility,
            cost: ManaCost,
        ): AutoTapSolution? =
            buildAutoTapSolution(
                ability,
                cost,
                player,
                idResolver = { forgeCardId -> bridge.getOrAllocInstanceId(forgeCardId) },
                grpIdResolver = { c -> GrpId(bridge.resolveGrpId(c, bridge.instanceId(c))) },
                cardDataLookup = { bridge.cardRepository.findByGrpId(it.value) },
                abilityRegistryLookup = { c, d -> bridge.abilityRegistryFor(c, d) },
            )

        // --- Battlefield: ActivateMana + Activate (own permanents only) ---
        for (fid in battlefield) {
            val card = snap.objects[fid] ?: continue
            if (card.controller.value != seatId) continue

            val instanceId = bridge.getOrAllocInstanceId(fid).value
            val grpId = card.grpId

            if (!card.tapped && card.hasManaAbilities) {
                val forgeCard = bridge.findCard(fid) ?: continue
                for (
                manaAction in
                ActivatedActionEmitter.buildActivateManaActions(
                    forgeCard,
                    instanceId,
                    grpId,
                    { c -> snap.boundCards[ForgeCardId(c.id)]?.data },
                    { c, d -> bridge.abilityRegistryFor(c, d) },
                    candidates?.forCard(forgeCard)?.manaAbilities ?: emptyList(),
                    accounting,
                )
                ) {
                    addOffer(
                        manaAction.action,
                        PlayerAction.ActivateMana(fid, manaAction.abilityIndex, ability = manaAction.ability),
                    )
                }
            } else if (card.tapped && card.hasManaAbilities) {
                val forgeCard = bridge.findCard(fid) ?: continue
                for (
                manaAction in
                ActivatedActionEmitter.buildActivateManaActions(
                    forgeCard,
                    instanceId,
                    grpId,
                    { c -> snap.boundCards[ForgeCardId(c.id)]?.data },
                    { c, d -> bridge.abilityRegistryFor(c, d) },
                    candidates?.forCard(forgeCard)?.manaAbilities ?: emptyList(),
                    accounting,
                )
                ) {
                    addOffer(
                        manaAction.action,
                        PlayerAction.ActivateMana(fid, manaAction.abilityIndex, ability = manaAction.ability),
                    )
                }
                builder.addAllInactiveActions(
                    ActivatedActionEmitter.buildInactiveActivateManaActions(
                        forgeCard,
                        instanceId,
                        grpId,
                        { c -> snap.boundCards[ForgeCardId(c.id)]?.data },
                        { c, d -> bridge.abilityRegistryFor(c, d) },
                        accounting::inactive,
                    ),
                )
            }

            if (card.hasNonManaActivatedAbilities) {
                val forgeCard = bridge.findCard(fid) ?: continue
                val player = bridge.getPlayer(SeatId(seatId)) ?: continue
                ActivatedActionEmitter.emitPlayableNonManaActivatedAbilities(
                    builder = builder,
                    card = forgeCard,
                    player = player,
                    instanceId = { instanceId },
                    grpId = { c -> if (c === forgeCard) grpId else bridge.resolveGrpId(c, bridge.instanceId(c)) },
                    cardData = { id -> bridge.cardRepository.findByGrpId(id) },
                    envelope = ActivatedActionEmitter.Envelope.PERMANENT_SOURCE,
                    abilityRegistryLookup = { c, d -> bridge.abilityRegistryFor(c, d) },
                    autoTapSolution = { sa, cost -> autoTapForCost(player, sa, cost) },
                    skipSpecialTurnFaceUp = true,
                    abilities = candidates?.forCard(forgeCard)?.activations ?: emptyList(),
                    occurrences = activationOccurrences[fid]?.get(SeatId(seatId)).orEmpty(),
                    onInactive = accounting::inactive,
                    onActive = { action, abilityIndex, ability, abilityGrpId ->
                        bindOffer(
                            action,
                            PlayerAction.ActivateAbility(fid, abilityIndex, ability = ability),
                            abilityGrpId.takeIf { it != 0 },
                            ability.id,
                        )
                    },
                )
            }
        }

        // --- Battlefield: room door casts (for the unlocked-door's locked sibling) ---
        // A bf Room with one door already unlocked still offers CastLeftRoom /
        // CastRightRoom for the still-locked door. Stack/resolve runs the same
        // way as a hand cast — the cast emits a new stack iid that resolves
        // back onto the same bf room. Once both doors are unlocked
        // `getLockedRooms()` returns empty and no offer fires.
        for (fid in battlefield) {
            val cardSnap = snap.objects[fid] ?: continue
            if (cardSnap.controller.value != seatId) continue
            if (!cardSnap.isRoom) continue
            val player = bridge.getPlayer(SeatId(seatId)) ?: continue
            val forgeCard = bridge.findCard(fid) ?: continue
            if (forgeCard.lockedRooms.isEmpty()) continue
            val instanceId = bridge.getOrAllocInstanceId(fid).value
            addRoomCastActions(
                forgeCard,
                player,
                instanceId,
                builder,
                checkLegality = true,
                castable = candidates?.forCard(forgeCard)?.casts ?: emptyList(),
                onInactive = accounting::inactive,
            ) { action, abilityIndex, ability ->
                bindOffer(action, PlayerAction.CastSpell(fid, abilityIndex, ability = ability))
            }
        }

        // --- Battlefield: Special_TurnFaceUp for supported face-down creatures ---
        // A controller's supported face-down permanent surfaces one dedicated
        // Special_TurnFaceUp_add3 action per Forge turn-face-up ability, each
        // carrying that ability's grpId on `alternativeGrpId` and its cost as
        // `manaCost`. Distinct from `Activate_add3` — the client routes it
        // through a different UI flow (card-flip animation).
        for (fid in battlefield) {
            val cardSnap = snap.objects[fid] ?: continue
            if (cardSnap.controller.value != seatId) continue
            if (cardSnap.faceDownKind == null) continue
            val player = bridge.getPlayer(SeatId(seatId)) ?: continue
            val forgeCard = bridge.findCard(fid) ?: continue
            val cardData = snap.boundCards[fid]?.data
            val instanceId = bridge.getOrAllocInstanceId(fid).value
            addSpecialTurnFaceUpActions(
                card = forgeCard,
                player = player,
                instanceId = instanceId,
                cardData = cardData,
                fallbackAlternativeGrpId = { sa -> turnFaceUpFallbackGrpId(sa, cardSnap.grpId, bridge.cardRepository) },
                abilityRegistryLookup = { c, d -> bridge.abilityRegistryFor(c, d) },
                builder = builder,
                abilities = candidates?.forCard(forgeCard)?.activations ?: emptyList(),
                accounting = accounting,
                onActive = { action, abilityIndex, ability ->
                    bindOffer(
                        action,
                        PlayerAction.ActivateAbility(fid, abilityIndex, ability = ability),
                        forgeAbilityId = ability.id,
                    )
                },
            )
        }
        // --- Hand: lands ---
        for (fid in hand) {
            val card = snap.objects[fid] ?: continue
            if (!card.isLand) continue
            val instanceId = bridge.getOrAllocInstanceId(fid).value
            val grpId = card.grpId
            val landAbility = bridge.findCard(fid)?.let { candidates?.forCard(it)?.landAbility }
            val canPlayLand = landAbility != null && player?.canPlayLand(landAbility.hostCard, false, landAbility) == true
            emitPlayLandAction(builder, instanceId, grpId, canPlayLand) { action ->
                bindOffer(action, PlayerAction.PlayLand(fid))
            }
            landAbility?.let { if (canPlayLand) accounting.active(it) else accounting.inactive(it) }
        }
        // Non-hand lands require Forge's explicit play permission.
        for ((zoneId, _) in zoneRailBuckets) {
            for (fid in snap.zones[zoneId]?.contents.orEmpty()) {
                val card = snap.objects[fid] ?: continue
                if (!card.isLand) continue
                val forgeCard = bridge.findCard(fid) ?: continue
                val landAbility = candidates?.forCard(forgeCard)?.landAbility ?: continue
                if (player?.canPlayLand(forgeCard, false, landAbility) != true) continue
                emitPlayLandAction(
                    builder,
                    bridge.getOrAllocInstanceId(fid).value,
                    card.grpId,
                    canPlay = true,
                    includeCardFields = false,
                ) { action -> bindOffer(action, PlayerAction.PlayLand(fid)) }
                accounting.active(landAbility)
            }
        }

        // --- Hand: non-land spells (Cast + CastAdventure) ---
        for (fid in hand) {
            val cardSnap = snap.objects[fid] ?: continue
            if (cardSnap.isLand) continue
            val player = bridge.getPlayer(SeatId(seatId)) ?: continue
            val forgeCard = bridge.findCard(fid) ?: continue
            // Rooms ride a dedicated CastLeftRoom / CastRightRoom rail handled
            // below — they have no plain `Cast` offer. The unlock SAs are part
            // of `getAllCastableAbilities` (so cast index resolution works),
            // but the hand-cast emit must skip them.
            if (cardSnap.isRoom) {
                val instanceId = bridge.getOrAllocInstanceId(fid).value
                addRoomCastActions(
                    forgeCard,
                    player,
                    instanceId,
                    builder,
                    checkLegality = true,
                    castable = candidates?.forCard(forgeCard)?.casts ?: emptyList(),
                    onInactive = accounting::inactive,
                ) { action, abilityIndex, ability ->
                    bindOffer(action, PlayerAction.CastSpell(fid, abilityIndex, ability = ability))
                }
                continue
            }
            val castable = candidates?.forCard(forgeCard)?.casts ?: emptyList()
            if (forgeCard.isSplitCard) {
                val instanceId = bridge.getOrAllocInstanceId(fid).value
                addSplitCastActions(
                    forgeCard,
                    player,
                    instanceId,
                    builder,
                    castable,
                    bridge.cardRepository,
                    accounting,
                ) { action, index, ability, faceGrpId ->
                    bindOffer(
                        action,
                        PlayerAction.CastSpell(fid, index, ability = ability),
                        spellGrpId = faceGrpId,
                    )
                }
                continue
            }
            val sa = choosePrimaryHandCastAbility(forgeCard, castable)
            val instanceId = bridge.getOrAllocInstanceId(fid).value
            // Adventure and Omen faces are offered whether or not the card itself can be cast or paid for.
            val addLinkedFaceCasts = {
                addSecondaryFaceCastActions(
                    forgeCard,
                    player,
                    instanceId,
                    cardSnap.grpId,
                    cardSnap,
                    builder,
                    castable,
                    accounting,
                ) { action, index, ability ->
                    bindOffer(
                        action,
                        PlayerAction.CastSpell(fid, index, ability = ability),
                        spellGrpId = linkedFaceGrpId(snap.boundCards[fid], action.actionType),
                    )
                }
            }
            val choices = AdditionalCostChoices.of(forgeCard, castable, player)
            choices.foldedInHand.filterNot(::isUnsupportedLifeCostFaceCast).forEach {
                accounting.suppress(it, OfferSuppression.AdditionalCostChoice)
            }
            if (sa == null) {
                // Hand special actions remain available when the card itself
                // cannot be cast, such as suspend on a card without a mana cost.
                addHandAltCostCastActions(
                    bridge = bridge,
                    card = forgeCard,
                    player = player,
                    instanceId = instanceId,
                    grpId = cardSnap.grpId,
                    altCosts = snap.boundCards[fid]?.altCosts ?: emptyList(),
                    builder = builder,
                    castable = castable,
                    primary = null,
                    folded = choices.folded,
                    accounting = accounting,
                    onActive = { action, index, ability ->
                        bindOffer(action, PlayerAction.CastSpell(fid, index, ability = ability))
                    },
                )
                // Outside the card's own timing, such as an instant Adventure on the opponent's turn.
                addLinkedFaceCasts()
                continue
            }
            // The offer shows the printed option and submits one the player can pay; see AdditionalCostChoices.
            val submitted = choices.wayOf(sa)?.submitted ?: sa
            val abilityIndex = castable.indexOfFirst { it === submitted }
            val canPay = canExecute(submitted, player)
            val grpId = cardSnap.grpId
            val preferAltCostFirst = castable.any { it.isCastFaceDown }
            val displayedManaCost = displayedHandCastCost(forgeCard, sa, player, snap.boundCards[fid]?.data)

            if (preferAltCostFirst) {
                // The face-cast modal defaults to the first Cast offer even
                // when the visual click lands on the second card. Put Disguise's
                // face-down option first so the modal commit submits the
                // `alternativeGrpId=307` action instead of the printed spell.
                addHandAltCostCastActions(
                    bridge = bridge,
                    card = forgeCard,
                    player = player,
                    instanceId = instanceId,
                    grpId = grpId,
                    altCosts = snap.boundCards[fid]?.altCosts ?: emptyList(),
                    builder = builder,
                    castable = castable,
                    primary = sa,
                    folded = choices.folded,
                    accounting = accounting,
                    onActive = { action, index, ability ->
                        bindOffer(action, PlayerAction.CastSpell(fid, index, ability = ability))
                    },
                )
            }

            if (!canPay) {
                val inactiveBuilder =
                    Action
                        .newBuilder()
                        .setActionType(ActionType.Cast)
                        .setInstanceId(instanceId)
                        .setGrpId(grpId)
                        .setFacetId(instanceId)
                        .addAllManaCost(displayedManaCost)
                builder.addInactiveActions(inactiveBuilder)
                accounting.inactive(sa)
                if (!preferAltCostFirst) {
                    addHandAltCostCastActions(
                        bridge = bridge,
                        card = forgeCard,
                        player = player,
                        instanceId = instanceId,
                        grpId = grpId,
                        altCosts = snap.boundCards[fid]?.altCosts ?: emptyList(),
                        builder = builder,
                        castable = castable,
                        primary = sa,
                        folded = choices.folded,
                        accounting = accounting,
                        onActive = { action, index, ability ->
                            bindOffer(action, PlayerAction.CastSpell(fid, index, ability = ability))
                        },
                    )
                }
                addLinkedFaceCasts()
                continue
            }

            val actionBuilder =
                Action
                    .newBuilder()
                    .setActionType(ActionType.Cast)
                    .setInstanceId(instanceId)
                    .setGrpId(grpId)
                    .setFacetId(instanceId)
                    .setShouldStop(ShouldStopEvaluator.shouldStop(ActionType.Cast))

            actionBuilder.addAllManaCost(displayedManaCost)
            addOffer(actionBuilder.build(), PlayerAction.CastSpell(fid, abilityIndex, ability = submitted))

            if (!preferAltCostFirst) {
                addHandAltCostCastActions(
                    bridge = bridge,
                    card = forgeCard,
                    player = player,
                    instanceId = instanceId,
                    grpId = grpId,
                    altCosts = snap.boundCards[fid]?.altCosts ?: emptyList(),
                    builder = builder,
                    castable = castable,
                    primary = sa,
                    folded = choices.folded,
                    accounting = accounting,
                    onActive = { action, index, ability ->
                        bindOffer(action, PlayerAction.CastSpell(fid, index, ability = ability))
                    },
                )
            }

            addLinkedFaceCasts()
        }

        // --- Hand: modal DFC back-face actions (spell and land faces) ---
        for (fid in hand) {
            val cardSnap = snap.objects[fid] ?: continue
            val player = bridge.getPlayer(SeatId(seatId)) ?: continue
            val forgeCard = bridge.findCard(fid) ?: continue
            val instanceId = bridge.getOrAllocInstanceId(fid).value
            addMdfcFaceActions(
                card = forgeCard,
                player = player,
                instanceId = instanceId,
                parentGrpId = cardSnap.grpId,
                cardRepository = bridge.cardRepository,
                builder = builder,
                checkLegality = true,
                castable = candidates?.forCard(forgeCard)?.casts ?: emptyList(),
                mdfcLandAbility = candidates?.forCard(forgeCard)?.mdfcLandAbility,
                accounting = accounting,
                onCast = { action, index, ability ->
                    bindOffer(action, PlayerAction.CastSpell(fid, index, ability = ability))
                },
                onLand = { action -> bindOffer(action, PlayerAction.PlayLand(fid)) },
            )
        }

        // --- Hand: non-battlefield activated abilities (Channel, Ninjutsu, etc.) ---
        // Plot is intentionally NOT here — Plot's hand SA rides the Cast-with-alt-cost
        // rail via [addHandAltCostCastActions] (mirroring Warp / Sneak).
        for (fid in hand) {
            val cardSnap = snap.objects[fid] ?: continue
            if (!cardSnap.hasNonManaActivatedAbilities && !cardSnap.hasManaAbilities) continue
            val player = bridge.getPlayer(SeatId(seatId)) ?: continue
            val forgeCard = bridge.findCard(fid) ?: continue
            for (
            manaAction in
            ActivatedActionEmitter.buildActivateManaActions(
                forgeCard,
                bridge.getOrAllocInstanceId(fid).value,
                cardSnap.grpId,
                { c -> snap.boundCards[ForgeCardId(c.id)]?.data },
                { c, d -> bridge.abilityRegistryFor(c, d) },
                candidates?.forCard(forgeCard)?.manaAbilities ?: emptyList(),
                accounting,
            )
            ) {
                addOffer(manaAction.action, PlayerAction.ActivateMana(fid, manaAction.abilityIndex, ability = manaAction.ability))
            }
            ActivatedActionEmitter.emitPlayableNonManaActivatedAbilities(
                builder = builder,
                card = forgeCard,
                player = player,
                instanceId = { bridge.getOrAllocInstanceId(fid).value },
                grpId = { c -> if (c === forgeCard) cardSnap.grpId else bridge.resolveGrpId(c, bridge.instanceId(c)) },
                cardData = { id -> bridge.cardRepository.findByGrpId(id) },
                envelope = ActivatedActionEmitter.Envelope.ABILITY_ONLY,
                abilityRegistryLookup = { c, d -> bridge.abilityRegistryFor(c, d) },
                autoTapSolution = { sa, cost -> autoTapForCost(player, sa, cost) },
                abilities = candidates?.forCard(forgeCard)?.activations ?: emptyList(),
                occurrences = activationOccurrences[fid]?.get(SeatId(seatId)).orEmpty(),
                onInactive = accounting::inactive,
                onActive = { action, abilityIndex, ability, abilityGrpId ->
                    bindOffer(
                        action,
                        PlayerAction.ActivateAbility(fid, abilityIndex, ability = ability),
                        abilityGrpId.takeIf { it != 0 },
                        ability.id,
                    )
                },
            )
        }

        // --- Zone casts (graveyard, exile, command) ---
        addZoneCastActionsFromSnap(seatId, snap, builder, bridge, candidates, accounting, ::addOffer)

        // --- Zone mana abilities (graveyard, exile, command, library) ---
        addZoneManaActionsFromSnap(seatId, snap, builder, bridge, candidates, accounting, ::addOffer)

        // --- Zone activated abilities (Unearth from a graveyard, a suspended card's ability in exile) ---
        addZoneActivatedActionsFromSnap(
            seatId,
            snap,
            builder,
            bridge,
            candidates,
            activationOccurrences,
            accounting,
            ::bindOffer,
        ) { player, sa, cost -> autoTapForCost(player, sa, cost) }

        val companion = snap.seats.firstOrNull { it.seatId.value == seatId }?.companion
        if (player != null && companion?.available == true) {
            val fid = companion.card.forgeCardId
            val card = bridge.findCard(fid)
            if (card != null) {
                for ((index, ability) in candidates
                    ?.forCard(card)
                    ?.activations
                    .orEmpty()
                    .withIndex()) {
                    if (!CompanionAction.matches(ability) || !ability.canPlay()) continue
                    val action =
                        Action
                            .newBuilder()
                            .setActionType(ActionType.Special_add3)
                            .setInstanceId(bridge.getOrAllocInstanceId(fid).value)
                            .setFacetId(bridge.getOrAllocInstanceId(fid).value)
                            .setGrpId(companion.card.snapshot.grpId)
                            .setAbilityGrpId(CompanionAction.ABILITY_GRP_ID)
                            .addManaCost(
                                ManaRequirement
                                    .newBuilder()
                                    .addColor(ManaColor.Generic)
                                    .setCount(3)
                                    .setAbilityGrpId(CompanionAction.ABILITY_GRP_ID),
                            ).setShouldStop(true)
                    if (canExecute(ability, player)) {
                        CastDisplayCost.of(ability, player)?.let { cost ->
                            autoTapForCost(player, ability, cost)?.let(action::setAutoTapSolution)
                        }
                        addOffer(
                            action.build(),
                            PlayerAction.ActivateAbility(fid, index, ability = ability),
                            CompanionAction.ABILITY_GRP_ID,
                            ability.id,
                        )
                    } else {
                        builder.addInactiveActions(action)
                        accounting.inactive(ability)
                    }
                }
            }
        }
        // Pass + FloatMana always available
        addOffer(Action.newBuilder().setActionType(ActionType.Pass).build(), PlayerAction.PassPriority)
        addOffer(Action.newBuilder().setActionType(ActionType.FloatMana).build(), PlayerAction.PassPriority)

        val manaCount = builder.actionsList.count { it.actionType == ActionType.ActivateMana }
        val landCount = builder.actionsList.count { it.actionType == ActionType.Play_add3 }
        val castCount = builder.actionsList.count { it.actionType == ActionType.Cast }
        val activateCount = builder.actionsList.count { it.actionType == ActionType.Activate_add3 }
        val inactiveCount = builder.inactiveActionsCount
        log.trace(
            "buildFromSnapshot: seat={} mana={} activate={} lands={} casts={} inactive={} total={}",
            seatId,
            manaCount,
            activateCount,
            landCount,
            castCount,
            inactiveCount,
            builder.actionsCount,
        )

        check(builder.actionsCount == offers.size) { "Every active priority action must have an executable offer" }
        if (player != null) attachCastAutoTapSolutions(builder, offers, player, ::autoTapForCost)
        return BuiltProjection(ActionProjection(builder.build(), offers), candidates, accounting)
    }

    /**
     * Choose the primary hand-cast ability when Forge surfaces several
     * castable variants for one card. Shared by the snapshot projection and
     * the naive opponent-turn list so both emit the same Cast offer.
     *
     * Prefers the WithoutManaCost face (face-down disguise casts), then — for
     * an AlternateAdditionalCost card, which expands into one castable variant
     * per additional-cost option — the variant with the lowest mana cost: the
     * one whose additional cost is non-mana, i.e. the printed cost. The offer
     * is a single Cast at the base cost; the option choice rides a
     * ChooseOrCost CastingTimeOptionsReq after the cast is submitted.
     */
    private fun choosePrimaryHandCastAbility(
        card: Card,
        allCastable: List<SpellAbility>,
    ): SpellAbility? {
        // Hand special actions (suspend) are not casts of the card, and a linked face has its own action.
        val castable =
            allCastable.filterNot {
                isSuspendHandAction(it) || isLinkedFaceCast(it) || GrantedAlternativeCosts.lifeCostGrant(it) != null
            }
        castable.firstOrNull { it.hasParam("WithoutManaCost") }?.let { return it }
        if (!hasAdditionalCostChoice(card)) {
            return castable.firstOrNull()
        }
        return castable
            .filter { it.isSpell && it.alternativeCost == null && it.mayPlay == null }
            .minByOrNull { it.payCosts?.totalMana?.cmc ?: Int.MAX_VALUE }
            ?: castable.firstOrNull()
    }

    /**
     * Displayed cost for a hand-cast offer. Shared by the snapshot projection
     * and the naive opponent-turn list so both show the same mana cost.
     *
     * AlternateAdditionalCost variants each bake their own option's cost into
     * payCosts (Forge copies the base SA per option, then adds that option's
     * Cost), and which variant survives depends on board state — so the host
     * card's own printed mana cost (from card data) is the variant-independent
     * display. The option choice rides the post-submit ChooseOrCost prompt.
     */
    private fun displayedHandCastCost(
        card: Card,
        sa: SpellAbility?,
        player: Player,
        cardData: CardData?,
    ): List<ManaRequirement> =
        if (hasAdditionalCostChoice(card)) {
            CastDisplayCost.requirements(null, player, cardData)
        } else {
            CastDisplayCost.requirements(sa, player, cardData)
        }

    /**
     * Zone casts (graveyard, exile, command) — one Cast per distinct cast
     * option of each card, dispatched via [CastRails]. Each (zone,
     * rail-bucket) pair is declared in [zoneRailBuckets]; rails matching the
     * SA win, otherwise the fallback path emits a printed-cost, granted
     * alternative-cost, or best-effort shape. Options that project to the
     * same action identity (`grpId`, `alternativeGrpId`, `abilityGrpId`)
     * collapse to the first one Forge lists. An Adventure face and a modal
     * double-faced back face take their face-selection action instead of
     * that identity. Unpayable zone casts stay visible
     * as inactive actions so automation does not repeatedly submit a cast that
     * Forge will bounce back to the source zone.
     */
    private fun addZoneCastActionsFromSnap(
        seatId: Int,
        snap: GsmSnapshot,
        builder: ActionsAvailableReq.Builder,
        bridge: GameBridge,
        candidates: PriorityActionCandidates?,
        accounting: OfferAccounting,
        addOffer: (Action, PlayerAction, Int?, Int?, Int?) -> Unit,
    ) {
        val player = bridge.getPlayer(SeatId(seatId)) ?: return
        for ((zoneId, rails) in zoneRailBuckets) {
            val zone = snap.zones[zoneId] ?: continue
            for (fid in zone.contents) {
                val forgeCard = bridge.findCard(fid) ?: continue
                val castable = candidates?.forCard(forgeCard)?.casts ?: emptyList()
                val emitted = mutableMapOf<Triple<Int, Int, Int>, SpellAbility>()
                var backFace: SpellAbility? = null
                var adventuresDone = false
                val choices = AdditionalCostChoices.of(forgeCard, castable, player)
                choices.folded.forEach { accounting.suppress(it, OfferSuppression.AdditionalCostChoice) }
                for ((abilityIndex, sa, shown) in zoneCasts(castable, choices)) {
                    if (sa.isAdventure) {
                        if (!adventuresDone) {
                            adventuresDone = true
                            addZoneAdventureOptions(fid, castable, snap, builder, bridge, player, accounting, addOffer)
                        }
                        continue
                    }
                    val executable = canExecute(sa, player)
                    if (isMdfcBackSpell(sa)) {
                        val emittedBackFace = backFace
                        if (emittedBackFace == null) {
                            if (addZoneMdfcBackCast(
                                    fid,
                                    sa,
                                    abilityIndex,
                                    executable,
                                    snap,
                                    builder,
                                    bridge,
                                    player,
                                    accounting,
                                    addOffer,
                                )
                            ) {
                                backFace = sa
                            }
                        } else {
                            accountSameAction(accounting, emittedBackFace, sa)
                        }
                        continue
                    }
                    val actionBuilder = buildZoneCastAction(fid, forgeCard, shown, rails, executable, snap, bridge, player)
                    if (actionBuilder == null) {
                        accounting.unaccounted(sa, "no catalog row identifies the alternative cast")
                        continue
                    }
                    val identity = Triple(actionBuilder.grpId, actionBuilder.alternativeGrpId, actionBuilder.abilityGrpId)
                    val kept = emitted.putIfAbsent(identity, sa)
                    if (kept != null) {
                        accountSameAction(accounting, kept, sa)
                        continue
                    }
                    if (executable) {
                        addOffer(
                            actionBuilder.build(),
                            PlayerAction.CastSpell(fid, abilityIndex, ability = sa),
                            null,
                            null,
                            null,
                        )
                    } else {
                        builder.addInactiveActions(actionBuilder)
                        accounting.inactive(sa)
                    }
                }
            }
        }
    }

    /**
     * A modal double-faced card's back spell face cast from a non-hand zone is
     * a face-selection `CastMdfc` beside the front face's `Cast`, the same
     * action the hand offers. The back face shares the parent's projected
     * `grpId`, so routing it through the `Cast` identity would collapse it
     * into the front-face offer. Returns whether an offer was emitted; the
     * first castable option for the face wins.
     */
    @Suppress("LongParameterList") // source identity, legality inputs, and offer binding stay coupled.
    private fun addZoneMdfcBackCast(
        fid: ForgeCardId,
        sa: SpellAbility,
        abilityIndex: Int,
        executable: Boolean,
        snap: GsmSnapshot,
        builder: ActionsAvailableReq.Builder,
        bridge: GameBridge,
        player: Player,
        accounting: OfferAccounting,
        addOffer: (Action, PlayerAction, Int?, Int?, Int?) -> Unit,
    ): Boolean {
        val instanceId = bridge.getOrAllocInstanceId(fid).value
        val parentGrpId = snap.objects[fid]?.grpId ?: bridge.resolveGrpId(sa.hostCard, instanceId)
        val action = buildMdfcSpellAction(sa, player, instanceId, parentGrpId, bridge.cardRepository) ?: return false
        when {
            executable -> addOffer(action, PlayerAction.CastSpell(fid, abilityIndex, ability = sa), null, null, null)
            canPlay(sa) -> {
                builder.addInactiveActions(action)
                accounting.inactive(sa)
            }
            else -> return false
        }
        return true
    }

    /**
     * Every Adventure option of a card projects to one `CastAdventure`. Several
     * permissions can each list one; a payable option wins over an unpayable
     * one, otherwise the first Forge lists. The others are the same action.
     */
    @Suppress("LongParameterList") // source identity, legality inputs, and offer binding stay coupled.
    private fun addZoneAdventureOptions(
        fid: ForgeCardId,
        castable: List<SpellAbility>,
        snap: GsmSnapshot,
        builder: ActionsAvailableReq.Builder,
        bridge: GameBridge,
        player: Player,
        accounting: OfferAccounting,
        addOffer: (Action, PlayerAction, Int?, Int?, Int?) -> Unit,
    ) {
        val options =
            castable
                .withIndex()
                .filter { it.value.isAdventure }
                .map { Triple(it.index, it.value, canExecute(it.value, player)) }
                .sortedByDescending { it.third }
        var kept: SpellAbility? = null
        for ((abilityIndex, sa, executable) in options) {
            val emitted = kept
            if (emitted != null) {
                accountSameAction(accounting, emitted, sa)
            } else if (addZoneAdventureCast(fid, sa, abilityIndex, executable, snap, builder, bridge, player, accounting, addOffer)) {
                kept = sa
            }
        }
    }

    /**
     * An Adventure cast from a non-hand zone (the command zone, or exile, a
     * graveyard or the library under a permission) is the same
     * `CastAdventure` the hand offers: the card is the parent and the
     * Adventure's own cost carries any tax or permission cost. Routing it
     * through the `Cast` identity would collapse it into the creature's
     * offer. Returns whether an action was emitted.
     */
    @Suppress("LongParameterList") // source identity, legality inputs, and offer binding stay coupled.
    private fun addZoneAdventureCast(
        fid: ForgeCardId,
        sa: SpellAbility,
        abilityIndex: Int,
        executable: Boolean,
        snap: GsmSnapshot,
        builder: ActionsAvailableReq.Builder,
        bridge: GameBridge,
        player: Player,
        accounting: OfferAccounting,
        addOffer: (Action, PlayerAction, Int?, Int?, Int?) -> Unit,
    ): Boolean {
        val instanceId = bridge.getOrAllocInstanceId(fid).value
        val parentGrpId = snap.objects[fid]?.grpId ?: bridge.resolveGrpId(sa.hostCard, instanceId)
        sa.setActivatingPlayer(player)
        val action = buildAdventureAction(sa, player, instanceId, parentGrpId, checkLegality = false) ?: return false
        when {
            executable ->
                addOffer(
                    action,
                    PlayerAction.CastSpell(fid, abilityIndex, ability = sa),
                    null,
                    null,
                    linkedFaceGrpId(snap.boundCards[fid], action.actionType),
                )
            canPlay(sa) -> {
                builder.addInactiveActions(action.toBuilder().clearShouldStop())
                accounting.inactive(sa)
            }
            else -> return false
        }
        return true
    }

    /**
     * [dropped] projects to the action already emitted for [kept]. It is the same play when the player can tell
     * nothing apart between the two abilities; otherwise the play behind [dropped] is lost.
     */
    private fun accountSameAction(
        accounting: OfferAccounting,
        kept: SpellAbility,
        dropped: SpellAbility,
    ) {
        if (kept.offerShape() == dropped.offerShape()) {
            accounting.suppress(dropped, OfferSuppression.SameAction)
        } else {
            accounting.unaccounted(dropped, "its action equals another cast's of the card, which does something else")
        }
    }

    @Suppress("LongParameterList") // source identity, rail bucket, and legality inputs stay coupled.
    private fun buildZoneCastAction(
        fid: ForgeCardId,
        forgeCard: Card,
        sa: SpellAbility,
        rails: List<ZoneCastRail>,
        executable: Boolean,
        snap: GsmSnapshot,
        bridge: GameBridge,
        player: Player,
    ): Action.Builder? {
        val instanceId = bridge.getOrAllocInstanceId(fid).value
        val cardSnap = snap.objects[fid]
        val sourceGrpId =
            cardSnap?.grpId
                ?: bridge.resolveGrpId(forgeCard, instanceId)
        val bound = snap.boundCards[fid]
        val rail = rails.firstOrNull { it.saPredicate(sa) }
        val omit = rail?.omitGrpIdAndFacetId == true
        val actionGrpId =
            when (rail?.grpIdMode) {
                ZoneCastGrpIdMode.OtherSide -> cardSnap?.othersideGrpId?.takeIf { it > 0 } ?: sourceGrpId
                else -> sourceGrpId
            }
        val actionFacetId =
            when {
                rail?.grpIdMode == ZoneCastGrpIdMode.OtherSide && cardSnap?.othersideGrpId?.takeIf { it > 0 } != null ->
                    bridge.getOrAllocInstanceId(FrameIdResolver.disturbBackForgeId(fid)).value
                else -> instanceId
            }

        val actionBuilder =
            Action
                .newBuilder()
                .setActionType(ActionType.Cast)
                .setInstanceId(instanceId)
        if (executable) {
            actionBuilder.setShouldStop(ShouldStopEvaluator.shouldStop(ActionType.Cast))
        }
        if (!omit) {
            actionBuilder.setGrpId(actionGrpId)
            actionBuilder.setFacetId(actionFacetId)
        }
        if (rail?.emitAlternativeSourceZcid == true) {
            actionBuilder.setAlternativeSourceZcid(instanceId)
        }

        // A cost granted by another object (an AlternativeCost static, or a
        // keyword such as Blitz added by a static) has no rail and no row on
        // the card itself; the granting object's row identifies the offer.
        // A rail that binds granted keywords takes the shared lookup order.
        val grantedAlternativeGrpId =
            when {
                rail == null ->
                    GrantedAlternativeCosts.abilityGrpId(sa, player, bridge)
                        ?: bridge.abilityIdentities.grantedKeywordAbilityGrpId(sa)?.takeIf { it > 0 }
                rail.bindsGrantedKeyword ->
                    CastRails
                        .lookupGrantableKeywordRow(
                            rail.kind.keywordBaseId,
                            grantedLookup = { bridge.abilityIdentities.grantedKeywordAbility(sa) },
                            ownRow = { bound?.altCost(rail.kind.keywordBaseId)?.abilityGrpId },
                        )?.also { bridge.abilityIdentities.ledger.record(AbilityIdentityLedger.Site.CastRail, it) }
                        ?.valueOrNull()
                else -> null
            }
        if (grantedAlternativeGrpId == null && GrantedAlternativeCosts.lifeCostGrant(sa) != null) return null
        when {
            rail != null && grantedAlternativeGrpId == null ->
                configureZoneCastRailShape(actionBuilder, sa, rail, bound, player, bridge.abilityIdentities.ledger)
            grantedAlternativeGrpId != null -> {
                actionBuilder.setAlternativeGrpId(grantedAlternativeGrpId)
                emitAltCostManaCost(actionBuilder, sa, player, abilityGrpIdEcho = grantedAlternativeGrpId)
            }
            else -> if (!configureZoneCastFallback(actionBuilder, sa, bound, player, bridge)) return null
        }
        return actionBuilder
    }

    /**
     * Gives every active cast its `autoTapSolution`, whichever path emitted it: a plain, alternative-cost,
     * other-face, door or zone cast. The solution pays the cost of the ability the offer submits (an
     * alternative or face cost, not the printed one); a free cast and a cast Forge's plan cannot pay
     * carry none. [offers] and the builder's actions are in the same order.
     */
    private fun attachCastAutoTapSolutions(
        builder: ActionsAvailableReq.Builder,
        offers: MutableList<ActionOffer>,
        player: Player,
        autoTapForCost: (Player, SpellAbility, ManaCost) -> AutoTapSolution?,
    ) {
        for ((index, offer) in offers.withIndex()) {
            val ability = (offer.command as? PlayerAction.CastSpell)?.ability ?: continue
            val cost = CastDisplayCost.of(ability, player)?.takeUnless { it.isNoCost } ?: continue
            val solution = autoTapForCost(player, ability, cost) ?: continue
            check(builder.getActions(index) == offer.action) { "An active action is out of step with its offer" }
            val action =
                offer.action
                    .toBuilder()
                    .setAutoTapSolution(solution)
                    .build()
            builder.setActions(index, action)
            offers[index] = offer.copy(action = action)
        }
    }

    /**
     * Zones outside hand and battlefield whose cards may hold a priority action, in
     * emission order. Zone casts, zone mana abilities and zone activated abilities all walk
     * this list.
     */
    private val nonHandSourceZones: List<Int> =
        listOf(
            ZoneIds.EXILE,
            ZoneIds.P1_GRAVEYARD,
            ZoneIds.P2_GRAVEYARD,
            ZoneIds.COMMAND,
            ZoneIds.P1_LIBRARY,
            ZoneIds.P2_LIBRARY,
        )

    /** Cast rail buckets for [addZoneCastActionsFromSnap], one per [nonHandSourceZones] entry.
     *  Zones without rails (command, library) still iterate, so their cards hit the
     *  fallback path — historically commander-cast shape. */
    private val zoneRailBuckets: List<Pair<Int, List<ZoneCastRail>>> =
        nonHandSourceZones.map { zoneId ->
            zoneId to
                when (zoneId) {
                    ZoneIds.EXILE -> CastRails.fromExile
                    ZoneIds.P1_GRAVEYARD, ZoneIds.P2_GRAVEYARD -> CastRails.fromGraveyard
                    else -> emptyList()
                }
        }

    /**
     * Mana abilities of [nonHandSourceZones] cards, such as one that exiles its source from a
     * graveyard. Candidates hold only abilities Forge lets this player activate from the card's
     * zone; one whose own cost cannot be paid stays inactive, as unpayable zone casts do.
     */
    private fun addZoneManaActionsFromSnap(
        seatId: Int,
        snap: GsmSnapshot,
        builder: ActionsAvailableReq.Builder,
        bridge: GameBridge,
        candidates: PriorityActionCandidates?,
        accounting: OfferAccounting,
        addOffer: (Action, PlayerAction, Int?, Int?, Int?) -> Unit,
    ) {
        val player = bridge.getPlayer(SeatId(seatId)) ?: return
        for (zoneId in nonHandSourceZones) {
            for (fid in snap.zones[zoneId]?.contents.orEmpty()) {
                val cardSnap = snap.objects[fid] ?: continue
                val forgeCard = bridge.findCard(fid) ?: continue
                val manaAbilities = candidates?.forCard(forgeCard)?.manaAbilities.orEmpty()
                if (manaAbilities.isEmpty()) continue
                val instanceId = bridge.getOrAllocInstanceId(fid).value
                val cardData = { c: Card -> snap.boundCards[ForgeCardId(c.id)]?.data }
                val registry = { c: Card, d: CardData? -> bridge.abilityRegistryFor(c, d) }
                for (
                manaAction in
                ActivatedActionEmitter.buildActivateManaActions(
                    forgeCard,
                    instanceId,
                    cardSnap.grpId,
                    cardData,
                    registry,
                    manaAbilities,
                    accounting,
                )
                ) {
                    if (canExecute(manaAction.ability, player)) {
                        addOffer(
                            manaAction.action,
                            PlayerAction.ActivateMana(fid, manaAction.abilityIndex, ability = manaAction.ability),
                            null,
                            null,
                            null,
                        )
                    } else {
                        builder.addInactiveActions(
                            ActivatedActionEmitter.buildInactiveActivateManaAction(
                                forgeCard,
                                manaAction.ability,
                                instanceId,
                                cardSnap.grpId,
                                cardData,
                                registry,
                                accounting::inactive,
                            ),
                        )
                    }
                }
            }
        }
    }

    /**
     * Activated non-mana abilities of [nonHandSourceZones] cards: Unearth, Embalm and
     * Eternalize from a graveyard, or a suspended card's ability in exile.
     *
     * Runs the same emitter as hand activations: each candidate whose `canPlay()` passes
     * (Forge enforces `ActivationZone$`, `SorcerySpeed$` and `IsPresent$` checks) becomes an
     * `Activate_add3` with `instanceId`, `abilityGrpId`, `uniqueAbilityId` and `manaCost`, plus an
     * `autoTapSolution` when the cost is payable. An unpayable activation stays inactive. The
     * companion's command-zone action has its own emitter, so its card is skipped here.
     *
     * The offer omits `grpId`, `facetId` and `shouldStop`. Arena's hand and graveyard
     * `Activate` offers carry all three; the omission and the same shape for exile, command
     * and library sources are tracked in #1030.
     */
    private fun addZoneActivatedActionsFromSnap(
        seatId: Int,
        snap: GsmSnapshot,
        builder: ActionsAvailableReq.Builder,
        bridge: GameBridge,
        candidates: PriorityActionCandidates?,
        activationOccurrences: Map<ForgeCardId, Map<SeatId, List<ActivatedAbilityOccurrence>>>,
        accounting: OfferAccounting,
        addOffer: (Action, PlayerAction, Int?, Int?) -> Unit,
        autoTapForCost: (Player, SpellAbility, ManaCost) -> AutoTapSolution?,
    ) {
        val player = bridge.getPlayer(SeatId(seatId)) ?: return
        for (fid in nonHandSourceZones.flatMap { snap.zones[it]?.contents.orEmpty() }) {
            val cardSnap = snap.objects[fid] ?: continue
            if (!cardSnap.hasNonManaActivatedAbilities) continue
            val forgeCard = bridge.findCard(fid) ?: continue
            val activations = candidates?.forCard(forgeCard)?.activations.orEmpty()
            if (activations.isEmpty() || activations.any(CompanionAction::matches)) continue
            ActivatedActionEmitter.emitPlayableNonManaActivatedAbilities(
                builder = builder,
                card = forgeCard,
                player = player,
                instanceId = { bridge.getOrAllocInstanceId(fid).value },
                grpId = { c -> if (c === forgeCard) cardSnap.grpId else bridge.resolveGrpId(c, bridge.instanceId(c)) },
                cardData = { id -> bridge.cardRepository.findByGrpId(id) },
                envelope = ActivatedActionEmitter.Envelope.ABILITY_ONLY,
                abilityRegistryLookup = { c, d -> bridge.abilityRegistryFor(c, d) },
                autoTapSolution = { sa, cost -> autoTapForCost(player, sa, cost) },
                abilities = activations,
                occurrences = activationOccurrences[fid]?.get(SeatId(seatId)).orEmpty(),
                onInactive = accounting::inactive,
                onActive = { action, abilityIndex, ability, abilityGrpId ->
                    addOffer(
                        action,
                        PlayerAction.ActivateAbility(fid, abilityIndex, ability = ability),
                        abilityGrpId.takeIf { it != 0 },
                        ability.id,
                    )
                },
            )
        }
    }

    private fun emitPlayLandAction(
        builder: ActionsAvailableReq.Builder,
        instanceId: Int,
        grpId: Int,
        canPlay: Boolean,
        includeCardFields: Boolean = true,
        onActive: (Action) -> Unit = {},
    ) {
        val actionBuilder =
            Action
                .newBuilder()
                .setActionType(ActionType.Play_add3)
                .setInstanceId(instanceId)
        if (includeCardFields) {
            actionBuilder.setGrpId(grpId).setFacetId(instanceId)
        }
        if (canPlay) {
            val action = actionBuilder.setShouldStop(ShouldStopEvaluator.shouldStop(ActionType.Play_add3)).build()
            builder.addActions(action)
            onActive(action)
        } else {
            builder.addInactiveActions(actionBuilder)
        }
    }

    /**
     * Configure a Cast action's keyword-specific fields per the rail's row in
     * [CastRails]. Reference fixtures live under data/puzzles/.
     * (plot-railway-brawler, foretell-demon-bolt, disturb-lunarch,
     * escape-glimpse-of-freedom). The rail descriptor encodes:
     *
     *  - `alternativeGrpId` source (Universal-149 vs per-card row from BoundCard)
     *  - `abilityGrpId` mode (None / FixedKeyword / EchoAlternative)
     *  - whether mana cost is emitted, and whether each ManaRequirement echoes
     *    the alternativeGrpId.
     *
     * `omitGrpIdAndFacetId` is honored by the caller before calling here.
     */
    private fun configureZoneCastRailShape(
        actionBuilder: Action.Builder,
        sa: SpellAbility,
        rail: ZoneCastRail,
        bound: BoundCard?,
        player: Player,
        ledger: AbilityIdentityLedger,
    ) {
        val altCosts = bound?.altCosts ?: emptyList()
        val altSource = rail.altGrpIdSource
        val needsCostAware =
            altSource is AltGrpIdSource.FromBoundCard && altSource.lookupMode == LookupMode.CostAware
        val lookupPairs = if (needsCostAware) altCostLookupPairs(sa) else emptyList()
        val altGrpId = resolveAltGrpId(rail, altCosts, lookupPairs, ledger)
        if (altGrpId > 0) actionBuilder.setAlternativeGrpId(altGrpId)

        val abilityGrpId =
            when (val mode = rail.abilityGrpIdMode) {
                AbilityGrpIdMode.None -> 0
                is AbilityGrpIdMode.FixedKeyword -> mode.baseId
                AbilityGrpIdMode.EchoAlternative -> altGrpId
            }
        if (abilityGrpId > 0) actionBuilder.setAbilityGrpId(abilityGrpId)

        if (rail.emitManaCost) {
            emitAltCostManaCost(
                actionBuilder,
                sa,
                player,
                abilityGrpIdEcho = if (rail.echoAlternativeOnMana) altGrpId else 0,
            )
        }
    }

    /**
     * Fallback for zone-cast SAs that don't match any [CastRails] rail —
     * unrecognized alt-costs (Madness) and no-alt zone casts
     * (commander, etc.). Emit printed mana cost from [CardData] when there's
     * no alt cost; otherwise emit effective SA cost with optional abilityGrpId
     * lookup. Best-effort shape until a CastRails row lands for the keyword.
     */
    private fun configureZoneCastFallback(
        actionBuilder: Action.Builder,
        sa: SpellAbility,
        bound: BoundCard?,
        player: Player,
        bridge: GameBridge,
    ): Boolean {
        val altCost = sa.alternativeCost
        val keywordId = altCost?.let { KeywordAbilityIds.fromForgeAltCostName(it.name) }
        val boundAbilityGrpId = keywordId?.let { bound?.altCost(it)?.abilityGrpId } ?: 0
        when {
            boundAbilityGrpId > 0 -> {
                actionBuilder.setAbilityGrpId(boundAbilityGrpId)
                emitAltCostManaCost(actionBuilder, sa, player, abilityGrpIdEcho = 0)
            }
            // A keyword or face-down cast with no bound row, such as More Than Meets the Eye or morph from the
            // command zone, carries the ability's own keyword row; without one it would take the printed cast's
            // identity, so it is not offered.
            altCost != null || sa.keyword != null || sa.isCastFaceDown -> {
                val keywordRow = keywordRowFallback(sa, bridge)
                if (keywordRow <= 0) return false
                actionBuilder.setAlternativeGrpId(keywordRow)
                emitAltCostManaCost(actionBuilder, sa, player, abilityGrpIdEcho = keywordRow)
            }
            else -> actionBuilder.addAllManaCost(CastDisplayCost.requirements(sa, player, bound?.data))
        }
        return true
    }

    /** Emit the SA's displayed mana cost; echo [abilityGrpIdEcho] on each
     *  ManaRequirement when non-zero (the per-card alt-cost ability id is
     *  what the client tags every mana symbol with for keyword-cost casts). */
    private fun emitAltCostManaCost(
        actionBuilder: Action.Builder,
        sa: SpellAbility,
        player: Player,
        abilityGrpIdEcho: Int,
    ) {
        actionBuilder.addAllManaCost(CastDisplayCost.requirements(sa, player, null, abilityGrpIdEcho.takeIf { it > 0 }))
    }

    private fun isMdfcBackSpell(sa: SpellAbility): Boolean = sa.hostCard?.isModal == true && sa.cardStateName == CardStateName.Backside

    @Suppress("LongParameterList") // face identity, legality inputs, and exact-source callbacks stay coupled.
    private fun addMdfcFaceActions(
        card: Card,
        player: Player,
        instanceId: Int,
        parentGrpId: Int,
        cardRepository: CardRepository?,
        builder: ActionsAvailableReq.Builder,
        checkLegality: Boolean,
        castable: List<SpellAbility> = getAllCastableAbilities(card, player, checkTiming = checkLegality),
        mdfcLandAbility: LandAbility? = buildMdfcBackLandAbility(card),
        accounting: OfferAccounting? = null,
        onCast: (Action, Int, SpellAbility) -> Unit = { _, _, _ -> },
        onLand: (Action) -> Unit = {},
    ) {
        if (!card.isModal || !card.hasState(CardStateName.Backside)) return

        val backSpell = castable.firstOrNull { isMdfcBackSpell(it) && GrantedAlternativeCosts.lifeCostGrant(it) == null }
        if (backSpell != null) {
            val action = buildMdfcSpellAction(backSpell, player, instanceId, parentGrpId, cardRepository)
            if (action != null) {
                if (!checkLegality || canExecute(backSpell, player)) {
                    builder.addActions(action)
                    val index = castable.indexOfFirst { it === backSpell }
                    check(!checkLegality || index >= 0) { "MDFC spell ability is absent from its candidate set" }
                    onCast(action, index.coerceAtLeast(0), backSpell)
                } else if (canPlay(backSpell)) {
                    builder.addInactiveActions(action)
                    accounting?.inactive(backSpell)
                }
            }
        }

        val landAbility = mdfcLandAbility
        if (landAbility != null) {
            landAbility.activatingPlayer = player
            val canPlay = checkLegality && canPlay(landAbility)
            val action =
                Action
                    .newBuilder()
                    .setActionType(ActionType.PlayMdfc)
                    .setInstanceId(instanceId)
                    .setShouldStop(ShouldStopEvaluator.shouldStop(ActionType.PlayMdfc))
            if (canPlay) {
                val built = action.build()
                builder.addActions(built)
                onLand(built)
                accounting?.active(landAbility)
            } else if (checkLegality) {
                builder.addInactiveActions(action)
                accounting?.inactive(landAbility)
            }
        }
    }

    private fun buildMdfcSpellAction(
        sa: SpellAbility,
        player: Player,
        instanceId: Int,
        parentGrpId: Int,
        cardRepository: CardRepository?,
    ): Action? {
        if (!ActionAvailability.hasLegalTargetsAndModes(sa)) return null
        sa.setActivatingPlayer(player)
        val actionBuilder =
            Action
                .newBuilder()
                .setActionType(ActionType.CastMdfc)
                .setInstanceId(instanceId)
                .setSourceId(instanceId)
                .setShouldStop(ShouldStopEvaluator.shouldStop(ActionType.CastMdfc))
        val abilityGrpId = resolveMdfcBackAbilityGrpId(sa, parentGrpId, cardRepository)
        if (abilityGrpId != 0) {
            actionBuilder.setAbilityGrpId(abilityGrpId)
        }
        actionBuilder.addAllManaCost(CastDisplayCost.requirements(sa, player, null, abilityGrpId.takeIf { it != 0 }))
        return actionBuilder.build()
    }

    private fun resolveMdfcBackAbilityGrpId(
        sa: SpellAbility,
        parentGrpId: Int,
        cardRepository: CardRepository?,
    ): Int {
        if (cardRepository == null) return 0
        val backName = sa.cardState?.name
        val backGrpId =
            backName?.let(cardRepository::findGrpIdByNameAnyFace)
                ?: cardRepository.findLinkedFaces(parentGrpId).firstOrNull { it != parentGrpId }
                ?: return 0
        return cardRepository
            .findByGrpId(backGrpId)
            ?.abilityIds
            ?.firstOrNull()
            ?.first ?: 0
    }

    private fun canPlay(sa: SpellAbility): Boolean =
        try {
            sa.canPlay()
        } catch (_: Exception) {
            false
        }

    /**
     * Naive single Cast action: instanceId + grpId + facetId + shouldStop +
     * displayed mana cost. No autoTap, no legality gate — naive frames embed
     * the human's potential casts during the AI's turn. The cast ability and
     * displayed cost come from the shared [choosePrimaryHandCastAbility] /
     * [displayedHandCastCost] so the naive list and the snapshot projection
     * agree on the same offer.
     */
    private fun buildNaiveCastAction(
        card: Card,
        sa: SpellAbility?,
        instanceId: Int,
        grpId: Int,
        player: Player,
        cardData: CardData?,
    ): Action =
        Action
            .newBuilder()
            .setActionType(ActionType.Cast)
            .setInstanceId(instanceId)
            .setGrpId(grpId)
            .setFacetId(instanceId)
            .setShouldStop(ShouldStopEvaluator.shouldStop(ActionType.Cast))
            .addAllManaCost(displayedHandCastCost(card, sa, player, cardData))
            .build()

    /**
     * Emit Adventure / Omen offers for a hand card. Both ride a Secondary
     * state (subtype "Adventure" or "Omen") and are independent of the main
     * face's castability. Called on every hand-cast path (affordable,
     * unaffordable, and no castable main face, such as an instant face on the
     * opponent's turn) so the secondary face surfaces regardless.
     *
     * Per-action-type field divergence: CastAdventure carries `grpId =
     * creature face` (the client rejects unknown grpIds on IsPrimaryCard=0
     * Adventure faces); CastOmen and CastLeftRoom/CastRightRoom omit
     * `grpId`. That asymmetry is intentional, not an oversight.
     */
    private fun addSecondaryFaceCastActions(
        card: Card,
        player: Player,
        instanceId: Int,
        grpId: Int,
        cardSnap: leyline.game.snapshot.CardSnapshot,
        builder: ActionsAvailableReq.Builder,
        castable: List<SpellAbility> = getAllCastableAbilities(card, player),
        accounting: OfferAccounting? = null,
        onActive: (Action, Int, SpellAbility) -> Unit = { _, _, _ -> },
    ) {
        if (cardSnap.isAdventureCard) {
            val adventureSa = castable.firstOrNull { it.isAdventure && GrantedAlternativeCosts.lifeCostGrant(it) == null }
            val advAction = adventureSa?.let { buildAdventureAction(it, player, instanceId, grpId, checkLegality = true) }
            if (advAction != null) {
                builder.addActions(advAction)
                onActive(advAction, castable.indexOfFirst { it === adventureSa }, adventureSa)
            } else {
                buildInactiveAdventureAction(card, player, instanceId, grpId)?.let {
                    builder.addInactiveActions(it)
                    adventureSa?.let { sa -> accounting?.inactive(sa) }
                }
            }
        }
        if (cardSnap.isOmenCard) {
            val omenSa = castable.firstOrNull { it.isOmen && GrantedAlternativeCosts.lifeCostGrant(it) == null }
            val omenAction = omenSa?.let { buildOmenAction(it, player, instanceId, checkLegality = true) }
            if (omenAction != null) {
                builder.addActions(omenAction)
                onActive(omenAction, castable.indexOfFirst { it === omenSa }, omenSa)
            } else {
                buildInactiveOmenAction(card, player, instanceId)?.let {
                    builder.addInactiveActions(it)
                    omenSa?.let { sa -> accounting?.inactive(sa) }
                }
            }
        }
    }

    private fun linkedFaceGrpId(
        bound: BoundCard?,
        actionType: ActionType,
    ): Int? {
        val role =
            when {
                actionType == ActionType.CastAdventure -> LinkedFaceRole.Adventure
                actionType == ActionType.CastOmen -> LinkedFaceRole.Omen
                else -> return null
            }
        return bound?.linkedFaces?.firstOrNull { it.role == role }?.grpId
    }

    /** Build a CastAdventure action for an adventure card, or null if not castable. */
    private fun buildAdventureAction(
        adventureSa: SpellAbility,
        player: Player,
        instanceId: Int,
        creatureGrpId: Int,
        checkLegality: Boolean,
    ): Action? {
        if (checkLegality) {
            adventureSa.setActivatingPlayer(player)
            val canCast = canExecute(adventureSa, player)
            if (!canCast) return null
        }

        // grpId = creature face — client can't resolve IsPrimaryCard=0 adventure
        // faces and rejects the action if grpId is unknown. manaCost from the
        // adventure SA provides the correct cost for the Choose One modal.
        return Action
            .newBuilder()
            .setActionType(ActionType.CastAdventure)
            .setInstanceId(instanceId)
            .setGrpId(creatureGrpId)
            .setShouldStop(ShouldStopEvaluator.shouldStop(ActionType.CastAdventure))
            .addAllManaCost(CastDisplayCost.requirements(adventureSa, player, null))
            .build()
    }

    /**
     * Emit one CastLeftRoom and/or CastRightRoom action per locked door whose
     * SA is castable. Each emit carries `actionType + instanceId + manaCost`
     * only — door identity is encoded by `actionType` alone (no grpId,
     * facetId, abilityGrpId, alternativeGrpId).
     *
     * From hand, Forge surfaces door SAs via `card.getSpells()` (the split-cast
     * shape — `cardStateName=LeftSplit/RightSplit`). From battlefield, the
     * locked door's SA comes from `card.getUnlockAbility(state)`.
     */
    private fun addRoomCastActions(
        card: Card,
        player: Player,
        instanceId: Int,
        builder: ActionsAvailableReq.Builder,
        checkLegality: Boolean,
        castable: List<SpellAbility> = getAllCastableAbilities(card, player, checkTiming = checkLegality),
        onInactive: (SpellAbility) -> Unit = {},
        onActive: (Action, Int, SpellAbility) -> Unit = { _, _, _ -> },
    ) {
        // Forge returns the locked doors as a hash set; the left door comes first.
        for (state in card.lockedRooms.sorted()) {
            val descriptor = RoomDoorCastDescriptors.forState(state) ?: continue
            val abilityIndex = castable.indexOfFirst { it.cardStateName == state }
            val sa = castable.getOrNull(abilityIndex) ?: continue
            sa.setActivatingPlayer(player)
            val canPay =
                if (checkLegality) {
                    canExecute(sa, player)
                } else {
                    true
                }
            val actionBuilder =
                Action
                    .newBuilder()
                    .setActionType(descriptor.actionType)
                    .setInstanceId(instanceId)
                    .setShouldStop(ShouldStopEvaluator.shouldStop(descriptor.actionType))
                    .addAllManaCost(CastDisplayCost.requirements(sa, player, null))
            if (canPay) {
                val action = actionBuilder.build()
                builder.addActions(action)
                onActive(action, abilityIndex, sa)
            } else {
                builder.addInactiveActions(actionBuilder)
                onInactive(sa)
            }
        }
    }

    private fun addSplitCastActions(
        card: Card,
        player: Player,
        instanceId: Int,
        builder: ActionsAvailableReq.Builder,
        castable: List<SpellAbility>,
        cardRepository: CardRepository,
        accounting: OfferAccounting,
        onActive: (Action, Int, SpellAbility, Int) -> Unit,
    ) {
        for (state in listOf(CardStateName.LeftSplit, CardStateName.RightSplit)) {
            val abilityIndex = castable.indexOfFirst { it.cardStateName == state && it.alternativeCost == null }
            val sa = castable.getOrNull(abilityIndex) ?: continue
            val faceName = card.getState(state)?.name ?: continue
            val parentName = card.getOriginalState(CardStateName.Original)?.name ?: continue
            val parentGrpId = cardRepository.findGrpIdByName(parentName) ?: continue
            val faceGrpId =
                cardRepository.findLinkedFaces(parentGrpId).singleOrNull {
                    cardRepository.findNameByGrpId(it) == faceName
                } ?: continue
            sa.setActivatingPlayer(player)
            val action =
                Action
                    .newBuilder()
                    .setActionType(ActionType.Cast)
                    .setInstanceId(instanceId)
                    .setGrpId(faceGrpId)
                    .setFacetId(instanceId)
                    .setShouldStop(ShouldStopEvaluator.shouldStop(ActionType.Cast))
                    .addAllManaCost(CastDisplayCost.requirements(sa, player, null))
            val canCast = canExecute(sa, player)
            if (canCast) {
                val built = action.build()
                builder.addActions(built)
                onActive(built, abilityIndex, sa, faceGrpId)
            } else {
                builder.addInactiveActions(action)
                accounting.inactive(sa)
            }
        }
    }

    /**
     * Emit one `Special_TurnFaceUp_add3` action per Forge turn-face-up ability
     * of a supported face-down permanent. A manifested card with morph has two:
     * its mana cost (a creature card) and its morph cost (CR 701.40b–c). Each
     * action's `alternativeGrpId` names the ability whose cost it charges, and
     * `manaCost` comes from that ability.
     *
     * Field divergence from regular Cast / Activate: no `grpId`, no
     * `facetId` — the action-type alone identifies the target permanent
     * (sibling pattern to CastOmen / CastLeftRoom).
     */
    private fun addSpecialTurnFaceUpActions(
        card: Card,
        player: Player,
        instanceId: Int,
        cardData: CardData?,
        fallbackAlternativeGrpId: (SpellAbility) -> Int,
        abilityRegistryLookup: (Card, CardData?) -> AbilityRegistry?,
        builder: ActionsAvailableReq.Builder,
        abilities: List<SpellAbility> = getNonManaActivatedAbilities(card, player),
        accounting: OfferAccounting? = null,
        onActive: (Action, Int, SpellAbility) -> Unit = { _, _, _ -> },
    ) {
        val registry by lazy { abilityRegistryLookup(card, cardData) }
        abilities.forEachIndexed { abilityIndex, turnFaceUpSa ->
            if (!turnFaceUpSa.isTurnFaceUp) return@forEachIndexed
            turnFaceUpSa.setActivatingPlayer(player)
            val alternativeGrpId = registry?.forSpellAbility(turnFaceUpSa.definitionId) ?: fallbackAlternativeGrpId(turnFaceUpSa)
            if (alternativeGrpId == 0) {
                accounting?.unaccounted(turnFaceUpSa, "no catalog row identifies the turn-face-up action")
                return@forEachIndexed
            }
            val actionBuilder =
                Action
                    .newBuilder()
                    .setActionType(ActionType.SpecialTurnFaceUp_add3)
                    .setInstanceId(instanceId)
                    .setAlternativeGrpId(alternativeGrpId)
                    .setAlternativeSourceZcid(instanceId)
                    .setShouldStop(ShouldStopEvaluator.shouldStop(ActionType.SpecialTurnFaceUp_add3))
                    .addAllManaCost(CastDisplayCost.requirements(turnFaceUpSa, player, null, alternativeGrpId))
            if (canExecute(turnFaceUpSa, player)) {
                val action = actionBuilder.build()
                builder.addActions(action)
                onActive(action, abilityIndex, turnFaceUpSa)
            } else {
                builder.addInactiveActions(actionBuilder)
                accounting?.inactive(turnFaceUpSa)
            }
        }
    }

    /**
     * Client identity for a turn-face-up ability the card's ability registry does not name,
     * chosen by the ability's own rail rather than by how the card was turned face down.
     *
     * - Morph and disguise: the card's own keyword row.
     * - A manifested creature card turned up for its mana cost: the manifest dread ability,
     *   for both ordinary manifest and manifest dread.
     * - A cloaked creature card turned up for its mana cost: the projected Ward {2} row,
     *   since cloak has no printed turn-up row.
     */
    private fun turnFaceUpFallbackGrpId(
        sa: SpellAbility,
        cardGrpId: Int,
        repository: CardRepository,
    ): Int =
        when {
            sa.isMorphUp -> repository.findKeywordAbilityGrpId(cardGrpId, KeywordAbilityIds.MORPH) ?: 0
            sa.isDisguiseUp -> repository.findKeywordAbilityGrpId(cardGrpId, KeywordAbilityIds.DISGUISE) ?: 0
            sa.isManifestUp -> KeywordAbilityIds.MANIFEST_DREAD
            sa.isCloakUp -> KeywordAbilityIds.WARD_TWO
            else -> 0
        }

    /**
     * Build a CastOmen action for an Omen-capable card, or null if not castable.
     * Mirrors [buildAdventureAction] but emits the minimal envelope —
     * `actionType + instanceId + manaCost` only. No grpId / facetId. The Omen
     * face is encoded by `actionType` alone (sibling: CastLeftRoom).
     */
    private fun buildOmenAction(
        omenSa: SpellAbility,
        player: Player,
        instanceId: Int,
        checkLegality: Boolean,
    ): Action? {
        if (checkLegality) {
            omenSa.setActivatingPlayer(player)
            val canCast = canExecute(omenSa, player)
            if (!canCast) return null
        }

        return Action
            .newBuilder()
            .setActionType(ActionType.CastOmen)
            .setInstanceId(instanceId)
            .setShouldStop(ShouldStopEvaluator.shouldStop(ActionType.CastOmen))
            .addAllManaCost(CastDisplayCost.requirements(omenSa, player, null))
            .build()
    }

    /** Build an inactive CastOmen action (unaffordable), or null if card has no Omen state. */
    private fun buildInactiveOmenAction(
        card: Card,
        player: Player,
        instanceId: Int,
    ): Action? {
        val omenState = card.getState(CardStateName.Secondary) ?: return null
        val omenSa = omenState.nonManaAbilities?.firstOrNull() ?: return null
        omenSa.setActivatingPlayer(player)
        if (!omenSa.canPlay()) return null
        return Action
            .newBuilder()
            .setActionType(ActionType.CastOmen)
            .setInstanceId(instanceId)
            .addAllManaCost(CastDisplayCost.requirements(omenSa, player, null))
            .build()
    }

    /** Build an inactive CastAdventure action (unaffordable), or null if card has no adventure state. */
    private fun buildInactiveAdventureAction(
        card: Card,
        player: Player,
        instanceId: Int,
        creatureGrpId: Int,
    ): Action? {
        val adventureState = card.getState(CardStateName.Secondary) ?: return null
        val adventureSa = adventureState.nonManaAbilities?.firstOrNull() ?: return null
        adventureSa.setActivatingPlayer(player)
        // Only emit inactive if the adventure is legal but unaffordable
        if (!adventureSa.canPlay()) return null
        return Action
            .newBuilder()
            .setActionType(ActionType.CastAdventure)
            .setInstanceId(instanceId)
            .setGrpId(creatureGrpId)
            .addAllManaCost(CastDisplayCost.requirements(adventureSa, player, null))
            .build()
    }

    /**
     * Hand-zone alternative casts: one [Action] per castable ability of the card
     * that is not [primary] and that no other hand family owns (an Adventure or
     * Omen face, a modal double-faced back face, an additional-cost option of
     * [primary]). A rail of [CastRails.handWithAltCost] matches when its
     * [HandWithAltCost.saPredicate] holds for the ability. Each action carries:
     *
     *  - `instanceId` = hand card iid, `grpId` = card grpId, `facetId` = iid
     *  - `abilityGrpId` = 0 (the alt-cost row is on `alternativeGrpId`)
     *  - `alternativeGrpId` = per-card row resolved per the rail's lookup mode,
     *    the granting static's row for a cost granted by another object
     *    ([GrantedAlternativeCosts]), or, for an ability no rail describes,
     *    the ability's own keyword row; the identity ledger counts that rail miss
     *  - `manaCost` entries echo `alternativeGrpId` on each slot
     *
     * An alternative cast the player cannot afford is an inactive action. One
     * with no row is unaccounted: its action would read as the printed cast.
     *
     * Madness and Flashback are intentionally NOT in
     * [CastRails.handWithAltCost] — they ride other rails (OptionalAction for
     * Madness, zone-cast for Flashback).
     */
    @Suppress("LongParameterList", "CyclomaticComplexMethod") // source identity, legality and exact-source callback.
    internal fun addHandAltCostCastActions(
        bridge: GameBridge,
        card: Card,
        player: Player,
        instanceId: Int,
        grpId: Int,
        altCosts: List<AltCostBinding>,
        builder: ActionsAvailableReq.Builder,
        castable: List<SpellAbility> = getAllCastableAbilities(card, player),
        primary: SpellAbility? = null,
        folded: List<SpellAbility> = emptyList(),
        accounting: OfferAccounting? = null,
        onActive: (Action, Int, SpellAbility) -> Unit = { _, _, _ -> },
    ) {
        val emitted = mutableMapOf<Pair<Int, List<ManaRequirement>>, SpellAbility>()
        // Payable casts claim an action identity before unpayable ones, so an unpayable twin cannot shadow them.
        val ordered = castable.withIndex().map { (index, sa) -> Triple(index, sa, canExecute(sa, player)) }.sortedBy { !it.third }
        for ((abilityIndex, sa, canPay) in ordered) {
            if (isUnsupportedLifeCostFaceCast(sa)) {
                accounting?.unaccounted(sa, "no cast rail represents a life-cost grant on a linked face")
                continue
            }
            // Another option of an additional-cost choice; its way's Cast asks for it after submission.
            if (folded.any { it === sa }) continue
            val rail = CastRails.handWithAltCost.firstOrNull { it.saPredicate(sa) }
            // A cost granted by another object's static has no hand rail.
            val grantedAlternativeGrpId = if (rail == null) GrantedAlternativeCosts.abilityGrpId(sa, player, bridge) else null
            if (grantedAlternativeGrpId == null && GrantedAlternativeCosts.lifeCostGrant(sa) != null) {
                accounting?.unaccounted(sa, "no catalog row identifies the life-cost grant")
                continue
            }
            if (rail == null && grantedAlternativeGrpId == null && !isUnrailedAlternativeCast(sa, primary)) continue
            val (payCost, railAlternativeGrpId) =
                when {
                    rail != null -> computeEffectiveCostForOffer(rail, sa, player, altCosts, bridge.abilityIdentities.ledger)
                    grantedAlternativeGrpId != null -> effectiveCostRequirements(sa, player) to 0
                    else ->
                        effectiveCostRequirements(sa, player) to
                            (bridge.abilityIdentities.grantedKeywordAbilityGrpId(sa) ?: keywordRowFallback(sa, bridge))
                }
            val alternativeGrpId =
                grantedAlternativeGrpId
                    ?: bridge.abilityIdentities.grantedKeywordAbilityGrpId(sa)
                    ?: railAlternativeGrpId.takeIf { it > 0 || rail == null }
                    ?: keywordRowFallback(sa, bridge, recordMiss = false)
            if (alternativeGrpId <= 0) {
                accounting?.unaccounted(sa, "no catalog row identifies the alternative cast")
                continue
            }
            val kept = emitted.putIfAbsent(alternativeGrpId to payCost, sa)
            if (kept != null) {
                accounting?.let { accountSameAction(it, kept, sa) }
                continue
            }

            val actionBuilder =
                Action
                    .newBuilder()
                    .setActionType(ActionType.Cast)
                    .setInstanceId(instanceId)
                    .setGrpId(grpId)
                    .setFacetId(instanceId)
                    .setAlternativeGrpId(alternativeGrpId)
            if (canPay) actionBuilder.setShouldStop(ShouldStopEvaluator.shouldStop(ActionType.Cast))

            payCost.forEach { actionBuilder.addManaCost(it.toBuilder().setAbilityGrpId(alternativeGrpId)) }
            if (canPay) {
                val action = actionBuilder.build()
                builder.addActions(action)
                onActive(action, abilityIndex, sa)
            } else {
                builder.addInactiveActions(actionBuilder)
                accounting?.inactive(sa)
            }
        }
    }

    /**
     * The ability's own keyword row, for an alternative cast no [CastRails] row describes, such as bestow or
     * prototype, or for a railed cast whose rail found no row. With [recordMiss], the ledger counts the cast as a
     * cast-rail miss; a rail that found no row has recorded its own miss.
     */
    private fun keywordRowFallback(
        sa: SpellAbility,
        bridge: GameBridge,
        recordMiss: Boolean = true,
    ): Int {
        if (recordMiss) {
            bridge.abilityIdentities.ledger.record(AbilityIdentityLedger.Site.CastRail, AbilityLookup.Missing(AbilityLookupMiss.NoRail))
        }
        return AbilityRegistry
            .resolveSpellAbility(
                sa,
                { bridge.cardRepository.findByGrpId(bridge.resolveGrpId(it)) },
                bridge::abilityRegistryFor,
            )?.abilityGrpId ?: 0
    }

    /**
     * A keyword cast of the card, such as bestow, prototype or More Than Meets the Eye, that no rail describes and
     * no other hand family offers: not [primary], an Adventure or Omen face, or a modal double-faced back face.
     */
    private fun isUnrailedAlternativeCast(
        sa: SpellAbility,
        primary: SpellAbility?,
    ): Boolean =
        sa !== primary &&
            sa.isSpell &&
            (sa.alternativeCost != null || sa.keyword != null) &&
            !isLinkedFaceCast(sa)

    /** A cast of an Adventure or Omen face or a modal double-faced back face, each offered by its own action. */
    private fun isLinkedFaceCast(sa: SpellAbility): Boolean = sa.isAdventure || sa.isOmen || isMdfcBackSpell(sa)

    private fun isUnsupportedLifeCostFaceCast(sa: SpellAbility): Boolean =
        isLinkedFaceCast(sa) && GrantedAlternativeCosts.lifeCostGrant(sa) != null

    /** A zone cast: the ability it submits, at [index] of the card's casts, and the option whose cost it shows. */
    private data class ZoneCast(
        val index: Int,
        val submitted: SpellAbility,
        val shown: SpellAbility,
    )

    /** One cast per way to cast the card; a way with an additional-cost choice is one cast for all its options. */
    private fun zoneCasts(
        castable: List<SpellAbility>,
        choices: AdditionalCostChoices,
    ): List<ZoneCast> =
        castable.withIndex().mapNotNull { (index, sa) ->
            val way = choices.wayOf(sa) ?: return@mapNotNull ZoneCast(index, sa, sa)
            if (way.submitted !== sa) return@mapNotNull null
            ZoneCast(index, sa, way.shown)
        }

    private fun computeEffectiveCostForOffer(
        rail: HandWithAltCost,
        sa: SpellAbility,
        player: Player,
        altCosts: List<AltCostBinding>,
        ledger: AbilityIdentityLedger,
    ): Pair<List<ManaRequirement>, Int> {
        if (rail.kind == AltCostKind.EMERGE) {
            val alternativeGrpId = resolveAltGrpId(rail, altCosts, emptyList(), ledger)
            val payCost =
                altCosts.firstOrNull { it.abilityGrpId == alternativeGrpId }?.manaCost.orEmpty().map { (color, count) ->
                    ManaRequirement
                        .newBuilder()
                        .addColor(color)
                        .setCount(count)
                        .build()
                }
            return payCost to alternativeGrpId
        }
        return effectiveCostRequirements(sa, player) to resolveAltGrpId(rail, altCosts, altCostLookupPairs(sa), ledger)
    }

    private fun effectiveCostRequirements(
        sa: SpellAbility,
        player: Player,
    ): List<ManaRequirement> =
        computeEffectiveCost(sa, player)?.takeIf { !it.isNoCost }?.let { forgeManaCostToRequirements(it) } ?: emptyList()

    internal fun passOnlyActions(): ActionsAvailableReq =
        ActionsAvailableReq
            .newBuilder()
            .addActions(Action.newBuilder().setActionType(ActionType.Pass))
            .build()

    @Suppress("LongParameterList")
    private fun buildAutoTapSolution(
        ability: SpellAbility,
        manaCost: ManaCost,
        player: Player,
        idResolver: (ForgeCardId) -> InstanceId,
        grpIdResolver: (Card) -> GrpId,
        cardDataLookup: (GrpId) -> CardData?,
        abilityRegistryLookup: (Card, CardData?) -> AbilityRegistry?,
    ): AutoTapSolution? =
        ActionAutoTapSupport.build(
            ability,
            manaCost,
            ActionBuildContext(player, idResolver, grpIdResolver, cardDataLookup, abilityRegistryLookup),
        )

    internal fun computeEffectiveCost(
        sa: SpellAbility,
        player: Player,
    ): forge.card.mana.ManaCost? = ActionManaCosts.computeEffectiveCost(sa, player)

    internal fun forgeManaCostToPairs(manaCost: forge.card.mana.ManaCost): List<Pair<ManaColor, Int>> =
        ActionManaCosts.forgeManaCostToPairs(manaCost)

    /**
     * Key for [LookupMode.CostAware] alt-cost row lookup: the ability's printed mana cost.
     * Bound rows carry printed costs, and cost-adjusting statics change only the amount paid.
     */
    internal fun altCostLookupPairs(sa: SpellAbility): List<Pair<ManaColor, Int>> =
        sa.payCosts
            ?.totalMana
            ?.takeIf { !it.isNoCost }
            ?.let(::forgeManaCostToPairs)
            .orEmpty()

    /**
     * Convert a Forge [ManaCost] into proto [ManaRequirement] entries on an action builder.
     *
     * When [abilityGrpId] is set, each [ManaRequirement] embeds it — client expects this
     * for hand-zone activated abilities (Channel, Ninjutsu, etc.) so the client can associate
     * cost display with the specific ability modal option.
     */
    private fun addManaCostFromForge(
        manaCost: forge.card.mana.ManaCost,
        actionBuilder: Action.Builder,
        abilityGrpId: Int? = null,
    ) = ActionManaCosts.addManaCostFromForge(manaCost, actionBuilder, abilityGrpId)

    internal fun forgeManaCostToRequirements(
        manaCost: forge.card.mana.ManaCost,
        abilityGrpId: Int? = null,
    ): List<ManaRequirement> = ActionManaCosts.forgeManaCostToRequirements(manaCost, abilityGrpId)

    internal fun producedToManaColor(produced: String): ManaColor? = ActionManaCosts.producedToManaColor(produced)

    /**
     * Strip an Action down to the minimal format used inside GSM embedded actions.
     *
     * GSM actions carry fewer fields than ActionsAvailableReq actions:
     * - Cast/CastAdventure/CastMdfc: instanceId + manaCost + cast-variant identity fields
     * - Play/PlayMdfc: instanceId
     * - ActivateMana: instanceId + abilityGrpId
     * - Activate: instanceId + abilityGrpId + manaCost + supplied nonzero uniqueAbilityId
     * - Pass/FloatMana: empty
     *
     * No grpId, facetId, shouldStop, or autoTapSolution.
     */
    @Suppress("ElseCaseInsteadOfExhaustiveWhen")
    fun stripActionForGsm(action: Action): Action {
        val b = Action.newBuilder().setActionType(action.actionType)
        if (action.actionType == ActionType.Cast ||
            action.actionType == ActionType.CastAdventure ||
            action.actionType == ActionType.CastMdfc
        ) {
            b.setInstanceId(action.instanceId)
            if (action.abilityGrpId != 0) b.setAbilityGrpId(action.abilityGrpId)
            if (action.sourceId != 0) b.setSourceId(action.sourceId)
            if (action.alternativeGrpId != 0) b.setAlternativeGrpId(action.alternativeGrpId)
            if (action.alternativeSourceZcid != 0) b.setAlternativeSourceZcid(action.alternativeSourceZcid)
            b.addAllManaCost(action.manaCostList)
        } else if (action.actionType == ActionType.Play_add3 || action.actionType == ActionType.PlayMdfc) {
            b.setInstanceId(action.instanceId)
        } else if (action.actionType == ActionType.ActivateMana || action.actionType == ActionType.Activate_add3) {
            b.setInstanceId(action.instanceId)
            if (action.abilityGrpId != 0) b.setAbilityGrpId(action.abilityGrpId)
            if (action.actionType == ActionType.Activate_add3 && action.uniqueAbilityId != 0) {
                b.setUniqueAbilityId(action.uniqueAbilityId)
            }
            if (action.actionType == ActionType.Activate_add3) b.addAllManaCost(action.manaCostList)
        } else if (action.actionType == ActionType.SpecialTurnFaceUp_add3 || action.actionType == ActionType.Special_add3) {
            b.setInstanceId(action.instanceId)
            if (action.abilityGrpId != 0) b.setAbilityGrpId(action.abilityGrpId)
            if (action.alternativeGrpId != 0) b.setAlternativeGrpId(action.alternativeGrpId)
            if (action.alternativeSourceZcid != 0) b.setAlternativeSourceZcid(action.alternativeSourceZcid)
            b.addAllManaCost(action.manaCostList)
        } else if (action.actionType != ActionType.Pass && action.actionType != ActionType.FloatMana) {
            b.setInstanceId(action.instanceId)
        }
        return b.build()
    }
}
