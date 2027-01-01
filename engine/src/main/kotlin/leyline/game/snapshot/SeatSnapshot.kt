package leyline.game.snapshot

import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.SeatId
import leyline.game.annotations.SeatDesignation
import wotc.mtgo.gre.external.messaging.Messages.ManaColor
import wotc.mtgo.gre.external.messaging.Messages.ManaSpecType

data class ManaPoolEntry(
    val manaId: Int,
    val color: ManaColor,
    val srcInstanceId: Int,
    val abilityGrpId: Int,
    val count: Int,
    val specs: List<ManaSpecType> = emptyList(),
)

/**
 * Immutable per-seat state read by mappers. Field set grows as mappers migrate;
 * the minimal set here covers [leyline.game.mapping.PlayerMapper].
 */
data class SeatSnapshot(
    val seatId: SeatId,
    val life: Int,
    val startingLife: Int,
    val maxHandSize: Int,
    val speed: Int = 0,
    val ringBearer: ForgeCardId? = null,
    val dungeon: DungeonSnapshot? = null,
    /** Lasting designations the player holds (city's blessing, enduring story). */
    val designations: Set<SeatDesignation> = emptySet(),
    val isMonarch: Boolean = false,
    val manaPool: List<ManaPoolEntry> = emptyList(),
    val forgeCounters: List<ForgeCounterSnapshot> = emptyList(),
    val companion: CompanionSnapshot? = null,
    /** Seat making this player's decisions under a player-control effect (CR 723); null while self-controlled. */
    val controllingSeat: SeatId? = null,
    val eliminated: Boolean = false,
    val teamId: Int = seatId.value,
    val unlimitedHandSources: Set<ForgeCardId> = emptySet(),
)

/** Original designation identity remains stable when the playable card changes zones. */
data class CompanionSnapshot(
    val card: BoundCard,
    val originalInstanceId: Int,
    val available: Boolean,
)
