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

        test("the consult calling hydration is not reported as the failing stage") {
            val failure =
                SnapshotHydrationFailure.of(
                    thrownAt(
                        "leyline.game.state.GameBridge" to "<init>",
                        "leyline.copilot.SnapshotHydration" to "hydrateWithReport",
                        "leyline.copilot.SnapshotConsult" to "consult",
                    ),
                )

            failure.stage shouldBe "puzzle_application"
        }

        test("an exception class without a simple name is reported by its full name") {
            val anonymous = object : RuntimeException("boom") {}

            SnapshotHydrationFailure.of(anonymous).exceptionClass shouldBe anonymous.javaClass.name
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

        test("a throw while suppressing placed replacements names the suppression step") {
            val failure =
                SnapshotHydrationFailure.of(
                    thrownAt(
                        "forge.game.Game" to "getCardsIn",
                        "leyline.copilot.PlacedReplacementSuppression" to "suppressPlaced",
                        "leyline.copilot.PlacedReplacementSuppression" to "onZone",
                        "forge.game.GameState" to "setupPlayerState",
                    ),
                )

            failure.stage shouldBe "suppressPlaced"
        }
    })
