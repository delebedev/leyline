package leyline.game.bundle

import forge.game.Game
import forge.game.GameEntity
import forge.game.card.Card
import forge.game.combat.AttackConstraints
import forge.game.combat.CombatUtil
import forge.game.cost.CostExert
import forge.game.player.Player
import leyline.bridge.AttackManaTax
import leyline.bridge.handoff.PlayerAction
import leyline.bridge.resolveAttackDefender
import leyline.bridge.types.SeatId
import leyline.game.data.KeywordAbilityIds
import leyline.game.mapping.PromptIds
import leyline.game.state.GameBridge
import org.slf4j.LoggerFactory
import wotc.mtgo.gre.external.messaging.Messages.*
import forge.game.zone.ZoneType as ForgeZoneType

/**
 * Builds outbound interactive request protos (targeting, selectN, combat).
 *
 * Pure proto construction from game state — no session state, no sending.
 * [leyline.match.CombatHandler] and [leyline.match.TargetingHandler]
 * handle the inbound responses.
 */
@Suppress("LargeClass") // One object mirrors the interactive request proto surface.
object RequestBuilder {
    private val log = LoggerFactory.getLogger(RequestBuilder::class.java)

    /** Build the [SearchReq] fields for a library search.
     *
     *  [sourceInstanceId] — `searchReq.sourceId`.
     *
     */
    @Suppress("LongParameterList")
    fun buildSearchRequest(
        sourceInstanceId: Int,
        libraryZoneId: Int,
        allLibraryIds: List<Int>,
        validTargetIds: List<Int>,
        maxFind: Int = 1,
        allowFailToFind: Boolean = true,
    ): SearchReq {
        val searchReq =
            SearchReq
                .newBuilder()
                .setMaxFind(maxFind)
                .addZonesToSearch(libraryZoneId)
                .addAllItemsToSearch(allLibraryIds)
                .addAllItemsSought(validTargetIds)
                .setSourceId(sourceInstanceId)
        if (allowFailToFind) {
            searchReq.setAllowFailToFind(AllowFailToFind.Any)
        }
        return searchReq.build()
    }

    private fun playerDamageRecipient(seatId: SeatId): DamageRecipient =
        DamageRecipient
            .newBuilder()
            .setType(DamageRecType.Player_a0e5)
            .setPlayerSystemSeatId(seatId.value)
            .build()

    private fun planeswalkerDamageRecipient(
        card: Card,
        bridge: GameBridge,
    ): DamageRecipient =
        DamageRecipient
            .newBuilder()
            .setType(DamageRecType.PlanesWalker)
            .setPlaneswalkerInstanceId(bridge.instanceId(card))
            .build()

    private fun legalAttackDamageRecipients(
        attacker: Player,
        card: Card,
        bridge: GameBridge,
    ): List<DamageRecipient> =
        buildList {
            for (defender in CombatUtil.getAllPossibleDefenders(attacker)) {
                if (!CombatUtil.canAttack(card, defender)) continue
                when (defender) {
                    is Player -> bridge.seatOf(defender)?.let { add(playerDamageRecipient(it)) }
                    is Card -> add(planeswalkerDamageRecipient(defender, bridge))
                }
            }
        }

    private fun attackDefender(
        player: Player,
        recipient: DamageRecipient,
        bridge: GameBridge,
    ): GameEntity? =
        when (recipient.type) {
            DamageRecType.Player_a0e5 -> bridge.getPlayer(SeatId(recipient.playerSystemSeatId))
            DamageRecType.PlanesWalker ->
                CombatUtil.getAllPossibleDefenders(player).firstOrNull { defender ->
                    defender is Card && bridge.instanceId(defender) == recipient.planeswalkerInstanceId
                }
            else -> null
        }

    /**
     * Whom each committed creature attacks: the chosen recipient, else the first legal one.
     * A creature that can no longer attack is left out.
     */
    private fun committedRecipients(
        attacker: Player,
        bridge: GameBridge,
        committedAttackerIds: Set<Int>,
        committedDamageRecipients: Map<Int, DamageRecipient>,
    ): Map<Card, DamageRecipient> =
        buildMap {
            for (card in attacker.getZone(ForgeZoneType.Battlefield).cards) {
                val instanceId = bridge.instanceId(card)
                if (instanceId !in committedAttackerIds || !card.isCreature || !CombatUtil.canAttack(card)) continue
                val recipient =
                    committedDamageRecipients[instanceId]
                        ?: legalAttackDamageRecipients(attacker, card, bridge).firstOrNull()
                        ?: continue
                put(card, recipient)
            }
        }

