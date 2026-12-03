package leyline.copilot

/**
 * A board [SnapshotHydration] could not rebuild. [stage] names the hydration step that threw, so
 * the reason tells which carried feature to look at without reading the server log.
 */
internal data class SnapshotHydrationFailure(
    val stage: String,
    val exceptionClass: String,
    val message: String?,
) {
    val reason: String
        get() = "snapshot unavailable: hydration failed at $stage: $exceptionClass" + message?.let { ": $it" }.orEmpty()

    /** `unsafe` with delivery `unavailable`: no proposal from this consult may be sent. */
    val fidelity: SnapshotFidelityReport
        get() =
            SnapshotFidelityReport(
                grade = "unsafe",
                features =
                    listOf(
                        SnapshotFidelityFeature(
                            feature = FEATURE,
                            status = "mismatch",
                            count = 1,
                            detail = reason.removePrefix("snapshot unavailable: "),
                        ),
                    ),
                delivery = "unavailable",
                unavailableReasons = listOf("$FEATURE:$stage:$exceptionClass"),
            )

    companion object {
        const val FEATURE = "hydration"

        /** Hydration and the snapshot helpers it calls (stack import, placement corrections). */
        private const val HYDRATION_CLASS_PREFIX = "leyline.copilot.Snapshot"

        /** Placement's replacement suppression runs on Forge's event bus during card placement. */
        private val SUPPRESSION_CLASS = PlacedReplacementSuppression::class.java.name

        /** The consult calls hydration; its frames are the caller, not a hydration step. */
        private val CONSULT_CLASS = SnapshotConsult::class.java.name
        private val PASS_THROUGH_STEPS =
            setOf("hydrate", "hydrateWithReport", "importCurrentState", "applyGameOnThread", "beforeStateEffects", "access")

        /**
         * Puzzle application rethrows the game thread's failure wrapped; the innermost cause
         * carries the frames. The stage is the innermost snapshot step on that stack, then
         * Forge's card placement, then the rest of Forge's puzzle application.
         */
        fun of(thrown: Throwable): SnapshotHydrationFailure {
            val root = causes(thrown).last()
            val stage =
                root.stackTrace.firstNotNullOfOrNull { frame ->
                    val method = frame.methodName.substringBefore('$')
                    when {
                        (frame.className.startsWith(HYDRATION_CLASS_PREFIX) || frame.className == SUPPRESSION_CLASS) &&
                            !frame.className.startsWith(CONSULT_CLASS) &&
                            method !in PASS_THROUGH_STEPS -> method
                        frame.className == "forge.game.GameState" && method == "setupPlayerState" -> "card_placement"
                        else -> null
                    }
                } ?: "puzzle_application"
            val exceptionClass = root.javaClass.simpleName.ifBlank { root.javaClass.name }
            return SnapshotHydrationFailure(stage, exceptionClass, root.message)
        }

        /** [thrown] and its causes, outermost first, ending before the first cause already seen. */
        fun causes(thrown: Throwable): Sequence<Throwable> {
            val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
            return generateSequence(thrown) { it.cause }.takeWhile { seen.add(it) }
        }
    }
}
