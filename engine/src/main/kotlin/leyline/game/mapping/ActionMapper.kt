package leyline.game.mapping

import forge.card.CardStateName
import forge.card.mana.ManaCost
import forge.game.card.Card
import forge.game.player.Player
import forge.game.spellability.LandAbility
import forge.game.spellability.SpellAbility
import forge.game.staticability.StaticAbilityCantBeCast
import forge.game.staticability.StaticAbilityMode
import forge.game.zone.ZoneType
import leyline.bridge.ActionAvailability
import leyline.bridge.ActionManaCosts
import leyline.bridge.AdditionalCostChoices
import leyline.bridge.Affordability
import leyline.bridge.CompanionAction
import leyline.bridge.OfferAccounting
import leyline.bridge.OfferSuppression
import leyline.bridge.PriorityActionCandidates
import leyline.bridge.ProhibitedCast
import leyline.bridge.buildMdfcBackLandAbility
import leyline.bridge.canActivate
import leyline.bridge.getAllCastableAbilities
import leyline.bridge.getNonManaActivatedAbilities
import leyline.bridge.handoff.GameActionBridge.ActionOffer
import leyline.bridge.handoff.PlayerAction
import leyline.bridge.handoff.disambiguateActionCatalog
import leyline.bridge.handoff.forgeAbility
import leyline.bridge.hasAdditionalCostChoice
import leyline.bridge.isGrantedFreeCast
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
import leyline.game.state.splitFlashbackFace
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

    private class CollectedActions(
        val offers: List<ActionOffer>,
        val inactiveActions: List<Action>,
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
            builder.addInactiveActions(buildPlayLandAction(instanceId, cardSnap.grpId, canPlay = false))
        }

        // Hand cards: spells (Cast before Activate_add3 — client uses emission
        // order for text assignment), then CastAdventure per card. A land has no
        // Cast of its own, only its Adventure half.
        for (fid in hand) {
            val cardSnap = snap.objects[fid] ?: continue
            if (cardSnap.isLand && !cardSnap.isAdventureCard) continue
            val forgeCard = bridge.findCard(fid) ?: continue
            val instanceId = bridge.getOrAllocInstanceId(fid).value
            val grpId = cardSnap.grpId
            if (!cardSnap.isLand) {
                val castable = getAllCastableAbilities(forgeCard, player, checkTiming = false)
                builder.addActions(
                    buildNaiveCastAction(
                        card = forgeCard,
                        sa = ordinaryHandCast(forgeCard, classifyHandCasts(castable, player, bridge.cardRepository)),
                        instanceId = instanceId,
                        grpId = grpId,
                        player = player,
                        cardData = snap.boundCards[fid]?.data,
                    ),
                )
            }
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
                checkLegality = false,
                onInactive = { builder.addInactiveActions(it) },
                onCast = { action, _, _ -> builder.addActions(action) },
                onLand = { action, _ -> builder.addActions(action) },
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
        val collected =
            ActionAvailability.observing({ sa, verdict -> if (verdict == Affordability.Unsure) unsure += sa }) {
                val project = { collectActions(seatId, snap, bridge, priorityCandidates, activationOccurrences) }
                bridge.getGame()?.let { ActionAvailability.stableTapChecks(it, project) } ?: project()
            }
        for (offer in collected.offers) {
            val ability = offer.forgeAbility()
            if (ability != null && ability in unsure) bridge.affordabilityDiagnostics.recordOfferedWhileUnsure(ability)
        }
        // Only distinguishable offers can be selected. Publish their final actions in binding order.
        val catalog = disambiguateActionCatalog(collected.offers)
        if (catalog.dropped.isNotEmpty()) {
            bridge.abilityIdentities.ledger.recordIndistinguishableOffers(catalog.dropped)
        }
        val request = ActionsAvailableReq.newBuilder()
        for (offer in catalog.offers) request.addActions(offer.action)
        request.addAllInactiveActions(collected.inactiveActions)
        val accounting =
            if (accountCandidates) collected.accounting.result(collected.candidates, catalog.offers, catalog.dropped) else null
        return ActionProjection(request.build(), catalog.offers, accounting)
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod", "NoNameShadowing") // action families × zone-specific shapes.
    private fun collectActions(
        receiverSeatId: Int,
        snap: GsmSnapshot,
        bridge: GameBridge,
        priorityCandidates: PriorityActionCandidates?,
        activationOccurrences: Map<ForgeCardId, Map<SeatId, List<ActivatedAbilityOccurrence>>>,
    ): CollectedActions {
        // A controlling seat is offered the controlled player's actions with that player's resources (CR 723.5a).
        val seatId = snap.prioritySeatDecidedBy(SeatId(receiverSeatId)).value
        val inactiveActions = mutableListOf<Action>()
        val offers = mutableListOf<ActionOffer>()
        val player = bridge.getPlayer(SeatId(seatId))
        val candidates = priorityCandidates ?: bridge.getGame()?.let { game -> player?.let { PriorityActionCandidates.query(game, it) } }
        val accounting = OfferAccounting(player)
        val anonymousActivationSources = mutableSetOf<Int>()

        fun addOffer(
            action: Action,
            command: PlayerAction,
            stackAbilityGrpId: Int? = null,
            forgeAbilityId: Int? = null,
            spellGrpId: Int? = null,
        ) {
            // Payment fields may be omitted in a reply. Keep the first payable anonymous activation (Forge
            // lists each base cost before its alternatives), so the reply can only execute the price offered.
            val anonymous = action.abilityGrpId == 0 && action.uniqueAbilityId == 0 && action.alternativeGrpId == 0
            if (command is PlayerAction.ActivateAbility &&
                action.actionType == ActionType.Activate_add3 &&
                anonymous &&
                !anonymousActivationSources.add(action.instanceId)
            ) {
                command.ability?.let { accounting.suppress(it, OfferSuppression.MissingActivationIdentity) }
                return
            }
            val castCandidates =
                (command as? PlayerAction.CastSpell)
                    ?.ability
                    ?.hostCard
                    ?.let { candidates?.forCard(it)?.casts }
                    .orEmpty()
            offers += ActionOffer(action, command, stackAbilityGrpId, forgeAbilityId, spellGrpId, castCandidates.toList())
        }

        val handZoneId = ZoneIds.handOf(seatId)
        // Cards in another player's hand join when the priority candidates hold them:
        // Forge grants this player a play permission on them (Sen Triplets).
        val playableOtherHands =
            ZoneIds.hands
                .filter { it != handZoneId }
                .flatMap { snap.zones[it]?.contents.orEmpty() }
                .filter { fid -> bridge.findCard(fid)?.let { candidates?.contains(it) } == true }
        val hand = snap.zones[handZoneId]?.contents.orEmpty() + playableOtherHands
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

        // Only public, face-up permanents can be identified as the reason here.
        // Forge evaluates the static, including its zone, named card and mana exceptions.
        val restrictions by lazy {
            snap.objects.filterValues { it.isOnBattlefield && !it.isFaceDown }.keys.flatMap { fid ->
                bridge
                    .findCard(fid)
                    ?.staticAbilities
                    .orEmpty()
                    .filter { it.checkConditions(StaticAbilityMode.CantBeActivated) }
                    .map { fid to it }
            }
        }

        fun forbiddenBy(ability: SpellAbility): Int? {
            if (player == null || !ability.isActivatedAbility || ability.isTrigger) return null
            val source =
                restrictions.firstOrNull { (_, rule) ->
                    StaticAbilityCantBeCast.applyCantBeActivatedAbility(rule, ability, ability.hostCard, player)
                } ?: return null
            return bridge.getOrAllocInstanceId(source.first).value
        }

        // --- Battlefield: ActivateMana + Activate ---
        for (fid in battlefield) {
            val card = snap.objects[fid] ?: continue
            val controlled = card.controller.value == seatId
            val plays = candidates?.forCard(fid)
            if (!controlled && plays == null) continue

            val instanceId = bridge.getOrAllocInstanceId(fid).value
            val grpId = card.grpId

            if (card.hasManaAbilities) {
                val forgeCard = bridge.findCard(fid) ?: continue
                val playableMana = plays?.manaAbilities.orEmpty()
                for (
                manaAction in
                ActivatedActionEmitter.buildActivateManaActions(
                    forgeCard,
                    instanceId,
                    grpId,
                    { c -> snap.boundCards[ForgeCardId(c.id)]?.data },
                    { c, d -> bridge.abilityRegistryFor(c, d) },
                    playableMana,
                    accounting,
                )
                ) {
                    addOffer(
                        manaAction.action,
                        PlayerAction.ActivateMana(fid, manaAction.abilityIndex, ability = manaAction.ability),
                    )
                }
                if (controlled && (card.tapped || (!card.isFaceDown && playableMana.size != forgeCard.manaAbilities.size))) {
                    inactiveActions.addAll(
                        ActivatedActionEmitter.buildInactiveActivateManaActions(
                            forgeCard,
                            instanceId,
                            grpId,
                            { c -> snap.boundCards[ForgeCardId(c.id)]?.data },
                            { c, d -> bridge.abilityRegistryFor(c, d) },
                            accounting::inactive,
                            includeUnattributed = card.tapped,
                            forbiddenBy = { if (card.isFaceDown) null else forbiddenBy(it) },
                        ),
                    )
                }
            }

            if (card.hasNonManaActivatedAbilities) {
                val forgeCard = bridge.findCard(fid) ?: continue
                val player = bridge.getPlayer(SeatId(seatId)) ?: continue
                ActivatedActionEmitter.emitPlayableNonManaActivatedAbilities(
                    inactiveActions = inactiveActions,
                    card = forgeCard,
                    player = player,
                    instanceId = { instanceId },
                    grpId = { c -> if (c === forgeCard) grpId else bridge.resolveGrpId(c, bridge.instanceId(c)) },
                    cardData = { id -> bridge.cardRepository.findByGrpId(id) },
                    abilityRegistryLookup = { c, d -> bridge.abilityRegistryFor(c, d) },
                    missingRowLedger = bridge.abilityIdentities.ledger,
                    autoTapSolution = { sa, cost -> autoTapForCost(player, sa, cost) },
                    skipSpecialTurnFaceUp = true,
                    forbiddenBy = { if (!controlled || card.isFaceDown) null else forbiddenBy(it) },
                    abilities = plays?.activations.orEmpty(),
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

        // Battlefield unlocks use the door's CastLeftRoom or CastRightRoom envelope.
        // Forge supplies the exact unlock ability when that action is available.
        for (fid in battlefield) {
            val cardSnap = snap.objects[fid] ?: continue
            if (cardSnap.controller.value != seatId) continue
            if (!cardSnap.isRoom) continue
            val player = bridge.getPlayer(SeatId(seatId)) ?: continue
            val forgeCard = bridge.findCard(fid) ?: continue
            val castable = candidates?.forCard(forgeCard)?.casts?.takeIf { it.isNotEmpty() } ?: continue
            val instanceId = bridge.getOrAllocInstanceId(fid).value
            addRoomCastActions(
                forgeCard,
                player,
                instanceId,
                inactiveActions,
                castable = castable,
                accounting = accounting,
            ) { action, abilityIndex, ability ->
                addOffer(action, PlayerAction.CastSpell(fid, abilityIndex, ability = ability))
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
                inactiveActions = inactiveActions,
                abilities = candidates?.forCard(forgeCard)?.activations ?: emptyList(),
                accounting = accounting,
                onActive = { action, abilityIndex, ability ->
                    addOffer(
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
            val canPlayLand = landAbility?.canPlay() == true
            val action = buildPlayLandAction(instanceId, grpId, canPlayLand)
            if (canPlayLand) addOffer(action, PlayerAction.PlayLand(fid, landAbility)) else inactiveActions.add(action)
            landAbility?.let { if (canPlayLand) accounting.active(it) else accounting.inactive(it) }
        }
        // Non-hand lands require Forge's explicit play permission.
        for ((zoneId, _) in zoneRailBuckets) {
            for (fid in snap.zones[zoneId]?.contents.orEmpty()) {
                val card = snap.objects[fid] ?: continue
                val forgeCard = bridge.findCard(fid) ?: continue
                val plays = candidates?.forCard(forgeCard) ?: continue
                if (card.isLand) {
                    plays.landAbility?.takeIf { it.canPlay() }?.let { land ->
                        val instanceId = bridge.getOrAllocInstanceId(fid).value
                        val action = buildPlayLandAction(instanceId, card.grpId, canPlay = true, includeCardFields = false)
                        addOffer(action, PlayerAction.PlayLand(fid, land))
                        accounting.active(land)
                    }
                }
                plays.mdfcLandAbility?.takeIf { it.canPlay() }?.let { back ->
                    val instanceId = bridge.getOrAllocInstanceId(fid).value
                    val action = buildMdfcLandAction(back, instanceId, card.grpId, bridge.cardRepository, canPlay = true)
                    addOffer(action, PlayerAction.PlayLand(fid, back))
                    accounting.active(back)
                }
            }
        }

        // --- Hand: spells (Cast + CastAdventure), including what Forge lets a land card be cast as ---
        for (fid in hand) {
            val cardSnap = snap.objects[fid] ?: continue
            val player = bridge.getPlayer(SeatId(seatId)) ?: continue
            val forgeCard = bridge.findCard(fid) ?: continue
            // Room spells in hand use the door-cast actions.
            if (cardSnap.isRoom) {
                val instanceId = bridge.getOrAllocInstanceId(fid).value
                addRoomCastActions(
                    forgeCard,
                    player,
                    instanceId,
                    inactiveActions,
                    castable = candidates?.forCard(forgeCard)?.casts ?: emptyList(),
                    accounting = accounting,
                ) { action, abilityIndex, ability ->
                    addOffer(action, PlayerAction.CastSpell(fid, abilityIndex, ability = ability))
                }
                continue
            }
            val castable = candidates?.forCard(forgeCard)?.casts ?: emptyList()
            if (forgeCard.isSplitCard) {
                val instanceId = bridge.getOrAllocInstanceId(fid).value
                SplitCastActions.add(
                    forgeCard,
                    player,
                    instanceId,
                    inactiveActions,
                    castable,
                    bridge,
                    accounting,
                ) { action, index, ability, faceGrpId ->
                    addOffer(
                        action,
                        PlayerAction.CastSpell(fid, index, ability = ability),
                        spellGrpId = faceGrpId,
                    )
                }
                continue
            }
            // A land is played, never cast as itself: its casts are an Adventure half or a face-down cast.
            val classified = classifyHandCasts(castable, player, bridge.cardRepository)
            val sa = if (cardSnap.isLand) null else ordinaryHandCast(forgeCard, classified)
            val instanceId = bridge.getOrAllocInstanceId(fid).value
            // Adventure and Omen faces are offered whether or not the card itself can be cast or paid for.
            val addLinkedFaceCasts = {
                addSecondaryFaceCastActions(
                    forgeCard,
                    player,
                    instanceId,
                    cardSnap.grpId,
                    cardSnap,
                    inactiveActions,
                    castable,
                    accounting,
                ) { action, index, ability ->
                    addOffer(
                        action,
                        PlayerAction.CastSpell(fid, index, ability = ability),
                        spellGrpId = linkedFaceGrpId(snap.boundCards[fid], action.actionType),
                    )
                }
            }
            val choices = AdditionalCostChoices.of(forgeCard, castable, player)
            choices.foldedInHand.filterNot { isUnsupportedGrantedFaceCast(it, bridge.cardRepository) }.forEach {
                accounting.suppress(it, OfferSuppression.AdditionalCostChoice)
            }

            fun addAlternatives() {
                addHandAltCostCastActions(
                    bridge = bridge,
                    card = forgeCard,
                    player = player,
                    instanceId = instanceId,
                    grpId = cardSnap.grpId,
                    altCosts = snap.boundCards[fid]?.altCosts ?: emptyList(),
                    inactiveActions = inactiveActions,
                    castable = castable,
                    classified = classified,
                    choices = choices,
                    accounting = accounting,
                    onActive = { action, index, ability ->
                        addOffer(action, PlayerAction.CastSpell(fid, index, ability = ability))
                    },
                )
            }
            // Keep the face-down choice first for clients that default to the first Cast.
            val preferAltCostFirst = castable.any { it.isCastFaceDown }
            if (preferAltCostFirst) addAlternatives()
            if (sa != null) {
                // Show the printed way and bind the option Forge can pay; the prompt chooses any additional cost.
                val submitted = choices.wayOf(sa)?.submitted ?: sa
                val abilityIndex = castable.indexOfFirst { it === submitted }
                val action =
                    Action
                        .newBuilder()
                        .setActionType(ActionType.Cast)
                        .setInstanceId(instanceId)
                        .setGrpId(cardSnap.grpId)
                        .setFacetId(instanceId)
                        .addAllManaCost(displayedHandCastCost(forgeCard, sa, player, snap.boundCards[fid]?.data))
                if (canExecute(submitted, player)) {
                    action.setShouldStop(ShouldStopEvaluator.shouldStop(ActionType.Cast))
                    addOffer(action.build(), PlayerAction.CastSpell(fid, abilityIndex, ability = submitted))
                } else {
                    emitInactiveCast(inactiveActions, action.build(), submitted, accounting)
                }
            } else if (!cardSnap.isLand && !cardSnap.isFaceDown && fid in snap.zones[handZoneId]?.contents.orEmpty()) {
                candidates
                    ?.prohibitedCasts(forgeCard)
                    ?.firstNotNullOfOrNull { buildProhibitedHandCast(it, player, snap, bridge) }
                    ?.let(inactiveActions::add)
            }
            if (!preferAltCostFirst) addAlternatives()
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
                checkLegality = true,
                onInactive = inactiveActions::add,
                castable = candidates?.forCard(forgeCard)?.casts ?: emptyList(),
                mdfcLandAbility = candidates?.forCard(forgeCard)?.mdfcLandAbility,
                accounting = accounting,
                onCast = { action, index, ability ->
                    addOffer(action, PlayerAction.CastSpell(fid, index, ability = ability))
                },
                onLand = { action, ability -> addOffer(action, PlayerAction.PlayLand(fid, ability)) },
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
                inactiveActions = inactiveActions,
                card = forgeCard,
                player = player,
                instanceId = { bridge.getOrAllocInstanceId(fid).value },
                grpId = { c -> if (c === forgeCard) cardSnap.grpId else bridge.resolveGrpId(c, bridge.instanceId(c)) },
                cardData = { id -> bridge.cardRepository.findByGrpId(id) },
                abilityRegistryLookup = { c, d -> bridge.abilityRegistryFor(c, d) },
                missingRowLedger = bridge.abilityIdentities.ledger,
                autoTapSolution = { sa, cost -> autoTapForCost(player, sa, cost) },
                abilities = candidates?.forCard(forgeCard)?.activations ?: emptyList(),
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

        // --- Zone casts (graveyard, exile, command) ---
        addZoneCastActionsFromSnap(seatId, snap, inactiveActions, bridge, candidates, accounting, ::addOffer)

        // --- Zone mana abilities (graveyard, exile, command, library) ---
        addZoneManaActionsFromSnap(seatId, snap, inactiveActions, bridge, candidates, accounting, ::addOffer)

        // --- Zone activated abilities (Unearth from a graveyard, a suspended card's ability in exile) ---
        addZoneActivatedActionsFromSnap(
            seatId,
            snap,
            inactiveActions,
            bridge,
            candidates,
            activationOccurrences,
            accounting,
            ::addOffer,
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
                        inactiveActions.add(action.build())
                        accounting.inactive(ability)
                    }
                }
            }
        }
        // Pass + FloatMana always available
        addOffer(Action.newBuilder().setActionType(ActionType.Pass).build(), PlayerAction.PassPriority)
        addOffer(Action.newBuilder().setActionType(ActionType.FloatMana).build(), PlayerAction.PassPriority)

        if (log.isTraceEnabled) {
            log.trace(
                "buildFromSnapshot: seat={} mana={} activate={} lands={} casts={} inactive={} total={}",
                seatId,
                offers.count { it.action.actionType == ActionType.ActivateMana },
                offers.count { it.action.actionType == ActionType.Activate_add3 },
                offers.count { it.action.actionType == ActionType.Play_add3 },
                offers.count { it.action.actionType == ActionType.Cast },
                inactiveActions.size,
                offers.size,
            )
        }

        if (player != null) attachCastAutoTapSolutions(offers, player, ::autoTapForCost)
        return CollectedActions(offers, inactiveActions, candidates, accounting)
    }

    internal data class HandCastCandidate(
        val ability: SpellAbility,
        val kind: HandCastKind,
        val rail: HandWithAltCost?,
    )

    internal enum class HandCastKind { Ordinary, Marked, OnlySelfPrice, LinkedFace, Other }

    /** Classify before selecting a printed cast; an allowed alternate must never stand in for a forbidden printed spell. */
    private fun classifyHandCasts(
        casts: List<SpellAbility>,
        player: Player,
        cards: CardRepository,
    ): List<HandCastCandidate> =
        casts.map { ability ->
            val rail = CastRails.handWithAltCost.firstOrNull { it.saPredicate(ability) }
            val kind =
                when {
                    isLinkedFaceCast(ability) -> HandCastKind.LinkedFace
                    rail?.kind == AltCostKind.GENERIC &&
                        ability.mayPlay == null &&
                        ability.cardState?.manaCost?.isNoCost == true -> HandCastKind.OnlySelfPrice
                    rail != null ||
                        ability.isSpell &&
                        (ability.alternativeCost != null || ability.keyword != null) ||
                        GrantedAlternativeCosts.paymentGrant(ability, cards) != null ||
                        GrantedAlternativeCosts.grantingStatic(ability, player) != null -> HandCastKind.Marked
                    ability.isSpell -> HandCastKind.Ordinary
                    else -> HandCastKind.Other
                }
            HandCastCandidate(ability, kind, rail)
        }

    private fun ordinaryHandCast(
        card: Card,
        classified: List<HandCastCandidate>,
    ): SpellAbility? {
        val ordinary = classified.filter { it.kind == HandCastKind.Ordinary }.map { it.ability }
        ordinary.firstOrNull { it.hasParam("WithoutManaCost") }?.let { return it }
        if (!hasAdditionalCostChoice(card)) {
            // A spell without a printed cost may already have an unmarked alias for its sole conditional price.
            return ordinary.firstOrNull() ?: classified.singleOrNull { it.kind == HandCastKind.OnlySelfPrice }?.ability
        }
        return ordinary.filter { it.mayPlay == null }.minByOrNull { it.payCosts?.totalMana?.cmc ?: Int.MAX_VALUE } ?: ordinary.firstOrNull()
    }

    /** The reason is the matched source itself, never an alias, originating card, or newly allocated object. */
    private fun buildProhibitedHandCast(
        cast: ProhibitedCast,
        player: Player,
        snap: GsmSnapshot,
        bridge: GameBridge,
    ): Action? {
        val source = ForgeCardId(cast.source.id)
        val sourceSnap = snap.objects[source] ?: return null
        if (!sourceSnap.isOnBattlefield ||
            !sourceSnap.isProjectable ||
            sourceSnap.isFaceDown ||
            sourceSnap.isPhasedOut ||
            sourceSnap.mergedToInstanceId != null
        ) {
            return null
        }
        if (source !in snap.zones[ZoneIds.BATTLEFIELD]?.contents.orEmpty() || bridge.findCard(source) !== cast.source) return null
        val sourceIid = bridge.peekInstanceId(source)?.takeIf { bridge.getForgeCardId(it) == source } ?: return null
        val spellId = ForgeCardId(cast.spell.hostCard.id)
        val spell = snap.boundCards[spellId] ?: return null
        val spellIid = bridge.peekInstanceId(spellId) ?: return null
        if (ActionAvailability.affordability(cast.spell, player, allowPreTargetChoices = false) != Affordability.Affordable) return null
        return Action
            .newBuilder()
            .setActionType(ActionType.Cast)
            .setInstanceId(spellIid.value)
            .setFacetId(spellIid.value)
            .setGrpId(spell.snapshot.grpId)
            .setDisqualifyingSourceId(sourceIid.value)
            .addAllManaCost(CastDisplayCost.requirements(cast.spell, player, spell.data))
            .build()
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
        inactiveActions: MutableList<Action>,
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
                val castable = candidates?.forCard(forgeCard)?.casts.orEmpty()
                addZoneRoomAndOmenCasts(fid, forgeCard, castable, inactiveActions, bridge, player, accounting, addOffer)
                val emitted = mutableMapOf<Triple<Int, Int, Int>, SpellAbility>()
                var backFace: SpellAbility? = null
                var adventuresDone = false
                val choices = AdditionalCostChoices.of(forgeCard, castable, player)
                choices.folded.forEach { accounting.suppress(it, OfferSuppression.AdditionalCostChoice) }
                for ((abilityIndex, sa, shown) in zoneCasts(castable, choices, forgeCard.isRoom)) {
                    if (sa.isAdventure) {
                        if (!adventuresDone) {
                            adventuresDone = true
                            addZoneAdventureOptions(fid, castable, snap, inactiveActions, bridge, player, accounting, addOffer)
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
                                    inactiveActions,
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
                            actionBuilder.grpId.takeIf { it != 0 && splitSpellFace(shown) != null },
                        )
                    } else {
                        emitInactiveCast(inactiveActions, actionBuilder.build(), sa, accounting)
                    }
                }
            }
        }
    }

    /** Dedicated face selectors must be emitted before the generic zone Cast key can merge them. */
    @Suppress("LongParameterList") // Same zone and exact-ability binding as the ordinary zone rail.
    private fun addZoneRoomAndOmenCasts(
        fid: ForgeCardId,
        card: Card,
        castable: List<SpellAbility>,
        inactive: MutableList<Action>,
        bridge: GameBridge,
        player: Player,
        accounting: OfferAccounting,
        addOffer: (Action, PlayerAction, Int?, Int?, Int?) -> Unit,
    ) {
        if (castable.isEmpty()) return
        val omens = castable.withIndex().filter { it.value.isOmen }
        if (!card.isRoom && omens.isEmpty()) return
        val instanceId = bridge.getOrAllocInstanceId(fid).value

        fun withFace(
            action: Action,
            ability: SpellAbility,
        ): Action {
            val face =
                ability.cardState?.name?.let { name ->
                    bridge.deckPrintings[card]?.let { bridge.cardRepository.findLinkedFaceByName(it, name) }
                        ?: bridge.cardRepository.findGrpIdByNameAnyFace(name)
                }
            return action
                .toBuilder()
                .setFacetId(instanceId)
                .apply { face?.let(::setGrpId) }
                .build()
        }

        fun offer(
            action: Action,
            index: Int,
            ability: SpellAbility,
        ) {
            val request = withFace(action, ability)
            addOffer(request, PlayerAction.CastSpell(fid, index, ability = ability), null, null, request.grpId.takeIf { it != 0 })
        }

        if (card.isRoom) {
            addRoomCastActions(
                card,
                player,
                instanceId,
                inactive,
                castable,
                accounting,
                preferPayable = true,
                onActive = ::offer,
            )
        }
        val omen =
            chooseDedicatedCast(omens.sortedByDescending { canExecute(it.value, player) }, accounting, includeResourceCosts = true)
                ?: return
        val action = buildOmenAction(omen.value, player, instanceId, checkLegality = false) ?: return
        if (canExecute(omen.value, player)) {
            offer(action, omen.index, omen.value)
        } else {
            emitInactiveCast(inactive, withFace(action, omen.value).toBuilder().clearShouldStop().build(), omen.value, accounting)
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
        inactiveActions: MutableList<Action>,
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
                inactiveActions.add(action)
                accounting.inactive(sa)
            }
            else -> return false
        }
        return true
    }

    /**
     * Publish one Adventure option per card, preferring a payable one. Do not
     * conflate other payments or permissions with the play that was retained.
     */
    @Suppress("LongParameterList") // source identity, legality inputs, and offer binding stay coupled.
    private fun addZoneAdventureOptions(
        fid: ForgeCardId,
        castable: List<SpellAbility>,
        snap: GsmSnapshot,
        inactive: MutableList<Action>,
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
                accountOtherDedicatedCast(accounting, emitted, sa, zonePermission = true)
            } else if (addZoneAdventureCast(fid, sa, abilityIndex, executable, snap, inactive, bridge, player, accounting, addOffer)) {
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
        inactiveActions: MutableList<Action>,
        bridge: GameBridge,
        player: Player,
        accounting: OfferAccounting,
        addOffer: (Action, PlayerAction, Int?, Int?, Int?) -> Unit,
    ): Boolean {
        val instanceId = bridge.getOrAllocInstanceId(fid).value
        val parentGrpId = snap.objects[fid]?.grpId ?: bridge.resolveGrpId(sa.hostCard, instanceId)
        sa.setActivatingPlayer(player)
        val action =
            buildAdventureAction(sa, player, instanceId, parentGrpId, checkLegality = false)
                ?.let { withAdventurePermission(it, sa, bridge) } ?: return false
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
                inactiveActions.add(action.toBuilder().clearShouldStop().build())
                accounting.inactive(sa)
            }
            else -> return false
        }
        return true
    }

    private fun withAdventurePermission(
        action: Action,
        sa: SpellAbility,
        bridge: GameBridge,
    ): Action {
        val zone = sa.hostCard?.zone?.zoneType
        if (zone != ZoneType.Exile && zone != ZoneType.Graveyard) return action
        val permission = sa.mayPlayOption?.takeIf { it.grantsZonePermissions() }?.ability ?: return action
        val abilityGrpId = GrantedAlternativeCosts.grantAbilityGrpId(permission, bridge.cardRepository) ?: return action
        return action
            .toBuilder()
            .setSourceId(bridge.instanceId(permission.hostCard))
            .setAbilityGrpId(abilityGrpId)
            .build()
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

    private fun emitInactiveCast(
        inactiveActions: MutableList<Action>,
        action: Action,
        ability: SpellAbility,
        accounting: OfferAccounting?,
    ) {
        inactiveActions.add(action)
        accounting?.inactiveCast(ability, action)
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
        val splitFaceGrpId =
            splitSpellFace(sa)?.let { state ->
                forgeCard.getState(state)?.name?.let { bridge.cardRepository.findLinkedFaceByName(sourceGrpId, it) }
            }
        if (splitFaceGrpId == null && splitFlashbackFace(sa) != null) return null
        val actionGrpId =
            if (rail?.grpIdMode == ZoneCastGrpIdMode.OtherSide) {
                cardSnap?.othersideGrpId?.takeIf { it > 0 } ?: sourceGrpId
            } else {
                splitFaceGrpId ?: sourceGrpId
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

        return configureZoneCastCost(actionBuilder, sa, rail, bound, player, bridge)
    }

    private fun splitSpellFace(sa: SpellAbility): CardStateName? =
        splitFlashbackFace(sa) ?: sa.cardStateName?.takeIf { state ->
            sa.hostCard?.let { it.isSplitCard && !it.isRoom } == true &&
                sa.alternativeCost == null &&
                sa.mayPlayOption?.grantsZonePermissions() == true &&
                (state == CardStateName.LeftSplit || state == CardStateName.RightSplit)
        }

    private fun configureZoneCastCost(
        actionBuilder: Action.Builder,
        sa: SpellAbility,
        rail: ZoneCastRail?,
        bound: BoundCard?,
        player: Player,
        bridge: GameBridge,
    ): Action.Builder? {
        // A cost granted by another object (an AlternativeCost static, or a
        // keyword such as Blitz added by a static) has no rail and no row on
        // the card itself; the granting object's row identifies the offer.
        // A rail that binds granted keywords takes the shared lookup order.
        val grantedAlternativeGrpId =
            when {
                // protocol: DynamicAbility.offer, Flashback.offer
                rail?.kind == AltCostKind.FLASHBACK && sa.keyword?.isIntrinsic == false ->
                    bridge.dynamicAbilities.flashbackId(sa) ?: return null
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
        if (grantedAlternativeGrpId == null && GrantedAlternativeCosts.resourceCostGrant(sa) != null) return null
        when {
            rail != null && grantedAlternativeGrpId == null ->
                configureZoneCastRailShape(actionBuilder, sa, rail, bound, player, bridge.abilityIdentities.ledger)
            grantedAlternativeGrpId != null -> {
                actionBuilder.setAlternativeGrpId(grantedAlternativeGrpId)
                if (rail?.abilityGrpIdMode == AbilityGrpIdMode.EchoAlternative) actionBuilder.setAbilityGrpId(grantedAlternativeGrpId)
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
     * carry none.
     */
    private fun attachCastAutoTapSolutions(
        offers: MutableList<ActionOffer>,
        player: Player,
        autoTapForCost: (Player, SpellAbility, ManaCost) -> AutoTapSolution?,
    ) {
        for ((index, offer) in offers.withIndex()) {
            val ability = (offer.command as? PlayerAction.CastSpell)?.ability ?: continue
            val cost = CastDisplayCost.of(ability, player)?.takeUnless { it.isNoCost } ?: continue
            val solution = autoTapForCost(player, ability, cost) ?: continue
            val action =
                offer.action
                    .toBuilder()
                    .setAutoTapSolution(solution)
                    .build()
            offers[index] = offer.copy(action = action)
        }
    }

    /**
     * Zones outside hand and battlefield whose cards may hold a priority action, in
     * emission order. Zone casts, zone mana abilities and zone activated abilities all walk
     * this list.
     */
    private val nonHandSourceZones: List<Int> =
        listOf(ZoneIds.EXILE) + ZoneIds.graveyards + ZoneIds.COMMAND + ZoneIds.libraries

    /** Cast rail buckets for [addZoneCastActionsFromSnap], one per [nonHandSourceZones] entry.
     *  Zones without rails (command, library) still iterate, so their cards hit the
     *  fallback path — historically commander-cast shape. */
    private val zoneRailBuckets: List<Pair<Int, List<ZoneCastRail>>> =
        nonHandSourceZones.map { zoneId ->
            zoneId to
                when (zoneId) {
                    ZoneIds.EXILE -> CastRails.fromExile
                    in ZoneIds.graveyards -> CastRails.fromGraveyard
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
        inactiveActions: MutableList<Action>,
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
                        inactiveActions.add(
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
     * `Activate_add3` carrying the source's identity like a battlefield offer
     * (protocol: Activate.source-identity), plus `shouldStop` and an `autoTapSolution` when
     * the cost is payable. An unpayable activation stays inactive. The companion's
     * command-zone action has its own emitter, so its card is skipped here.
     */
    private fun addZoneActivatedActionsFromSnap(
        seatId: Int,
        snap: GsmSnapshot,
        inactiveActions: MutableList<Action>,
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
                inactiveActions = inactiveActions,
                card = forgeCard,
                player = player,
                instanceId = { bridge.getOrAllocInstanceId(fid).value },
                grpId = { c -> if (c === forgeCard) cardSnap.grpId else bridge.resolveGrpId(c, bridge.instanceId(c)) },
                cardData = { id -> bridge.cardRepository.findByGrpId(id) },
                abilityRegistryLookup = { c, d -> bridge.abilityRegistryFor(c, d) },
                missingRowLedger = bridge.abilityIdentities.ledger,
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

    private fun buildPlayLandAction(
        instanceId: Int,
        grpId: Int,
        canPlay: Boolean,
        includeCardFields: Boolean = true,
    ): Action {
        val actionBuilder =
            Action
                .newBuilder()
                .setActionType(ActionType.Play_add3)
                .setInstanceId(instanceId)
        if (includeCardFields) {
            actionBuilder.setGrpId(grpId).setFacetId(instanceId)
        }
        if (canPlay) actionBuilder.setShouldStop(ShouldStopEvaluator.shouldStop(ActionType.Play_add3))
        return actionBuilder.build()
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
        checkLegality: Boolean,
        castable: List<SpellAbility> = getAllCastableAbilities(card, player, checkTiming = checkLegality),
        mdfcLandAbility: LandAbility? = buildMdfcBackLandAbility(card),
        accounting: OfferAccounting? = null,
        onInactive: (Action) -> Unit,
        onCast: (Action, Int, SpellAbility) -> Unit,
        onLand: (Action, LandAbility) -> Unit,
    ) {
        if (!card.isModal || !card.hasState(CardStateName.Backside)) return

        val backCast =
            chooseDedicatedCast(
                castable.withIndex().filter { isMdfcBackSpell(it.value) },
                accounting,
                handPlayer = player.takeIf { checkLegality && card.isInZone(ZoneType.Hand) },
            )
        if (backCast != null) {
            val (index, backSpell) = backCast
            val action = buildMdfcSpellAction(backSpell, player, instanceId, parentGrpId, cardRepository)
            if (action != null) {
                if (!checkLegality || canExecute(backSpell, player)) {
                    onCast(action, index, backSpell)
                } else if (canPlay(backSpell)) {
                    onInactive(action)
                    accounting?.inactive(backSpell)
                }
            }
        }

        val landAbility = mdfcLandAbility
        if (landAbility != null) {
            landAbility.activatingPlayer = player
            val canPlay = checkLegality && canPlay(landAbility)
            val action = buildMdfcLandAction(landAbility, instanceId, parentGrpId, cardRepository, canPlay)
            if (canPlay) {
                onLand(action, landAbility)
                accounting?.active(landAbility)
            } else if (checkLegality) {
                onInactive(action)
                accounting?.inactive(landAbility)
            }
        }
    }

    // protocol: MDFC.play-fields, MDFC.request-face
    private fun buildMdfcLandAction(
        ability: LandAbility,
        instanceId: Int,
        parentGrpId: Int,
        repository: CardRepository?,
        canPlay: Boolean,
    ): Action =
        Action
            .newBuilder()
            .setActionType(ActionType.PlayMdfc)
            .setInstanceId(instanceId)
            .setFacetId(instanceId)
            .apply {
                ability.cardState
                    ?.name
                    ?.let { repository?.findLinkedFaceByName(parentGrpId, it) ?: repository?.findGrpIdByNameAnyFace(it) }
                    ?.let(::setGrpId)
                if (canPlay) setShouldStop(ShouldStopEvaluator.shouldStop(ActionType.PlayMdfc))
            }.build()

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
            backName?.let { cardRepository.findLinkedFaceByName(parentGrpId, it) ?: cardRepository.findGrpIdByNameAnyFace(it) }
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
            sa.canActivate()
        } catch (_: Exception) {
            false
        }

    /**
     * Naive single Cast action: instanceId + grpId + facetId + shouldStop +
     * displayed mana cost. No autoTap, no legality gate — naive frames embed
     * the human's potential casts during the AI's turn. The cast ability and
     * displayed cost come from the shared [ordinaryHandCast] /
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
        inactiveActions: MutableList<Action>,
        castable: List<SpellAbility> = getAllCastableAbilities(card, player),
        accounting: OfferAccounting? = null,
        onActive: (Action, Int, SpellAbility) -> Unit,
    ) {
        val indexed = castable.withIndex()
        if (cardSnap.isAdventureCard) {
            val selected = chooseDedicatedCast(indexed.filter { it.value.isAdventure }, accounting, handPlayer = player)
            val adventureSa = selected?.value
            val advAction = adventureSa?.let { buildAdventureAction(it, player, instanceId, grpId, checkLegality = true) }
            if (advAction != null) {
                onActive(advAction, selected.index, selected.value)
            } else {
                buildInactiveAdventureAction(card, player, instanceId, grpId)?.let {
                    inactiveActions.add(it)
                    adventureSa?.let { sa -> accounting?.inactive(sa) }
                }
            }
        }
        if (cardSnap.isOmenCard) {
            val selected = chooseDedicatedCast(indexed.filter { it.value.isOmen }, accounting, handPlayer = player)
            val omenSa = selected?.value
            val omenAction = omenSa?.let { buildOmenAction(it, player, instanceId, checkLegality = true) }
            if (omenAction != null) {
                onActive(omenAction, selected.index, selected.value)
            } else {
                buildInactiveOmenAction(card, player, instanceId)?.let {
                    inactiveActions.add(it)
                    omenSa?.let { sa -> accounting?.inactive(sa) }
                }
            }
        }
    }

    /** Keep one exact reply binding per face. In hand, choose a payable price without adding a reply selector. */
    private fun chooseDedicatedCast(
        options: List<IndexedValue<SpellAbility>>,
        accounting: OfferAccounting?,
        includeResourceCosts: Boolean = false,
        handPlayer: Player? = null,
    ): IndexedValue<SpellAbility>? {
        val supported =
            if (includeResourceCosts) {
                options
            } else {
                options.filter {
                    GrantedAlternativeCosts.resourceCostGrant(
                        it.value,
                    ) == null
                }
            }
        val kept =
            if (handPlayer != null && supported.size > 1) {
                choosePayableHandFace(supported, handPlayer) ?: supported.first()
            } else {
                supported.firstOrNull()
            }
        if (accounting != null) {
            for (option in options) {
                if (option !== kept) accountOtherDedicatedCast(accounting, kept?.value, option.value)
            }
        }
        return kept
    }

    /** Favor a free cast unless paying lets the player choose positive X (CR 107.3b). */
    private fun choosePayableHandFace(
        options: List<IndexedValue<SpellAbility>>,
        player: Player,
    ): IndexedValue<SpellAbility>? {
        // This action shows only mana. Do not replace the existing price with
        // a different life, energy or discard payment that the player cannot see.
        val existing = options.first()
        val displayable =
            options.filter {
                it === existing || it.value.isBasicSpell || it.value.isGrantedFreeCast() || it.value.payCosts?.isOnlyManaCost == true
            }
        val preferred =
            displayable.firstOrNull { it.value.isGrantedFreeCast() && canExecute(it.value, player) }
                ?: displayable.firstOrNull { canExecute(it.value, player) }
                ?: return null
        if (preferred.value.costHasManaX()) return preferred
        return displayable.firstOrNull {
            it.value.costHasManaX() &&
                ActionAvailability.affordability(it.value, player, requirePositiveManaX = true) == Affordability.Affordable
        } ?: preferred
    }

    private fun accountOtherDedicatedCast(
        accounting: OfferAccounting,
        kept: SpellAbility?,
        omitted: SpellAbility,
        zonePermission: Boolean = false,
    ) {
        val rule =
            when {
                kept != null &&
                    kept.definitionId == omitted.definitionId &&
                    kept.mayPlayOption == omitted.mayPlayOption &&
                    kept.offerShape() == omitted.offerShape() ->
                    OfferSuppression.SameAction
                zonePermission && kept?.mayPlayOption != omitted.mayPlayOption -> OfferSuppression.ParallelFacePermission
                else -> OfferSuppression.DedicatedFacePayment
            }
        accounting.suppress(omitted, rule)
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
     * Emit one action per available door, with the door identified by `actionType`.
     * [castable] carries Forge's split-face spells from hand or its exact unlock abilities
     * on the battlefield. Keep indices in that full list for execution.
     */
    private fun addRoomCastActions(
        card: Card,
        player: Player,
        instanceId: Int,
        inactiveActions: MutableList<Action>,
        castable: List<SpellAbility>,
        accounting: OfferAccounting,
        preferPayable: Boolean = false,
        onActive: (Action, Int, SpellAbility) -> Unit,
    ) {
        val byDoor =
            castable
                .withIndex()
                .filter { if (card.isInPlay) it.value.isUnlock else it.value.isSpell }
                .groupBy { it.value.cardStateName }
        for (descriptor in RoomDoorCastDescriptors.all) {
            val door = byDoor[descriptor.state].orEmpty()
            val options = if (preferPayable) door.sortedByDescending { canExecute(it.value, player) } else door
            val (abilityIndex, sa) =
                if (card.isInPlay) {
                    options.firstOrNull()
                } else {
                    chooseDedicatedCast(
                        options,
                        accounting,
                        includeResourceCosts = true,
                        handPlayer = player.takeIf { card.isInZone(ZoneType.Hand) },
                    )
                } ?: continue
            val canPay = canExecute(sa, player)
            val actionBuilder =
                Action
                    .newBuilder()
                    .setActionType(descriptor.actionType)
                    .setInstanceId(instanceId)
                    .setShouldStop(ShouldStopEvaluator.shouldStop(descriptor.actionType))
                    .addAllManaCost(CastDisplayCost.requirements(sa, player, null))
            if (canPay) {
                onActive(actionBuilder.build(), abilityIndex, sa)
            } else {
                inactiveActions.add(actionBuilder.build())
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
        inactiveActions: MutableList<Action>,
        abilities: List<SpellAbility> = getNonManaActivatedAbilities(card, player),
        accounting: OfferAccounting? = null,
        onActive: (Action, Int, SpellAbility) -> Unit,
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
                onActive(actionBuilder.build(), abilityIndex, turnFaceUpSa)
            } else {
                inactiveActions.add(actionBuilder.build())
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
     * - A cloaked creature card turned up for its mana cost: the cloak ability its FaceDown
     *   row names.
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
            sa.isCloakUp -> KeywordAbilityIds.CLOAK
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
     * Hand-zone marked casts and special actions that no other hand family owns.
     * A rail of [CastRails.handWithAltCost] matches when its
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
        inactiveActions: MutableList<Action>,
        castable: List<SpellAbility> = getAllCastableAbilities(card, player),
        classified: List<HandCastCandidate> = classifyHandCasts(castable, player, bridge.cardRepository),
        choices: AdditionalCostChoices = AdditionalCostChoices.of(card, castable, player),
        accounting: OfferAccounting? = null,
        onActive: (Action, Int, SpellAbility) -> Unit,
    ) {
        val emitted = mutableMapOf<Pair<Int, List<ManaRequirement>>, SpellAbility>()
        val folded = choices.folded
        // Payable casts claim an action identity before unpayable ones, so an unpayable twin cannot shadow them.
        val ordered =
            classified
                .withIndex()
                .filter { it.value.kind == HandCastKind.Marked || it.value.kind == HandCastKind.OnlySelfPrice }
                .map { (index, candidate) -> Triple(index, candidate, canExecute(candidate.ability, player)) }
                .sortedBy { !it.third }
        for ((abilityIndex, candidate, canPay) in ordered) {
            val (sa, _, rail) = candidate
            // Another option of an additional-cost choice; its way's Cast asks for it after submission.
            if (folded.any { it === sa }) continue
            // A cost granted by another object's static has no hand rail.
            val grantedAlternativeGrpId = if (rail == null) GrantedAlternativeCosts.abilityGrpId(sa, player, bridge) else null
            if (grantedAlternativeGrpId == null && GrantedAlternativeCosts.paymentGrant(sa, bridge.cardRepository) != null) {
                accounting?.unaccounted(sa, "no catalog row identifies the granted payment")
                continue
            }
            val (payCost, railAlternativeGrpId) =
                when {
                    rail != null -> computeEffectiveCostForOffer(rail, sa, player, altCosts, bridge.abilityIdentities.ledger)
                    grantedAlternativeGrpId != null -> effectiveCostRequirements(choices.wayOf(sa)?.shown ?: sa, player) to 0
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
                onActive(actionBuilder.build(), abilityIndex, sa)
            } else {
                emitInactiveCast(inactiveActions, actionBuilder.build(), sa, accounting)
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

    /** A cast of an Adventure or Omen face or a modal double-faced back face, each offered by its own action. */
    private fun isLinkedFaceCast(sa: SpellAbility): Boolean = sa.isAdventure || sa.isOmen || isMdfcBackSpell(sa)

    private fun isUnsupportedGrantedFaceCast(
        sa: SpellAbility,
        cards: CardRepository,
    ): Boolean = isLinkedFaceCast(sa) && GrantedAlternativeCosts.paymentGrant(sa, cards) != null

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
        isRoom: Boolean,
    ): List<ZoneCast> =
        castable.withIndex().mapNotNull { (index, sa) ->
            if (sa.isOmen || isRoom && RoomDoorCastDescriptors.all.any { it.state == sa.cardStateName }) return@mapNotNull null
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

    private val gsmCastTypes =
        setOf(
            ActionType.Cast,
            ActionType.CastAdventure,
            ActionType.CastMdfc,
            ActionType.CastOmen,
            ActionType.CastLeftRoom,
            ActionType.CastRightRoom,
        )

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
        if (action.actionType in gsmCastTypes) {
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
