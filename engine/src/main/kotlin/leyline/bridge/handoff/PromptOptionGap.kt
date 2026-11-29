package leyline.bridge.handoff

/**
 * A player choice lost between the options Forge passed and the prompt the player saw.
 * Each gap is counted in [PromptHistory]; strict runs fail on a gap their known-gaps list does not name.
 */
enum class PromptOptionGap(
    val reason: String,
) {
    /** Options in a zone the prompt family cannot show the chooser, such as a library or an opponent's hand. */
    HiddenCandidates("the prompt family cannot show these options to the chooser"),

    /** Values with no protocol representation, such as a type outside the client's enum. */
    UnmappedValue("these values have no protocol representation"),

    /**
     * The prompt family could not fit Forge's options, so the player was asked a plain
     * choice over every option instead.
     */
    FamilyMisfit("the prompt family could not fit the options; a plain choice over every option was asked"),
}

/** Why a Forge option is absent from a published prompt without losing a choice. */
enum class OptionDropRule {
    /** Forge's "--CARDS IN ...:--" captions group options and are not answers. */
    SectionHeader,
}

/** One [PromptOptionGap] at one prompt call. [optionIndices] are Forge option indices the gap affects. */
data class PromptOptionGapRecord(
    val gap: PromptOptionGap,
    val promptType: String,
    val semantic: PromptSemantic,
    val message: String,
    val options: List<String>,
    val optionIndices: List<Int>,
    val callerFrames: List<String>,
    val detail: String? = null,
)

/**
 * Compares F, the options Forge passed to a choice, with P, the options the prompt
 * published. Each option in F must be published or dropped under an [OptionDropRule].
 */
object PromptOptionDiff {
    /** Option indices of F that are neither in [published] nor in [dropped]. */
    fun unaccounted(
        forgeOptionCount: Int,
        published: Collection<Int>,
        dropped: Map<Int, OptionDropRule> = emptyMap(),
    ): List<Int> {
        val shown = published.toSet()
        return (0 until forgeOptionCount).filter { it !in shown && it !in dropped }
    }
}

/** Every [PromptOptionGap] recorded on this bridge, oldest first. */
val InteractivePromptBridge.optionGaps: List<PromptOptionGapRecord> get() = promptHistory.gaps

/** Gaps evicted from [optionGaps] by its cap. */
val InteractivePromptBridge.droppedOptionGapCount: Int get() = promptHistory.droppedGaps

/** Count [gap] for the Forge options at [optionIndices] of [request]. */
fun InteractivePromptBridge.recordOptionGap(
    request: PromptRequest,
    gap: PromptOptionGap,
    optionIndices: List<Int>,
    detail: String? = null,
) = promptHistory.recordGap(request, gap, optionIndices, detail)

/**
 * Record [indices] chosen for [request] without publishing it, because [gap] left
 * nothing to ask over [gapIndices]. The answer is counted as a gap, not as an unnamed default.
 */
fun InteractivePromptBridge.recordGapAnswer(
    request: PromptRequest,
    gap: PromptOptionGap,
    gapIndices: List<Int>,
    indices: List<Int>,
) {
    recordOptionGap(request, gap, gapIndices)
    recordPolicyDefault(request.copy(route = ResolvedPromptRoute.AutoResolve(request.route.semantic, gap = gap)), indices)
}