    private fun AttackConstraints.hasRestrictions(player: Player): Boolean =
        globalRestrictions.max != null ||
            globalRestrictions.defenderMax.isNotEmpty() ||
            restrictions.any { (card, restriction) -> card.controller == player && restriction.types.isNotEmpty() }

    private fun AttackConstraints.hasRequirements(player: Player): Boolean =
        requirements.any { (card, requirement) -> card.controller == player && requirement.hasRequirement() } ||
            playerRequirements[player]?.isEmpty == false

    /**
     * Forge's acceptance rule for a complete attack, applied to the accumulated
     * selection: no restriction is broken, and no more requirements are broken than
     * the best legal attack breaks. Forge applies the same rule to the committed
     * combat in `CombatUtil.validateAttackers`.
     */
    private fun AttackConstraints.accepts(selection: Map<Card, GameEntity>): Boolean {
        val violations = countViolations(selection)
        return violations == 0 || (violations > 0 && violations <= legalAttackers.right)
    }

    private fun buildAttackerOption(
        instanceId: Int,
        legalRecipients: List<DamageRecipient>,
        alternativeGrpId: Int = 0,
    ): Attacker.Builder =
        Attacker
            .newBuilder()
            .setAttackerInstanceId(instanceId)
            .addAllLegalDamageRecipients(legalRecipients)
            .apply {
                if (alternativeGrpId != 0) setAlternativeGrpId(alternativeGrpId)
            }

    /**
     * Build [DeclareAttackersReq] listing the [attacker]'s creatures that can legally attack.
     * Each attacker includes legal player and permanent damage recipients.
     *
     * @param attacker the attacking player. The seat receiving the request may be another
     *   player who chooses this player's attackers.
     *
     * @param committedAttackerIds instanceIds of attackers already selected (echo-back).
     *   Committed attackers get [selectedDamageRecipient] set to their chosen recipient.
     * @param committedAttackAlternatives selected attack alternative per attacker; 0 means normal attack.
     *   Initial request passes empty set (no pre-selection).
     *
     * A creature that must attack has `mustAttack` on its row, and that row offers only the
     * recipients that meet its requirement; `qualifiedAttackers` keeps every legal one.
     */
    internal fun buildDeclareAttackersReq(
        attacker: Player,
        bridge: GameBridge,
        retry: PlayerAction.DeclareAttackers?,
    ): DeclareAttackersReq {
        if (retry == null) return buildDeclareAttackersReq(attacker, bridge)
        val selected = retry.attackerIds.mapNotNull { id -> bridge.findCard(id)?.let { id to bridge.instanceId(it) } }.toMap()
        return buildDeclareAttackersReq(
            attacker,
            bridge,
            committedAttackerIds = selected.values.toSet(),
            committedAttackAlternatives = selected.entries.associate { (id, iid) -> iid to (retry.attackAlternativeByAttacker[id] ?: 0) },
            committedDamageRecipients =
                selected
                    .mapNotNull { (id, iid) ->
                        when (val target = resolveAttackDefender(attacker.game, attacker, retry.defenderByAttacker[id] ?: retry.defender)) {
                            is Player -> bridge.seatOf(target)?.let { iid to playerDamageRecipient(it) }
                            is Card -> iid to planeswalkerDamageRecipient(target, bridge)
                            else -> null
                        }
                    }.toMap(),
        )
    }

