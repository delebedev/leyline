package leyline.game.state

import java.util.Random

/** A match's opening d20 roll: [winner] rolled [high], the other seat [low]. */
data class DieRoll(
    val winner: Int,
    val high: Int,
    val low: Int,
) {
    companion object {
        private const val SIDES = 20

        /** Draws the winner, unless [winner] fixes it, then two distinct d20 values. */
        fun draw(
            random: Random,
            winner: Int? = null,
        ): DieRoll {
            val seat = winner ?: (random.nextInt(2) + 1)
            var high: Int
            var low: Int
            do {
                high = random.nextInt(SIDES) + 1
                low = random.nextInt(SIDES) + 1
            } while (high <= low)
            return DieRoll(seat, high, low)
        }
    }
}
