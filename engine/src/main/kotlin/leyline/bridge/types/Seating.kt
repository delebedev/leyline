package leyline.bridge.types

import forge.ai.LobbyPlayerAi
import forge.game.player.Player

/**
 * Match-scoped player identity mapping and single-human role defaults.
 * [playerSeats] maps Forge player IDs to protocol seats, including matches
 * with two human controllers. The human/Familiar defaults retain the bot and
 * synthetic-fixture conventions when no explicit player mapping is supplied.
 *
 * Constructed once per match in `GameBridge.populateSeatMap` and exposed as
 * `gameBridge.seating`. Replaces hardcoded `seatId == 1` / `seatId == 2`
 * role gates throughout engine prod.
 *
 * The Familiar seat identifies the observer channel in a duel. A multiplayer table
 * resolves every registered player through [playerSeats], including eliminated players.
 */
data class Seating(
    val humanSeat: SeatId,
    val familiarSeat: SeatId,
    val playerSeats: Map<Int, SeatId> = emptyMap(),
    private val sharedTeams: Map<SeatId, Int> = emptyMap(),
) {
    fun teamIdOf(seatId: SeatId): Int = sharedTeams[seatId] ?: seatId.value

    fun seatOf(
        playerId: Int,
        isAi: Boolean = false,
    ): SeatId =
        playerSeats[playerId] ?: run {
            require(playerSeats.size <= 2) { "Player $playerId is absent from the match roster" }
            if (isAi) familiarSeat else humanSeat
        }

    /** [player]'s seat; an unmapped player falls back by the role of its original lobby player. */
    fun seatOf(player: Player): SeatId = seatOf(player.id, player.originalLobbyPlayer is LobbyPlayerAi)
}
