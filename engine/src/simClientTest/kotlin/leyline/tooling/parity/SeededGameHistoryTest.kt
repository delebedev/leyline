package leyline.tooling.parity

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import leyline.SimClientTag
import leyline.game.data.ForgeCardRepository
import java.io.File

/**
 * A seeded game plays the same whatever games its JVM played before it: Forge
 * and Leyline keep process-wide caches, and filling one must not draw from the
 * running game's random stream.
 */
class SeededGameHistoryTest :
    FunSpec({
        tags(SimClientTag)

        test("a seeded game plays the same frames before and after another game") {
            val contentRoot = File(System.getProperty("leyline.content.root") ?: ".")
            val games = ParityGames(ForgeCardRepository.open(), contentRoot)
            val game = GAMES.single { it.name == "ai-elves-vs-burn" }
            val other = GAMES.single { it.name == "ai-doomsday-vs-tokens" }

            val before = games.play(game)
            games.play(other)
            val after = games.play(game)

            before.outcome shouldBe "completed"
            after.outcome shouldBe "completed"
            val firstDifference =
                (0 until maxOf(before.frames.size, after.frames.size))
                    .firstOrNull { !(before.frames.getOrNull(it) contentEquals after.frames.getOrNull(it)) }
            firstDifference shouldBe null
        }
    })
