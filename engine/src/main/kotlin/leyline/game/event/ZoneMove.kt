package leyline.game.event

import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.GrpId
import leyline.bridge.types.SeatId

/** Immutable Forge-native cause identity frozen when a card moves zones. */
data class ZoneMoveCause(
    val sourceCardId: ForgeCardId?,
    val abilityForgeId: Int,
    val rootAbilityForgeId: Int,
    val api: String?,
    val costPayment: Boolean,
    val stackAbilityForgeId: Int = 0,
    /** The operation randomizes the group before placing it at the bottom of a library. */
    val randomBottom: Boolean = false,
)

/** One actual Forge zone operation, ordered within its frame. */
data class ZoneMove(
    val order: Int,
    val cardId: ForgeCardId,
    val from: Zone,
    val to: Zone,
    val cause: ZoneMoveCause?,
    val fromSeat: SeatId? = null,
    val toSeat: SeatId? = null,
    val publicFace: ZoneMovePublicFace? = null,
    val zeroToughness: Boolean = false,
    /** Index from the top where a card entering a library was put; null for other moves. */
    val libraryIndex: Int? = null,
)

/** The face visible on arrival, before any later move changes or conceals it. */
data class ZoneMovePublicFace(
    val grpId: GrpId,
    val ownerSeat: SeatId,
    val controllerSeat: SeatId,
)
