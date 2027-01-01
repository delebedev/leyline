package leyline.bridge.coord

import forge.game.Game
import leyline.bridge.handoff.DeclarationAnswer
import leyline.bridge.handoff.PendingActionKind
import leyline.bridge.handoff.PlayerAction
import leyline.bridge.handoff.Target
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.ForgePlayerId
import leyline.bridge.types.InstanceId
import wotc.mtgo.gre.external.messaging.Messages.ClientToGREMessage
import wotc.mtgo.gre.external.messaging.Messages.DamageRecType
import wotc.mtgo.gre.external.messaging.Messages.DamageRecipient
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage

internal data class RuntimeAttackerSelection(
    val alternativeGrpId: Int,
    val damageRecipient: DamageRecipient,
)

/** Exact engine identities retained when a combat window is published. */
internal class RuntimeCombatWindow(
    private val attackerByInstanceId: Map<Int, ForgeCardId>,
    private val legalAlternativesByAttacker: Map<Int, Set<Int>>,
    private val blockerByInstanceId: Map<Int, ForgeCardId>,
    private val targetCardByInstanceId: Map<Int, ForgeCardId>,
    private val playerBySeatId: Map<Int, ForgePlayerId>,
    /** Whom an attack naming nobody attacks: the only opponent, or the one player offered to every attacker; else null. */
    private val defaultDefender: ForgePlayerId?,
    /** How many attackers each offered blocker may block, as the request published it; absent means one. */
    private val maxAttackersByBlocker: Map<Int, Int> = emptyMap(),
) {
    private val attackers = linkedMapOf<Int, RuntimeAttackerSelection>()
    private val blockers = linkedMapOf<Int, List<Int>>()

    fun replaceAttackers(next: Map<Int, RuntimeAttackerSelection>) {
        attackers.clear()
        attackers.putAll(next)
    }

    fun replaceBlockers(next: Map<Int, List<Int>>) {
        blockers.clear()
        blockers.putAll(next)
    }

    fun selectedAttackerInstanceIds(): List<Int> = attackers.keys.toList()

    fun selectedAttackAlternatives(): Map<Int, Int> = attackers.mapValues { it.value.alternativeGrpId }

    fun selectedDamageRecipients(): Map<Int, DamageRecipient> = attackers.mapValues { it.value.damageRecipient }

    /** Echo each offered creature once, even when it has several ways to attack. */
    fun legalAttackerInstanceIds(): Set<Int> = legalAlternativesByAttacker.keys

    fun legalBlockerInstanceIds(): Set<Int> = blockerByInstanceId.keys

    fun selectedBlockAssignments(): Map<Int, List<Int>> = blockers.toMap()

    @Suppress("ReturnCount")
    fun nextAttackers(answer: DeclarationAnswer.Attackers): Map<Int, RuntimeAttackerSelection>? {
        if (answer.attackerInstanceIds.distinct().size != answer.attackerInstanceIds.size) return null
        if (answer.attackerInstanceIds.any { it !in attackerByInstanceId }) return null
        if (answer.attackAlternativeByAttacker.keys.any { it !in answer.attackerInstanceIds }) return null
        if (answer.attackerInstanceIds.any { instanceId ->
                (answer.attackAlternativeByAttacker[instanceId] ?: 0) !in legalAlternativesByAttacker[instanceId].orEmpty()
            }
        ) {
            return null
        }

        if (answer.autoDeclare) {
            val recipient =
                answer.autoDeclareTarget?.let { resolveDamageRecipient(it) ?: return null } ?: run {
                    val defaultSeat = playerBySeatId.entries.firstOrNull { it.value == defaultDefender }?.key ?: return null
                    DamageRecipient
                        .newBuilder()
                        .setType(DamageRecType.Player_a0e5)
                        .setPlayerSystemSeatId(defaultSeat)
                        .build()
                }
            return attackerByInstanceId.keys.associateWith {
                RuntimeAttackerSelection(answer.attackAlternativeByAttacker[it] ?: 0, recipient)
            }
        }

        val next = attackers.toMutableMap()
        answer.attackerInstanceIds.forEach { instanceId ->
            val recipient =
                answer.defenderByAttacker[instanceId] ?: run {
                    if (instanceId !in next) return null
                    next.remove(instanceId)
                    return@forEach
                }
            val wireRecipient = resolveDamageRecipient(recipient) ?: return null
            next[instanceId] = RuntimeAttackerSelection(answer.attackAlternativeByAttacker[instanceId] ?: 0, wireRecipient)
        }
        return next
    }

    /**
     * Merge a response into the declaration. A row names the blocker's whole selection, except
     * that a row naming one attacker the blocker does not block yet adds it while the blocker
     * may block more; a blocker that blocks one creature is simply reassigned.
     */
    @Suppress("ReturnCount")
    fun nextBlockers(answer: DeclarationAnswer.Blockers): Map<Int, List<Int>>? {
        if (answer.touchedBlockerInstanceIds.distinct().size != answer.touchedBlockerInstanceIds.size) return null
        if (answer.touchedBlockerInstanceIds.any { it !in blockerByInstanceId }) return null
        if (answer.blockAssignments.keys.any { it !in answer.touchedBlockerInstanceIds }) return null
        if (answer.blockAssignments.values.any { named ->
                named.distinct().size != named.size || named.any { it !in attackerByInstanceId }
            }
        ) {
            return null
        }
        val next = blockers.toMutableMap()
        answer.touchedBlockerInstanceIds.forEach { blockerId ->
            val named = answer.blockAssignments[blockerId].orEmpty()
            val current = next[blockerId].orEmpty()
            val max = maxAttackersByBlocker[blockerId] ?: 1
            val selection =
                if (named.size == 1 && named.single() !in current && current.size < max) current + named else named
            if (selection.size > max) return null
            if (selection.isEmpty()) next.remove(blockerId) else next[blockerId] = selection
        }
        return next
    }

    private fun resolveDamageRecipient(target: DeclarationAnswer.Target): DamageRecipient? =
        when (target) {
            is DeclarationAnswer.Target.Player ->
                target.seatId
                    .takeIf { it in playerBySeatId }
                    ?.let {
                        DamageRecipient
                            .newBuilder()
                            .setType(DamageRecType.Player_a0e5)
                            .setPlayerSystemSeatId(it)
                            .build()
                    }
            is DeclarationAnswer.Target.Planeswalker ->
                target.instanceId
                    .takeIf { it in targetCardByInstanceId }
                    ?.let {
                        DamageRecipient
                            .newBuilder()
                            .setType(DamageRecType.PlanesWalker)
                            .setPlaneswalkerInstanceId(it)
                            .build()
                    }
        }

    fun resolveDeclaration(
        kind: PendingActionKind,
        blockSubmission: ClientToGREMessage? = null,
    ): PlayerAction? =
        when (kind) {
            PendingActionKind.DECLARE_ATTACKERS -> {
                val attackerIds = attackers.keys.mapNotNull(attackerByInstanceId::get)
                val alternatives =
                    attackers
                        .mapNotNull { (instanceId, selection) ->
                            val forgeId = attackerByInstanceId[instanceId] ?: return@mapNotNull null
                            forgeId to selection.alternativeGrpId
                        }.filter { it.second != 0 }
                        .toMap()
                val recipients =
                    attackers
                        .mapNotNull { (instanceId, selection) ->
                            val forgeId = attackerByInstanceId[instanceId] ?: return@mapNotNull null
                            val target =
                                when (selection.damageRecipient.type) {
                                    DamageRecType.Player_a0e5 ->
                                        playerBySeatId[selection.damageRecipient.playerSystemSeatId]?.let(Target::Player)
                                    DamageRecType.PlanesWalker ->
                                        targetCardByInstanceId[selection.damageRecipient.planeswalkerInstanceId]?.let(Target::Card)
                                    else -> null
                                }
                            target?.let { forgeId to it }
                        }.toMap()
                PlayerAction.DeclareAttackers(
                    attackerIds,
                    alternatives,
                    defaultDefender?.let(Target::Player),
                    recipients,
                )
            }
            PendingActionKind.DECLARE_BLOCKERS ->
                PlayerAction.DeclareBlockers(
                    blockers
                        .mapNotNull { (blocker, attackers) ->
                            val blockerId = blockerByInstanceId[blocker] ?: return@mapNotNull null
                            blockerId to attackers.mapNotNull(attackerByInstanceId::get)
                        }.toMap(),
                    blockSubmission,
                )
            PendingActionKind.PRIORITY,
            PendingActionKind.SYNC_ONLY,
            -> null
        }

    companion object {
        fun capture(
            owner: MatchCutCoordinator,
            game: Game,
            messages: List<GREToClientMessage>,
        ): RuntimeCombatWindow? {
            val attackersReq = messages.firstOrNull { it.hasDeclareAttackersReq() }?.declareAttackersReq
            val blockersReq = messages.firstOrNull { it.hasDeclareBlockersReq() }?.declareBlockersReq
            if (attackersReq == null && blockersReq == null) return null

            val legalAlternatives =
                attackersReq
                    ?.attackersList
                    ?.groupBy { it.attackerInstanceId }
                    ?.mapValues { (_, options) -> options.map { it.alternativeGrpId }.toSet() }
                    .orEmpty()
            // Block declarations can reference attackers that have no attack choice in this request.
            val attackerIds =
                legalAlternatives.keys +
                    blockersReq?.blockersList.orEmpty().flatMap { it.attackerInstanceIdsList } +
                    game.phaseHandler.combat
                        ?.attackers
                        .orEmpty()
                        .map { owner.bridge.instanceId(it) }
            val blockerIds =
                blockersReq
                    ?.blockersList
                    ?.map { it.blockerInstanceId }
                    .orEmpty()
                    .distinct()
            // A creature that must attack someone offers fewer recipients than it may legally attack.
            val targetIds =
                attackersReq
                    ?.let { it.attackersList + it.qualifiedAttackersList }
                    ?.flatMap { it.legalDamageRecipientsList }
                    ?.filter { it.type == DamageRecType.PlanesWalker }
                    ?.map { it.planeswalkerInstanceId }
                    .orEmpty()
                    .distinct()
            val cardByInstanceId =
                (attackerIds + blockerIds + targetIds)
                    .associateWith { instanceId ->
                        owner.bridge.getForgeCardId(InstanceId(instanceId))
                            ?: error("Combat window references unknown instanceId=$instanceId")
                    }
            val players =
                owner.bridge.seatIds
                    .mapNotNull { seat -> owner.bridge.getPlayer(seat)?.let { seat.value to ForgePlayerId(it.id) } }
                    .toMap()
            val onlyOffered =
                attackersReq
                    ?.attackersList
                    .orEmpty()
                    .groupBy { it.attackerInstanceId }
                    .values
                    .map { options ->
                        options.flatMap { it.legalDamageRecipientsList }.filter { it.type == DamageRecType.Player_a0e5 }.toSet()
                    }.distinct()
                    .singleOrNull()
                    ?.singleOrNull()
                    ?.let { players[it.playerSystemSeatId] }
            val onlyOpponent =
                game.phaseHandler.playerTurn
                    ?.opponents
                    ?.singleOrNull()
                    ?.let { ForgePlayerId(it.id) }
            val window =
                RuntimeCombatWindow(
                    attackerByInstanceId = attackerIds.associateWith(cardByInstanceId::getValue),
                    legalAlternativesByAttacker = legalAlternatives,
                    blockerByInstanceId = blockerIds.associateWith(cardByInstanceId::getValue),
                    targetCardByInstanceId = targetIds.associateWith(cardByInstanceId::getValue),
                    playerBySeatId = players,
                    defaultDefender = onlyOpponent ?: onlyOffered,
                    maxAttackersByBlocker =
                        blockersReq
                            ?.blockersList
                            .orEmpty()
                            .associate { it.blockerInstanceId to it.maxAttackers.coerceAtLeast(1) },
                )
            // An Undo reopens a declaration with its draft already selected. Submit has no
            // payload, so the runtime must start from the same rows it published to the client.
            window.replaceAttackers(
                attackersReq
                    ?.attackersList
                    .orEmpty()
                    .filter { it.hasSelectedDamageRecipient() }
                    .associate { it.attackerInstanceId to RuntimeAttackerSelection(it.alternativeGrpId, it.selectedDamageRecipient) },
            )
            window.replaceBlockers(
                blockersReq
                    ?.blockersList
                    .orEmpty()
                    .filter { it.selectedAttackerInstanceIdsCount > 0 }
                    .associate { it.blockerInstanceId to it.selectedAttackerInstanceIdsList },
            )
            return window
        }
    }
}
