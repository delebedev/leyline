package leyline.game.annotations

import org.slf4j.LoggerFactory
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.Step
import java.util.PriorityQueue

/**
 * Enforces annotation partial-ordering constraints before numbering.
 *
 * The client processes annotations sequentially, accumulating state changes.
 * Each annotation handler sees the output of all prior handlers. This makes
 * ordering load-bearing — see individual [OrderRule] implementations for the
 * specific constraints.
 *
 * The merged frame contains rows from independent producers. Constraints
 * place each row before its consumers.
 *
 * Adding a new rule: implement [OrderRule] as a `data object` and add it to
 * [OrderRules.all].
 */
object AnnotationOrderEnforcer {
    private val log = LoggerFactory.getLogger(AnnotationOrderEnforcer::class.java)

    /**
     * Enforce partial ordering. Returns a reordered list if violations exist,
     * or the original list unchanged if ordering is already correct.
     *
     * When the rules contradict each other for this frame, logs the [OrderCycle]
     * and keeps the original order: live play goes on. Headless suites fail instead:
     * their stream check calls [cycle] on every emitted frame.
     *
     * O(n) for the common case (no violations).
     */
    fun enforce(
        annotations: List<AnnotationInfo>,
        frameEntryStep: Step? = null,
        resolutionSourceOwners: Map<Int, Int> = emptyMap(),
        sagaInstanceIds: Set<Int> = emptySet(),
        persistentAnnotations: List<AnnotationInfo> = emptyList(),
    ): List<AnnotationInfo> {
        val edges = ruleEdges(annotations, frameEntryStep, resolutionSourceOwners, sagaInstanceIds, persistentAnnotations)
        val violationCount = edges.count { it.from > it.to }
        if (violationCount == 0) return annotations
        val order = topologicalOrder(annotations.size, edges)
        if (order == null) {
            log.warn(cycleOf(annotations, edges).describe())
            return annotations
        }

        // Reordering is a routine safety-net correction. A cycle above remains actionable.
        log
            .atDebug()
            .addKeyValue("event", "annotations.reordered")
            .addKeyValue("annotation_count", annotations.size)
            .addKeyValue("violation_count", violationCount)
            .log("Annotation order corrected")
        return order.map { annotations[it] }
    }

    /** The cycle that keeps [enforce] from ordering this frame, or null when the rules can order it. */
    fun cycle(
        annotations: List<AnnotationInfo>,
        frameEntryStep: Step? = null,
        resolutionSourceOwners: Map<Int, Int> = emptyMap(),
        sagaInstanceIds: Set<Int> = emptySet(),
        persistentAnnotations: List<AnnotationInfo> = emptyList(),
    ): OrderCycle? {
        val edges = ruleEdges(annotations, frameEntryStep, resolutionSourceOwners, sagaInstanceIds, persistentAnnotations)
        // An order that satisfies every edge already exists, so no cycle can.
        if (edges.none { it.from > it.to }) return null
        return if (topologicalOrder(annotations.size, edges) == null) cycleOf(annotations, edges) else null
    }

    private class RuleEdge(
        val rule: OrderRule,
        val from: Int,
        val to: Int,
    )

    private fun ruleEdges(
        annotations: List<AnnotationInfo>,
        frameEntryStep: Step?,
        resolutionSourceOwners: Map<Int, Int>,
        sagaInstanceIds: Set<Int>,
        persistentAnnotations: List<AnnotationInfo>,
    ): List<RuleEdge> =
        OrderRules.all.flatMap { rule ->
            val edges =
                when (rule) {
                    PhaseOrStepFirstRule -> PhaseOrStepFirstRule.edges(annotations, frameEntryStep)
                    SameCardIncrementalRule -> SameCardIncrementalRule.edges(annotations, resolutionSourceOwners)
                    ResolutionLifecycleRule -> ResolutionLifecycleRule.edges(annotations, resolutionSourceOwners, sagaInstanceIds)
                    SourceSacrificeCostRule -> SourceSacrificeCostRule.edges(annotations, persistentAnnotations)
                    ObjectIdChangedFirstRule,
                    DamageLifetimeRule,
                    TokenCreatedFirstRule,
                    AbilityCreationFirstRule,
                    ResolveTransferOrderingRule,
                    SubmittedTargetsLeadsFrameRule,
                    ShuffleFollowsArrivalRule,
                    -> rule.edges(annotations)
                }
            edges.filter { (from, to) -> from != to }.map { (from, to) -> RuleEdge(rule, from, to) }
        }

    /**
     * Topological order of the row indices respecting [edges], or null when they
     * form a cycle. Preserves original order where no constraint exists (stable).
     *
     * Uses Kahn's algorithm with original-index tie-breaking for stability.
     */
    private fun topologicalOrder(
        n: Int,
        edges: List<RuleEdge>,
    ): List<Int>? {
        val inDegree = IntArray(n)
        val adjList = Array(n) { mutableListOf<Int>() }

        for (edge in edges) {
            adjList[edge.from].add(edge.to)
            inDegree[edge.to]++
        }

        // Priority queue with original index as tie-breaker (stable order)
        val queue = PriorityQueue<Int>()
        for (i in 0 until n) {
            if (inDegree[i] == 0) queue.add(i)
        }

        val result = mutableListOf<Int>()
        while (queue.isNotEmpty()) {
            val idx = queue.poll()
            result.add(idx)
            for (next in adjList[idx]) {
                inDegree[next]--
                if (inDegree[next] == 0) queue.add(next)
            }
        }
        return result.takeIf { it.size == n }
    }

    /**
     * The rows on a cycle and the rules whose edges join them: rows left once every
     * row without an unplaced predecessor, then every row without an unplaced
     * successor, is peeled off.
     */
    private fun cycleOf(
        annotations: List<AnnotationInfo>,
        edges: List<RuleEdge>,
    ): OrderCycle {
        val core = annotations.indices.toMutableSet()
        do {
            val peeled =
                core.filter { row -> edges.none { it.to == row && it.from in core } } +
                    core.filter { row -> edges.none { it.from == row && it.to in core } }
            core.removeAll(peeled.toSet())
        } while (peeled.isNotEmpty())
        val inside = edges.filter { it.from in core && it.to in core }
        return OrderCycle(
            rules = inside.map { it.rule.name }.distinct().sorted(),
            rows = core.sorted(),
            frameTypes = annotations.map { it.typeList },
        )
    }
}

/**
 * Rows of one frame that the [OrderRules] cannot order, because their edges form a cycle.
 *
 * @property rules names of the rules that contributed an edge between two rows of the cycle
 * @property rows indices of the rows on the cycle, in the frame as produced
 * @property frameTypes every row's annotation types, in the frame as produced
 */
data class OrderCycle(
    val rules: List<String>,
    val rows: List<Int>,
    val frameTypes: List<List<AnnotationType>>,
) {
    fun describe(): String =
        "Annotation ordering: rules ${rules.joinToString()} form a cycle over rows ${rows.joinToString()} " +
            "of frame [${frameTypes.withIndex().joinToString { (i, types) -> "$i:${types.joinToString("+")}" }}]; " +
            "the frame keeps its original order"
}
