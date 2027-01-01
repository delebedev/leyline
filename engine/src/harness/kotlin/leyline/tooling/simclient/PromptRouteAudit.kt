package leyline.tooling.simclient

import leyline.bridge.handoff.AutomaticAnswerRule
import leyline.bridge.handoff.PromptCallStatus
import leyline.bridge.handoff.PromptOptionGapRecord
import leyline.bridge.handoff.PromptRecord
import leyline.bridge.handoff.PromptSemantic
import leyline.bridge.handoff.ResolvedPromptRoute
import leyline.bridge.handoff.isSectionHeaderLabel
import leyline.bridge.handoff.isUnnamedDefault
import leyline.tooling.simclient.PromptRouteFinding
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType

data class PromptRouteAudit(
    val requestsByKind: Map<String, Int>,
    val samplesByKind: Map<String, String>,
    val findings: List<PromptRouteFinding>,
    val unnamedDefaultAnswers: List<UnnamedDefaultAnswer> = emptyList(),
    val automaticAnswersByRule: Map<String, Int> = emptyMap(),
    val promptOptionGaps: List<PromptOptionGapEntry> = emptyList(),
) {
    companion object {
        val Empty = PromptRouteAudit(emptyMap(), emptyMap(), emptyList())
    }
}

object PromptRouteAuditor {
    const val SAME_GRE_ROUTE_UNVERIFIED = "same_gre_route_unverified"
    const val DROPPED_DEFAULTS = "DefaultHistoryOverflow"
    const val DROPPED_GAPS = "GapHistoryOverflow"

    /**
     * @param droppedHistory number of calls missing from [history] compared with the whole-game histogram
     * @param defaults every policy default of the game; [history] may be capped and
     *   miss early ones.
     * @param droppedDefaults defaults evicted from [defaults] by its own cap
     * @param gaps every prompt option gap of the game
     * @param droppedGaps gaps evicted from [gaps] by its cap
     */
    @Suppress("LongParameterList")
    fun audit(
        history: List<PromptRecord>,
        promptHistogram: Map<GREMessageType, Int>,
        defaults: List<PromptRecord> = history.filter { it.outcome == PromptCallStatus.DEFAULTED_POLICY },
        droppedDefaults: Int = 0,
        gaps: List<PromptOptionGapRecord> = emptyList(),
        droppedGaps: Int = 0,
        droppedHistory: Int = 0,
    ): PromptRouteAudit {
        val unnamedDefaultAnswers = unnamedDefaultAnswers(defaults) + listOfNotNull(droppedDefaultsEntry(droppedDefaults))
        val promptOptionGaps = promptOptionGaps(gaps) + listOfNotNull(droppedGapsEntry(droppedGaps))
        val automaticAnswersByRule =
            defaults
                .mapNotNull { it.automaticRule()?.name }
                .groupingBy { it }
                .eachCount()
                .toSortedMap()
        if (history.isEmpty() && droppedHistory == 0) {
            return PromptRouteAudit.Empty.copy(
                unnamedDefaultAnswers = unnamedDefaultAnswers,
                automaticAnswersByRule = automaticAnswersByRule,
                promptOptionGaps = promptOptionGaps,
            )
        }

        val requestsByKind = history.groupingBy { it.kindKey() }.eachCount().toSortedMap()
        val samplesByKind =
            history
                .groupBy { it.kindKey() }
                .mapValues { (_, records) -> records.first().message.compactSample() }
                .toSortedMap()
        if (droppedHistory > 0) {
            // A suffix cannot be compared with a whole game's emitted request counts.
            val incomplete =
                PromptRouteFinding(
                    bucket = "incomplete_history",
                    routeKey = "PromptHistory",
                    enginePromptType = "",
                    semantic = "",
                    expectedGreType = "",
                    expectedCount = history.size + droppedHistory,
                    emittedCount = history.size,
                    outcomeCounts = emptyMap(),
                    sampleMessage = "$droppedHistory earlier calls missing from route history",
                )
            return PromptRouteAudit(
                requestsByKind,
                samplesByKind,
                listOf(incomplete),
                unnamedDefaultAnswers,
                automaticAnswersByRule,
                promptOptionGaps,
            )
        }
        val emittedByGreType = promptHistogram.toRouteNames()
        val expectedRoutes = history.mapNotNull { record -> record.expectedRoute()?.let { it to record } }
        val expectedByGreType = expectedRoutes.groupingBy { it.first.expectedGreType }.eachCount()
        val routeKeysByGreType =
            expectedRoutes
                .groupBy { it.first.expectedGreType }
                .mapValues { (_, routes) -> routes.map { it.first.routeKey }.toSet() }
        val findings =
            expectedRoutes
                .groupBy { it.first.routeKey }
                .values
                .mapNotNull { routeRecords ->
                    val route = routeRecords.first().first
                    val records = routeRecords.map { it.second }
                    val emitted = emittedByGreType[route.expectedGreType] ?: 0
                    val outcomes = records.groupingBy { it.outcome.name }.eachCount().toSortedMap()
                    val expectedForType = expectedByGreType.getValue(route.expectedGreType)
                    val bucket =
                        when {
                            emitted < expectedForType ->
                                classifyBucket(expectedCount = records.size, emittedCount = emitted, outcomeCounts = outcomes)
                            routeKeysByGreType.getValue(route.expectedGreType).size > 1 -> SAME_GRE_ROUTE_UNVERIFIED
                            else -> return@mapNotNull null
                        }
                    PromptRouteFinding(
                        bucket = bucket,
                        routeKey = route.routeKey,
                        enginePromptType = route.enginePromptType,
                        semantic = route.semantic.name,
                        expectedGreType = route.expectedGreType,
                        expectedCount = records.size,
                        emittedCount = emitted,
                        outcomeCounts = outcomes,
                        sampleMessage = records.first().message.compactSample(),
                    )
                }.sortedWith(compareBy<PromptRouteFinding> { it.bucket }.thenBy { it.routeKey })
        return PromptRouteAudit(requestsByKind, samplesByKind, findings, unnamedDefaultAnswers, automaticAnswersByRule, promptOptionGaps)
    }

