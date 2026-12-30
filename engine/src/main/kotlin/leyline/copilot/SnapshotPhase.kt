package leyline.copilot

import forge.game.Game
import forge.game.GameEntity
import forge.game.card.Card
import forge.game.combat.Combat
import forge.game.phase.PhaseType
import forge.game.player.Player
import leyline.bridge.types.SeatId
import leyline.game.mapping.PlayerMapper
import leyline.game.state.GameBridge
import wotc.mtgo.gre.external.messaging.Messages.BlockState
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameObjectInfo
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.Phase

/** Reads the snapshot's phase and step, and puts the hydrated game and its combat there. */
internal object SnapshotPhase {
    /**
     * The Forge phase of the snapshot's phase and step, or null when the game stays in the first main phase
     * instead. The AI's "would I attack" judgement is main-phase shaped, but a priority
     * request in that same step needs combat timing even when no one attacked.
     */
    fun of(
        gsm: GameStateMessage,
        activeSeat: Int,
        prompt: GREToClientMessage?,
    ): PhaseType? =
        PhaseType.entries
            .firstOrNull {
                PlayerMapper.mapStep(it) == gsm.turnInfo.step &&
                    (!it.isMain || PlayerMapper.mapPhase(it) == gsm.turnInfo.phase)
            }?.takeUnless {
                it == PhaseType.COMBAT_DECLARE_ATTACKERS &&
                    (prompt == null || prompt.hasDeclareAttackersReq()) &&
                    gsm.gameObjectsList.none { card -> card.isCombatAttacker(activeSeat) }
            }

    /**
     * Move the game out of the main phase it was placed in to the snapshot's step, with priority for the
     * consulted seat, and restore the combat a step after attacks carries. Runs only after all cards
     * exist, before the imported position settles.
     */
    fun restorePhase(
        gsm: GameStateMessage,
        cards: Map<Int, Card>,
        bridge: GameBridge,
        consultSeat: Int,
        phase: PhaseType?,
    ) {
        if (phase == null || phase.isMain) return
        val activeSeat = activeSeatOf(gsm, consultSeat)
        val game = bridge.getGame() ?: return
        val player = bridge.getPlayer(SeatId(consultSeat)) ?: return
        game.phaseHandler.devModeSet(phase, game.phaseHandler.playerTurn, true, game.phaseHandler.turn)
        if (phase == PhaseType.COMBAT_BEGIN) {
            // Forge has a combat from its first step on; an attack shown there is left over from an earlier one.
            game.phaseHandler.combat = Combat(game.phaseHandler.playerTurn)
        } else if (PlayerMapper.mapPhase(phase) == Phase.Combat_a549) {
            restoreCombat(gsm, cards, game, activeSeat, phase)
        }
        game.phaseHandler.setPriority(player)
        game.players.forEach { it.setHasPriority(it === player) }
        game.updateCombatForView()
    }

    private fun restoreCombat(
        gsm: GameStateMessage,
        cards: Map<Int, Card>,
        game: Game,
        activeSeat: Int,
        phase: PhaseType,
    ) {
        val blocksDeclared = phase != PhaseType.COMBAT_DECLARE_ATTACKERS
        val attackingPlayer = game.phaseHandler.playerTurn
        val combat = Combat(attackingPlayer)
        game.phaseHandler.combat = combat
        val attackers = gsm.gameObjectsList.filter { it.isCombatAttacker(activeSeat) }
        for (source in attackers) {
            val attacker = cards[source.instanceId] ?: continue
            combat.addAttacker(attacker, defenderOf(source, gsm, cards, attackingPlayer.singleOpponent))
        }
        for (source in gsm.gameObjectsList.filter { it.controllerSeatId != activeSeat }) {
            val blocker = cards[source.instanceId] ?: continue
            for (attackerId in source.blockInfo.attackerIdsList) {
                val attacker = cards[attackerId]?.takeIf { combat.isAttacking(it) } ?: continue
                combat.addBlocker(attacker, blocker)
            }
        }
        for (source in attackers) {
            val attacker = cards[source.instanceId] ?: continue
            if (blocksDeclared ||
                source.blockState == BlockState.Blocked ||
                source.blockState == BlockState.Unblocked
            ) {
                combat.setBlocked(attacker, source.blockState == BlockState.Blocked || combat.getBlockers(attacker).isNotEmpty())
            }
        }
        if (blocksDeclared) {
            combat.orderBlockersForDamageAssignment()
            combat.orderAttackersForDamageAssignment()
        }
    }

    /**
     * What [attacker] attacks. An attacker keeps naming a permanent that has left the battlefield; it then attacks
     * nothing, and stands against the same nameless card Forge's `Combat.removeFromCombat` uses (rule 506.4c).
     */
    private fun defenderOf(
        attacker: GameObjectInfo,
        gsm: GameStateMessage,
        cards: Map<Int, Card>,
        defendingPlayer: Player,
    ): GameEntity {
        val targetId = attacker.attackInfo.targetId
        if (targetId == 0 || gsm.playersList.any { it.systemSeatNumber == targetId }) return defendingPlayer
        return cards[targetId]?.takeIf { it.isInPlay }
            ?: Card(-1, defendingPlayer.game).apply {
                name = "<Nothing>"
                setController(defendingPlayer, 0)
            }
    }
}
