package leyline.bridge.handoff

import org.slf4j.LoggerFactory

/**
 * Recent prompt calls, capped at [capacity].
 *
 * Policy defaults are also kept in [defaults] with their own cap, so a long
 * game's routine prompts cannot evict the decisions nobody was asked about.
 * [PromptOptionGap]s are kept in [gaps] under the same cap as [defaults].
 */
private val log = LoggerFactory.getLogger(PromptHistory::class.java)

internal class PromptHistory(
    private val capacity: Int,
    private val defaultCapacity: Int = capacity * 10,
) {
    private val entries = ArrayDeque<PromptRecord>(capacity)
    private val defaultEntries = ArrayDeque<PromptRecord>()
    private val gapEntries = ArrayDeque<PromptOptionGapRecord>()

    val snapshot: List<PromptRecord>
        get() = synchronized(entries) { entries.toList() }

    /** Every [PromptCallStatus.DEFAULTED_POLICY] record, oldest first, capped at [defaultCapacity]. */
    val defaults: List<PromptRecord>
        get() = synchronized(entries) { defaultEntries.toList() }

    /** Unnamed policy defaults evicted from [defaults] by its cap; nonzero means the unnamed defaults in [defaults] are incomplete. */
    val droppedDefaults: Int
        get() = synchronized(entries) { droppedDefaultCount }

    /** Every recorded [PromptOptionGap], oldest first, capped at [defaultCapacity]. */
    val gaps: List<PromptOptionGapRecord>
        get() = synchronized(entries) { gapEntries.toList() }

    /** Gaps evicted from [gaps] by its cap; nonzero means [gaps] is incomplete. */
    val droppedGaps: Int
        get() = synchronized(entries) { droppedGapCount }

    private var droppedDefaultCount = 0
    private var droppedGapCount = 0

    fun record(
        request: PromptRequest,
        outcome: PromptCallStatus,
        result: List<Int>,
    ) {
        val record =
            PromptRecord(
                promptType = request.promptType,
                route = request.route,
                message = request.message,
                options = request.options,
                min = request.min,
                max = request.max,
                candidateCount = request.candidateRefs.size,
                outcome = outcome,
                result = result,
                callerFrames = forgeCallerFrames(),
                costSelectionWeights = request.costSelectionWeights,
                minSelectionWeight = request.minSelectionWeight,
            )
        synchronized(entries) {
            if (entries.size >= capacity) entries.removeFirst()
            entries.addLast(record)
            if (outcome == PromptCallStatus.DEFAULTED_POLICY) {
                if (defaultEntries.size >= defaultCapacity) {
                    if (defaultEntries.removeFirst().isUnnamedDefault()) droppedDefaultCount++
                }
                defaultEntries.addLast(record)
            }
        }
    }

    fun recordGap(
        request: PromptRequest,
        gap: PromptOptionGap,
        optionIndices: List<Int>,
        detail: String? = null,
    ) {
        log.warn(
            "prompt option gap {}: {}/{} \"{}\" options={} detail={}",
            gap,
            request.promptType,
            request.route.semantic,
            request.message,
            optionIndices.map { request.options.getOrNull(it) },
            detail,
        )
        val record =
            PromptOptionGapRecord(
                gap = gap,
                promptType = request.promptType,
                semantic = request.route.semantic,
                message = request.message,
                options = request.options,
                optionIndices = optionIndices,
                callerFrames = forgeCallerFrames(),
                detail = detail,
            )
        synchronized(entries) {
            if (gapEntries.size >= defaultCapacity) {
                gapEntries.removeFirst()
                droppedGapCount++
            }
            gapEntries.addLast(record)
        }
    }

    fun clear() {
        synchronized(entries) {
            entries.clear()
            defaultEntries.clear()
            gapEntries.clear()
            droppedDefaultCount = 0
            droppedGapCount = 0
        }
    }

    /** The Forge frames nearest the prompt call, which name the effect or cost that asked. */
    private fun forgeCallerFrames(): List<String> =
        Thread
            .currentThread()
            .stackTrace
            .drop(4)
            .filter { it.className.startsWith("forge.") }
            .take(6)
            .map { "${it.className.substringAfterLast('.')}#${it.methodName}:${it.lineNumber}" }
}

/**
 * Named automatic answers also record as policy defaults; only the unnamed ones are audit findings.
 * An answer recorded with a [PromptOptionGap] is counted through [PromptHistory.gaps].
 */
internal fun PromptRecord.isUnnamedDefault(): Boolean =
    (route as? ResolvedPromptRoute.AutoResolve)?.let { it.rule == null && it.gap == null } ?: true