    /** Prompt option gaps grouped by gap, the Forge code that asked, and the prompt kind. */
    fun promptOptionGaps(gaps: List<PromptOptionGapRecord>): List<PromptOptionGapEntry> =
        gaps
            .groupBy { PromptOptionGapEntry.key(it.gap.name, askedBy(it.callerFrames), it.promptType, it.semantic.name) }
            .map { (key, records) ->
                val first = records.first()
                PromptOptionGapEntry(
                    key = key,
                    count = records.size,
                    sampleMessage = first.message.compactSample(),
                    sampleOptions =
                        first.optionIndices
                            .take(
                                MAX_SAMPLE_OPTIONS,
                            ).mapNotNull { first.options.getOrNull(it)?.compactSample() },
                    sampleDetail = first.detail?.compactSample(),
                )
            }.sortedBy { it.key }

    /** Gaps evicted before the audit make the gap count incomplete; the entry keeps a strict run from passing unchecked. */
    internal fun droppedGapsEntry(dropped: Int): PromptOptionGapEntry? =
        if (dropped <= 0) {
            null
        } else {
            PromptOptionGapEntry(
                key = DROPPED_GAPS,
                count = dropped,
                sampleMessage = "prompt option gaps evicted before the audit; earlier gaps may be missing",
                sampleOptions = emptyList(),
            )
        }

    /**
     * Decisions with two or more outcomes (including decline) that no player was asked about and no
     * [AutomaticAnswerRule] covers, grouped by the Forge code that asked. Any entry
     * fails a strict run.
     */
    fun unnamedDefaultAnswers(defaults: List<PromptRecord>): List<UnnamedDefaultAnswer> =
        defaults
            .filter { it.outcome == PromptCallStatus.DEFAULTED_POLICY && it.isUnnamedDefault() }
            .filter {
                val selectable = it.options.count { option -> !option.isSectionHeaderLabel() }
                it.max > 0 && selectable + (if (it.min == 0) 1 else 0) >= 2
            }.groupBy { Triple(askedBy(it.callerFrames), it.promptType, it.semantic.name) }
            .map { (key, records) ->
                UnnamedDefaultAnswer(
                    askedBy = key.first,
                    promptType = key.second,
                    semantic = key.third,
                    count = records.size,
                    sampleMessage = records.first().message.compactSample(),
                    sampleOptions =
                        records
                            .first()
                            .options
                            .take(MAX_SAMPLE_OPTIONS)
                            .map { it.compactSample() },
                )
            }.sortedWith(compareByDescending<UnnamedDefaultAnswer> { it.count }.thenBy { it.askedBy })

