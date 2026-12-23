package leyline.game.state

import java.util.Random

/** A match's opening d20 roll: [winner] rolled [high], the other seats in seat order [lower]. */
data class DieRoll(
    val winner: Int,
    val high: Int,
    val lower: List<Int>,
) {
    companion object {
        private const val SIDES = 20

        /** Draws the winner among [seats], unless [winner] fixes it, then d20 values of which the winner's is the highest. */
        fun draw(
            random: Random,
            winner: Int? = null,
            seats: Int = 2,
        ): DieRoll {
            require(winner == null || winner in 1..seats) { "Seat $winner cannot win the die roll of a match with $seats seats" }
            val seat = winner ?: (random.nextInt(seats) + 1)
            var high: Int
            var lower: List<Int>
            do {
                high = random.nextInt(SIDES) + 1
                lower = List(seats - 1) { random.nextInt(SIDES) + 1 }
            } while (lower.any { it >= high })
            return DieRoll(seat, high, lower)
        }
    }
}
