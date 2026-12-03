package leyline.copilot

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import leyline.UnitTag

class SnapshotHydrationFailureTest :
    FunSpec({
        tags(UnitTag)

        fun thrownAt(vararg frames: Pair<String, String>): Throwable {
            val cause = NullPointerException("boom")
            cause.stackTrace = frames.map { (cls, method) -> StackTraceElement(cls, method, null, -1) }.toTypedArray()
            return IllegalStateException("Puzzle application failed", cause)
        }

        test("a snapshot helper called from the import names its own step") {
            val failure =
                SnapshotHydrationFailure.of(
                    thrownAt(
                        "forge.game.player.Player" to "getView",
                        "leyline.copilot.SnapshotPlacementCorrections" to "restoreLifeTotals",
                        "leyline.copilot.SnapshotHydration" to "importCurrentState",
                        "leyline.copilot.SnapshotHydration\$hydrateWithReport\$1" to "beforeStateEffects",
                        "forge.game.GameState" to "applyGameOnThread",
                    ),
                )

            failure.stage shouldBe "restoreLifeTotals"
            failure.exceptionClass shouldBe "NullPointerException"
        }

        test("a cause chain that loops ends at its last unseen exception") {
            val outer = IllegalStateException("outer")
            val inner = NullPointerException("inner")
            outer.initCause(inner)
            inner.initCause(outer)

            SnapshotHydrationFailure.of(outer).exceptionClass shouldBe "NullPointerException"
        }

        test("a throw inside Forge's card placement names card placement") {
            val failure =
                SnapshotHydrationFailure.of(
                    thrownAt(
                        "forge.game.ability.effects.ChooseTypeEffect" to "resolve",
                        "forge.game.GameState" to "setupPlayerState",
                        "forge.game.GameState" to "applyGameOnThread",
                    ),
                )

            failure.stage shouldBe "card_placement"
        }
    })