    /**
     * Defaults evicted before the audit may include unnamed ones, so the audit is
     * incomplete. The entry makes a strict run fail instead of passing unchecked.
     */
    internal fun droppedDefaultsEntry(dropped: Int): UnnamedDefaultAnswer? =
        if (dropped <= 0) {
            null
        } else {
            UnnamedDefaultAnswer(
                askedBy = DROPPED_DEFAULTS,
                promptType = "",
                semantic = "",
                count = dropped,
                sampleMessage = "policy defaults evicted before the audit; earlier unnamed defaults may be missing",
                sampleOptions = emptyList(),
            )
        }

    /**
     * Names the Forge effect, cost or handler that asked, from frames recorded nearest
     * first. Line numbers are dropped so one call site groups across Forge revisions.
     */
    internal fun askedBy(callerFrames: List<String>): String {
        val frames = callerFrames.map { it.substringBeforeLast(':') }

        fun className(frame: String) = frame.substringBefore('#')
        return frames.firstOrNull { frame ->
            val name = className(frame)
            name.endsWith("Effect") && name != "SpellAbilityEffect"
        } ?: frames.firstOrNull { frame ->
            val name = className(frame)
            name.startsWith("Cost") || name.endsWith("CostDecision") || name.endsWith("Handler")
        } ?: frames.firstOrNull()
            ?: "unknown"
    }

    private fun PromptRecord.expectedRoute(): ExpectedRoute? {
        val expectedGreType = route.expectedGreType() ?: return null
        return ExpectedRoute(
            routeKey = kindKey(),
            enginePromptType = promptType,
            semantic = semantic,
            expectedGreType = expectedGreType,
        )
    }

    private fun ResolvedPromptRoute.expectedGreType(): String? =
        when (this) {
            is ResolvedPromptRoute.Grouping -> "GroupReq"
            is ResolvedPromptRoute.ModalChoice -> "CastingTimeOptionsReq"
            is ResolvedPromptRoute.UnclassifiedEntityChoice -> "SelectNReq"
            is ResolvedPromptRoute.CardSelect -> "SelectNReq"
            is ResolvedPromptRoute.StaticChoice -> "SelectNReq"
            is ResolvedPromptRoute.RevealChoice -> "SelectNReq"
            is ResolvedPromptRoute.PayCosts -> "PayCostsReq"
            is ResolvedPromptRoute.Search ->
                if (semantic == PromptSemantic.GroupedSearch) "SearchFromGroupsReq" else "SearchReq"
            is ResolvedPromptRoute.SelectReplacement -> "SelectReplacementReq"
            is ResolvedPromptRoute.Order -> "OrderReq"
            is ResolvedPromptRoute.Distribution -> "DistributionReq"
            is ResolvedPromptRoute.Targeting -> "SelectTargetsReq"
            is ResolvedPromptRoute.CompatibilityCostSelection -> "SelectTargetsReq"
            is ResolvedPromptRoute.AutoResolve -> null
        }

    private fun classifyBucket(
        expectedCount: Int,
        emittedCount: Int,
        outcomeCounts: Map<String, Int>,
    ): String =
        when {
            outcomeCounts.getOrDefault(PromptCallStatus.TIMEOUT.name, 0) > 0 -> "defaulted_timeout"
            emittedCount == 0 && outcomeCounts.getOrDefault(PromptCallStatus.RESPONDED.name, 0) == expectedCount ->
                "swallowed_auto_resolve"
            else -> "wrong_req"
        }

    private fun PromptRecord.automaticRule(): AutomaticAnswerRule? = (route as? ResolvedPromptRoute.AutoResolve)?.rule

    private fun PromptRecord.kindKey(): String = "$promptType|${semantic.name}"

    private fun Map<GREMessageType, Int>.toRouteNames(): Map<String, Int> {
        val out = mutableMapOf<String, Int>()
        for ((type, count) in this) {
            out.merge(type.routeName(), count) { a, b -> a + b }
        }
        return out.toSortedMap()
    }

    private fun GREMessageType.routeName(): String =
        when (val base = name.replace(ENUM_TAG_SUFFIX, "")) {
            "SelectNreq" -> "SelectNReq"
            else -> base
        }

    private fun String.compactSample(): String = replace(Regex("\\s+"), " ").take(160)

    private data class ExpectedRoute(
        val routeKey: String,
        val enginePromptType: String,
        val semantic: PromptSemantic,
        val expectedGreType: String,
    )

    private val ENUM_TAG_SUFFIX = Regex("_[a-f0-9]{4}$")
    private const val MAX_SAMPLE_OPTIONS = 4
}
