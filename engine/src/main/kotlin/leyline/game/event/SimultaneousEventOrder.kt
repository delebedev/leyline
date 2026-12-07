package leyline.game.event

/**
 * Puts the events Forge reports for one simultaneous change in an order the
 * game defines, so a fixed-seed game emits the same frames on every run.
 *
 * Forge reports some simultaneous changes by iterating collections keyed by
 * identity hash codes, which change from one JVM run to the next: blockers deal
 * their combat damage in the order of a map keyed by attacking band, and the
 * counter types put on one card at once come from a hash multiset of an enum.
 * Annotations, and the ids they take, follow event order.
 *
 * - Blockers' combat damage in one step is ordered by the blocker's Forge card
 *   id, then by the damaged card's. The reordered events take the positions
 *   blockers' damage held, so attackers' damage, which Forge deals first and in
 *   a stable order, and every other event of the frame stay where Forge put
 *   them.
 * - Consecutive counter changes on one card are ordered by counter type name.
 *
 * A step change ends a group, so the damage of a first-strike step never mixes
 * with the regular damage step's.
 */
internal object SimultaneousEventOrder {
    fun canonical(events: List<GameEvent>): List<GameEvent> {
        val out = events.toMutableList()
        var start = 0
        for (i in 0..out.size) {
            if (i == out.size || out[i] is GameEvent.PhaseChanged) {
                orderBlockerDamage(out, start, i)
                start = i + 1
            }
        }
        orderCounterRuns(out)
        return out
    }

    private fun orderBlockerDamage(
        events: MutableList<GameEvent>,
        from: Int,
        to: Int,
    ) {
        val slots = (from until to).filter { (events[it] as? GameEvent.DamageDealtToCard)?.fromBlocker == true }
        if (slots.size < 2) return
        val sorted = slots.map { events[it] as GameEvent.DamageDealtToCard }.sortedWith(BLOCKER_DAMAGE_ORDER)
        slots.forEachIndexed { index, slot -> events[slot] = sorted[index] }
    }

    private fun orderCounterRuns(events: MutableList<GameEvent>) {
        var start = 0
        while (start < events.size) {
            val first = events[start] as? GameEvent.CountersChanged
            var end = start + 1
            if (first != null) {
                while (end < events.size && (events[end] as? GameEvent.CountersChanged)?.cardId == first.cardId) end++
                if (end - start > 1) {
                    val run = events.subList(start, end)
                    val sorted = run.sortedBy { (it as GameEvent.CountersChanged).counterType }
                    sorted.forEachIndexed { index, event -> run[index] = event }
                }
            }
            start = end
        }
    }

    private val BLOCKER_DAMAGE_ORDER =
        compareBy<GameEvent.DamageDealtToCard>({ it.sourceCardId.value }, { it.targetCardId.value })
}
