package leyline.bridge.handoff

import org.slf4j.LoggerFactory
import java.util.concurrent.CancellationException

private val log = LoggerFactory.getLogger(PromptHistory::class.java)

/**
 * Recent prompt calls, capped at [capacity].
 *
 * Policy defaults are also kept in [defaults] with their own cap, so a long
 * game's routine prompts cannot evict the decisions nobody was asked about.
 * [PromptOptionGap]s are kept in [gaps] under the same cap as [defaults].
 */
internal class PromptHistory(
    val capacity: Int,
    private val defaultCapacity: Int = capacity * 10,
) {
    private val entries = ArrayDeque<PromptRecord>(capacity)
    private val defaultEntries = ArrayDeque<PromptRecord>()
    private val gapEntries = ArrayDeque<PromptOptionGapRecord>()

    val snapshot: List<PromptRecord>
        get() = synchronized(entries) { entries.toList() }

    /** Calls evicted from [snapshot]. Its route counts cannot cover the whole game after eviction. */
    val dropped: Int
        get() = synchronized(entries) { droppedCount }

    private var droppedCount = 0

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
        checkNotStopped()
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
            if (entries.size >= capacity) {
                entries.removeFirst()
                droppedCount++
            }
            entries.addLast(record)
            if (outcome == PromptCallStatus.DEFAULTED_POLICY) {
                if (defaultEntries.size >= defaultCapacity) {
                    if (defaultEntries.removeFirst().isUnnamedDefault()) droppedDefaultCount++
                }
                defaultEntries.addLast(record)
            }
        }
    }

    @Volatile private var stoppedThread: Thread? = null

    /** Makes every later call on [thread] throw [CancellationException]; see [InteractivePromptBridge.stop]. */
    fun stop(thread: Thread?) {
        stoppedThread = thread
    }

    fun checkNotStopped() {
        val stopped = stoppedThread ?: return
        if (Thread.currentThread() === stopped) throw CancellationException("game loop shut down")
    }

    fun recordGap(
        request: PromptRequest,
        gap: PromptOptionGap,
        optionIndices: List<Int>,
        detail: String? = null,
    ) {
        checkNotStopped()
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
        // An effect Forge re-asks in a loop repeats one gap; it is logged once.
        val repeated =
            synchronized(entries) {
                val repeated = gapEntries.lastOrNull()?.sameGap(record) == true
                if (gapEntries.size >= defaultCapacity) {
                    gapEntries.removeFirst()
                    droppedGapCount++
                }
                gapEntries.addLast(record)
                repeated
            }
        if (!repeated) {
            log
                .atWarn()
                .addKeyValue("event", "prompt.option_gap")
                .addKeyValue("gap", gap.name)
                .addKeyValue("prompt_type", request.promptType)
                .log(
                    "prompt option gap {}: {}/{} \"{}\" options={} detail={}",
                    gap,
                    request.promptType,
                    request.route.semantic,
                    request.message,
                    optionIndices.map { request.options.getOrNull(it) },
                    detail,
                )
        }
    }

    /** Two gaps are the same when they differ at most in caller frames. */
    private fun PromptOptionGapRecord.sameGap(other: PromptOptionGapRecord): Boolean = copy(callerFrames = other.callerFrames) == other

    fun clear() {
        synchronized(entries) {
            entries.clear()
            droppedCount = 0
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
