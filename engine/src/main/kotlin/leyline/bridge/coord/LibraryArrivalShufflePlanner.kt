package leyline.bridge.coord

import leyline.bridge.types.InstanceId
import leyline.bridge.types.ProjectionKey
import leyline.bridge.types.SeatId
import leyline.bridge.types.StackAbilityKey
import leyline.game.bundle.BundleBuilder
import leyline.game.event.FrameEventLog
import leyline.game.event.GameEvent
import leyline.game.event.Zone
import leyline.game.mapping.ZoneIds

/**
 * Splits a cut in which a card enters a library and that library is then shuffled into two frames:
 * the arrival with the rest of the cut, then the shuffle, which deletes the arrival's instance ID.
 * The arrival frame lists each arrival where it entered the library's prior order, since its snapshot
 * already holds the shuffled order.
 * protocol: Shuffle.separate-gsm
 *
 * Every frame of a cut projects the same final state, so the split is made only when no card moves
 * after the shuffle; otherwise the later move would show in the arrival frame without its transfer.
 */
internal object LibraryArrivalShufflePlanner {
    /** [instanceIdBefore] gives an object's instance ID before the cut, which names the shuffle's affector. */
    fun split(
        spec: BundleBuilder.PlaybackFrameSpec,
        instanceIdBefore: (ProjectionKey) -> InstanceId?,
    ): List<BundleBuilder.PlaybackFrameSpec> {
        val events = spec.events.events
        val moves = spec.events.zoneMoves
        val shuffleIndex =
            events.indexOfFirst { event ->
                event is GameEvent.LibraryShuffled &&
                    event.zoneMovesBefore == moves.size &&
                    moves.any { it.to == Zone.Library && it.toSeat == event.seatId }
            }
        if (shuffleIndex < 0) return listOf(spec)
        val (shuffles, rest) =
            events.withIndex().partition { (index, event) -> index >= shuffleIndex && event is GameEvent.LibraryShuffled }
        val markedSeats = mutableSetOf<SeatId>()
        val shuffleEvents =
            shuffles.map { (index, event) ->
                event as GameEvent.LibraryShuffled
                val ability =
                    events
                        .drop(index)
                        .filterIsInstance<GameEvent.SpellResolved>()
                        .firstOrNull { it.isAbility || it.isTrigger }
                        ?.takeIf { it.cardId == event.affectorCardId }
                        ?.let { StackAbilityKey.of(it.abilityForgeId, it.cardId) }
                val shuffle =
                    event.copy(affectorInstanceId = ability?.let(instanceIdBefore) ?: event.affectorCardId?.let(instanceIdBefore))
                if (!markedSeats.add(shuffle.seatId)) return@map shuffle
                val arrivals = moves.filter { it.to == Zone.Library && it.toSeat == shuffle.seatId }.mapTo(mutableSetOf()) { it.cardId }
                shuffle.copy(arrivalCardIds = arrivals)
            }
        val libraryArrivals =
            moves
                .filter { it.to == Zone.Library && it.toSeat in markedSeats }
                .groupBy { ZoneIds.libraryOf(checkNotNull(it.toSeat).value) }
        return listOf(
            spec.copy(events = FrameEventLog(rest.map { it.value }, moves), echo = false, libraryArrivals = libraryArrivals),
            BundleBuilder.PlaybackFrameSpec(FrameEventLog(shuffleEvents)),
        )
    }
}
