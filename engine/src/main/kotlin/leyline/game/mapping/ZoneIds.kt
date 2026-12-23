package leyline.game.mapping

import leyline.bridge.types.RevealZone
import leyline.bridge.types.SeatId

/** Protocol zone IDs matching expected protocol layout (starting at 18). */
object ZoneIds {
    /** Object status zone; no ZoneInfo container is emitted. */
    const val PHASED_OUT = 12
    const val REVEALED_P1 = 18
    const val REVEALED_P2 = 19
    const val SUPPRESSED = 24
    const val PENDING = 25
    const val COMMAND = 26
    const val STACK = 27
    const val BATTLEFIELD = 28
    const val EXILE = 29
    const val LIMBO = 30
    const val P1_HAND = 31
    const val P1_LIBRARY = 32
    const val P1_GRAVEYARD = 33
    const val P1_SIDEBOARD = 34
    const val P2_HAND = 35
    const val P2_LIBRARY = 36
    const val P2_GRAVEYARD = 37
    const val P2_SIDEBOARD = 38

    private val supportedSeats = 1..4
    val hands = supportedSeats.map(::handOf).toSet()
    val libraries = supportedSeats.map(::libraryOf).toSet()
    val graveyards = supportedSeats.map(::graveyardOf).toSet()
    val sideboards = supportedSeats.map(::sideboardOf).toSet()
    val revealed = supportedSeats.map(::revealedOf).toSet()

    fun ownerOf(zoneId: Int): Int? =
        when (zoneId) {
            in P1_HAND..sideboardOf(supportedSeats.last) -> 1 + (zoneId - P1_HAND) / 4
            in revealed -> 1 + zoneId - REVEALED_P1
            else -> null
        }

    fun handOf(seatId: Int): Int = P1_HAND + 4 * (seatId - 1)

    fun libraryOf(seatId: Int): Int = P1_LIBRARY + 4 * (seatId - 1)

    fun graveyardOf(seatId: Int): Int = P1_GRAVEYARD + 4 * (seatId - 1)

    fun sideboardOf(seatId: Int): Int = P1_SIDEBOARD + 4 * (seatId - 1)

    fun handOf(seat: SeatId): Int = handOf(seat.value)

    fun libraryOf(seat: SeatId): Int = libraryOf(seat.value)

    fun graveyardOf(seat: SeatId): Int = graveyardOf(seat.value)

    fun sideboardOf(seat: SeatId): Int = sideboardOf(seat.value)

    fun revealedOf(seatId: Int): Int = REVEALED_P1 + seatId - 1

    fun revealedOf(seat: SeatId): Int = revealedOf(seat.value)

    fun revealZone(
        zone: RevealZone,
        ownerSeat: SeatId,
    ): Int =
        when (zone) {
            RevealZone.HAND -> handOf(ownerSeat)
            RevealZone.LIBRARY -> libraryOf(ownerSeat)
            RevealZone.SIDEBOARD -> sideboardOf(ownerSeat)
            RevealZone.GRAVEYARD -> graveyardOf(ownerSeat)
            RevealZone.BATTLEFIELD -> BATTLEFIELD
            RevealZone.EXILE -> EXILE
            RevealZone.COMMAND -> COMMAND
            RevealZone.STACK -> STACK
        }
}