    fun buildDeclareAttackersReq(
        attacker: Player,
        bridge: GameBridge,
        committedAttackerIds: Set<Int> = emptySet(),
        committedAttackAlternatives: Map<Int, Int> = emptyMap(),
        committedDamageRecipients: Map<Int, DamageRecipient> = emptyMap(),
    ): DeclareAttackersReq {
        val builder = DeclareAttackersReq.newBuilder()
        val constraints =
            bridge
                .getGame()
                ?.phaseHandler
                ?.combat
                ?.attackConstraints
        val selectedRecipients = committedRecipients(attacker, bridge, committedAttackerIds, committedDamageRecipients)
        val selection =
            buildMap<Card, GameEntity> {
                selectedRecipients.forEach { (card, recipient) -> attackDefender(attacker, recipient, bridge)?.let { put(card, it) } }
            }
        val requirements =
            constraints
                ?.takeIf { it.hasRequirements(attacker) }
                ?.let { AttackRequirements(it, selection) }

        for (card in attacker.getZone(ForgeZoneType.Battlefield).cards) {
            if (!card.isCreature) continue
            if (!CombatUtil.canAttack(card)) continue

            val instanceId = bridge.instanceId(card)
            val alternatives =
                buildList {
                    add(0)
                    if (card.staticAbilities.any { it.hasAttackCost(card, CostExert::class.java) }) add(KeywordAbilityIds.EXERT)
                    if (card.hasKeyword("Enlist")) add(KeywordAbilityIds.ENLIST)
                }
            val isCommitted = instanceId in committedAttackerIds
            val selectedAlternativeGrpId = committedAttackAlternatives[instanceId] ?: 0
            val legalRecipients = legalAttackDamageRecipients(attacker, card, bridge)
            if (legalRecipients.isEmpty()) continue
            val mustAttack = requirements?.mustAttack(card) == true
            val offeredRecipients =
                if (mustAttack) {
                    legalRecipients.filter { recipient ->
                        attackDefender(attacker, recipient, bridge)?.let { requirements.isMetBy(card, it) } == true
                    }
                } else {
                    legalRecipients
                }

            for (alternative in alternatives) {
                val option = buildAttackerOption(instanceId, offeredRecipients, alternative).setMustAttack(mustAttack)
                if (isCommitted && selectedAlternativeGrpId == alternative) {
                    selectedRecipients[card]?.let(option::setSelectedDamageRecipient)
                }
                builder.addAttackers(option)
                // Qualified options describe legality without echoing the selection.
                builder.addQualifiedAttackers(buildAttackerOption(instanceId, legalRecipients, alternative))
            }
        }
        if (constraints == null) {
            builder.setCanSubmitAttackers(true)
        } else {
            builder.setHasRestrictions(constraints.hasRestrictions(attacker))
            builder.setHasRequirements(constraints.hasRequirements(attacker))
            val accepted = constraints.accepts(selection)
            builder.setCanSubmitAttackers(accepted)
            if (!accepted) {
                requirements?.unmet()?.filter { it.controller == attacker }?.forEach { card ->
                    builder.addAttackWarnings(
                        AttackWarning
                            .newBuilder()
                            .setInstanceId(bridge.instanceId(card))
                            .setType(AttackWarningType.MustAttack)
                            .setWarningPromptId(PromptIds.MUST_ATTACK),
                    )
                }
            }
        }
        builder.addAllManaCost(attackManaRequirements(attacker, bridge, selection, committedAttackAlternatives))

        log.info(
            "buildDeclareAttackersReq: attacker={} attackers={} committed={}",
            attacker.name,
            builder.attackersCount,
            committedAttackerIds.size,
        )
        return builder.build()
    }

    private fun attackManaRequirements(
        attacker: Player,
        bridge: GameBridge,
        selection: Map<Card, GameEntity>,
        alternatives: Map<Int, Int>,
    ): List<ManaRequirement> {
        val unquoted = listOf(ManaRequirement.getDefaultInstance())
        if (attacker.game.phaseHandler.activePlayers.size != 1 ||
            attacker.declaresAttackers?.let { it != attacker } == true
        ) {
            return unquoted
        }
        val optional =
            selection.keys.filter {
                when (alternatives[bridge.instanceId(it)]) {
                    KeywordAbilityIds.EXERT, KeywordAbilityIds.ENLIST -> true
                    else -> false
                }
            }
        return AttackManaTax
            .quote(attacker, selection, optional)
            .map { (ability, cost) ->
                val card = ability.hostCard
                val data = bridge.cardRepository.findByGrpId(bridge.resolveGrpId(card))
                val abilityGrpId = data?.let { bridge.abilityRegistryFor(card, it)?.forStaticAbility(ability.definitionId) }
                ManaRequirement
                    .newBuilder()
                    .addColor(ManaColor.Generic)
                    .setCount(cost.totalMana.genericCost)
                    .setObjectId(bridge.instanceId(card))
                    .setAbilityGrpId(abilityGrpId ?: 0)
                    .build()
            }.ifEmpty { unquoted }
    }

    /**
     * How many attackers [blocker] may block, from Forge: any number (all [legalAttackers]
     * of them), or one plus its additional blocks.
     */
    fun maxBlockedAttackers(
        blocker: Card,
        legalAttackers: Int,
    ): Int = if (blocker.canBlockAny()) legalAttackers.coerceAtLeast(1) else 1 + blocker.canBlockAdditional()

