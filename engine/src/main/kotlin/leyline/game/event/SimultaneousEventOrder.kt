package leyline.game.event

/**
 * Puts the events Forge reports for one simultaneous change in an order the
 * game defines, so a fixed-seed game emits the same frames on every run.
 *
 * Forge puts the counter types added to one card at once in a hash multiset
 * of an enum, whose order follows identity hash codes, which change from one
 * JVM run to the next. Consecutive counter changes on one card are therefore
 * ordered by counter type name. Annotations, and the ids they take, follow
 * event order.
 */
internal object SimultaneousEventOrder {
    fun canonical(events: List<GameEvent>): List<GameEvent> {
        val out = events.toMutableList()
        orderCounterRuns(out)
        return out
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
}
