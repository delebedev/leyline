package leyline.game.state

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import leyline.IntegrationTag
import leyline.bridge.bootstrap.GameBootstrap
import leyline.bridge.types.SeatId
import leyline.game.InMemoryCardRepository
import leyline.testkit.TestCardRegistry

/** Each match draws from its own random stream, whatever matches were started earlier on the same thread. */
class MatchRandomStreamTest :
    FunSpec({

        tags(IntegrationTag)

        beforeSpec {
            GameBootstrap.initializeCardDatabase(quiet = true)
            TestCardRegistry.ensureRegistered()
        }

        /** The seat's hand after one mulligan, in order: the redraw shuffles on the match's engine thread. */
        fun mulliganHand(b: GameBridge): List<String> {
            check(b.submitMull(SeatId(1)))
            return b.getHandCards(SeatId(1)).map { it.name }
        }

        fun solo(seed: Long): List<String> {
            val b = GameBridge(cardRepository = InMemoryCardRepository())
            return try {
                b.start(seed = seed)
                mulliganHand(b)
            } finally {
                b.shutdown()
            }
        }

        test("a seeded match replays identically after a later match on the same thread shuffles") {
            val expected42 = solo(42L)
            val expected43 = solo(43L)
            check(expected42 != expected43) { "the two seeds must deal different hands" }

            listOf<Long?>(null, 43L).forEach { secondSeed ->
                val first = GameBridge(cardRepository = InMemoryCardRepository())
                val second = GameBridge(cardRepository = InMemoryCardRepository())
                try {
                    first.start(seed = 42L)
                    second.start(seed = secondSeed)
                    val secondHand = mulliganHand(second)
                    assertSoftly {
                        withClue("seed 42 after a match seeded $secondSeed") { mulliganHand(first) shouldBe expected42 }
                        if (secondSeed != null) secondHand shouldBe expected43
                    }
                } finally {
                    first.shutdown()
                    second.shutdown()
                }
            }
        }
    })