    /**
     * Build [DeclareBlockersReq] listing the [defender]'s creatures that can legally block.
     *
     * @param defender the defending player. The seat receiving the request may be another
     *   player who chooses how this player's creatures block.
     *
     * @param blockerAssignments committed blocker→attackers assignments (instanceIds).
     *   A blocker's assigned attackers go in `selectedAttackerInstanceIds`; while it may block
     *   more (Forge's block count, see [maxBlockedAttackers]), the other legal attackers stay
     *   in `attackerInstanceIds`.
     *
     * Creatures that must block carry `mustBlock`; while Forge would refuse the declaration for
     * a requirement it does not meet, `blockWarnings` names what is missing ([BlockRequirements]),
     * and likewise the creatures that break a restriction on the blockers ([BlockRestrictions]).
     */
    fun buildDeclareBlockersReq(
        game: Game,
        defender: Player,
        bridge: GameBridge,
        blockerAssignments: Map<Int, List<Int>> = emptyMap(),
    ): DeclareBlockersReq {
        val combat = game.phaseHandler.combat ?: return DeclareBlockersReq.getDefaultInstance()
        val builder = DeclareBlockersReq.newBuilder()
        val incoming = combat.attackers.filter { combat.getDefenderPlayerByAttacker(it)?.sharesTeamWith(defender) == true }
        val creatures = defender.creaturesInPlay.associateBy(bridge::instanceId)
        val attackers = incoming.associateBy(bridge::instanceId)
        val selection =
            blockerAssignments.flatMap { (blocker, attacked) ->
                attacked.mapNotNull { attacker -> attackers[attacker]?.let { a -> creatures[blocker]?.let { a to it } } }
            }
        val requirements = BlockRequirements(combat, defender, selection)
        val restrictions = BlockRestrictions(defender, selection.map { (_, blocker) -> blocker }.distinct())
        val joint = defender.sharedTeam.size > 1

        for (card in defender.getZone(ForgeZoneType.Battlefield).cards) {
            if (!card.isCreature) continue
            if (!CombatUtil.canBlock(card, combat)) continue

            // Per-attacker legality: only list attackers this creature can legally block
            // (handles flying/reach, menace, protection, etc.)
            val legalAttackers = incoming.filter { CombatUtil.canBlock(it, card) }
            if (legalAttackers.isEmpty()) continue

            val instanceId = bridge.instanceId(card)
            val maxAttackers = maxBlockedAttackers(card, legalAttackers.size)
            val assigned = blockerAssignments[instanceId].orEmpty()
            val blocker =
                Blocker
                    .newBuilder()
                    .setBlockerInstanceId(instanceId)
                    .setMaxAttackers(maxAttackers)
                    .addAllSelectedAttackerInstanceIds(assigned)
            if (assigned.size < maxAttackers) {
                blocker.addAllAttackerInstanceIds(legalAttackers.map(bridge::instanceId).filter { it !in assigned })
            }
            if (requirements.mustBlock(card)) {
                blocker.setMustBlock(true)
                builder.setHasRequirements(true)
            }
            builder.addBlockers(blocker)
        }
        if (restrictions.present(creatures.values.toList())) builder.setHasRestrictions(true)
        // In shared turns this is one teammate's draft, not the complete block.
        for ((card, type) in requirements.warnings() + if (joint) emptyList() else restrictions.warnings()) {
            builder.addBlockWarnings(blockWarning(bridge.instanceId(card), type))
        }
        val assignedCounts =
            blockerAssignments.values
                .flatten()
                .groupingBy { it }
                .eachCount()
        for (attacker in incoming) {
            val minimum = CombatUtil.getMinNumBlockersForAttacker(attacker, defender)
            if (minimum <= 1) continue
            builder.setHasRestrictions(true)
            val instanceId = bridge.instanceId(attacker)
            val count = assignedCounts[instanceId] ?: 0
            if (!joint && count in 1 until minimum) {
                builder.addBlockWarnings(blockWarning(instanceId, BlockWarningType.InsufficientBlockers))
            }
        }
        // Conformance: client expects empty manaCost
        builder.addManaCost(ManaRequirement.getDefaultInstance())

        log.info(
            "buildDeclareBlockersReq: defender={} blockers={} assigned={}",
            defender.name,
            builder.blockersCount,
            blockerAssignments.size,
        )
        return builder.build()
    }

    private fun blockWarning(
        instanceId: Int,
        type: BlockWarningType,
    ): BlockWarning.Builder =
        BlockWarning
            .newBuilder()
            .setInstanceId(instanceId)
            .setType(type)
            .setWarningPromptId(blockWarningPrompt(type))

    /** The prompt of a warning of [type]; the limit on how many creatures block has none. */
    private fun blockWarningPrompt(type: BlockWarningType): Int =
        when (type) {
            BlockWarningType.InsufficientBlockers -> PromptIds.INSUFFICIENT_BLOCKERS
            BlockWarningType.CannotBlockAlone -> PromptIds.CANNOT_BLOCK_ALONE
            BlockWarningType.MustBeBlocked, BlockWarningType.MustBeBlockedByAll -> PromptIds.MUST_BE_BLOCKED
            BlockWarningType.MustBlock -> PromptIds.MUST_BLOCK
            BlockWarningType.None_a071, BlockWarningType.UNRECOGNIZED -> 0
        }
}
