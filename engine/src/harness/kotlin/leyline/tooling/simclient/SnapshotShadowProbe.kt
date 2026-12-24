package leyline.tooling.simclient

import forge.util.MyRandom
import kotlinx.serialization.Serializable
import leyline.bridge.types.SeatId
import leyline.copilot.CopilotProposalService
import leyline.copilot.PromptDecisionResult
import leyline.copilot.PromptDecisionSource
import leyline.copilot.SimDecision
import leyline.copilot.SnapshotDecisionConsult
import leyline.tooling.headless.MatchFlowHarness
import org.slf4j.LoggerFactory
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import java.util.Random

/**
 * Snapshot-fidelity probe. At each prompt the seat responds to, ask the SAME
 * decision brain ([CopilotProposalService]) on the active game and on a fresh
 * game hydrated from its serialized state, and compare the complete desired
 * decisions.
 *
 * Forge AI decides partly at random, so two answers that differ prove nothing.
 * Each side is then asked [ASKS] times: a difference is repeatable only when no
 * answer occurs on both sides. Every repeatable one is kept as a
 * [SnapshotDifference]; the rest count as noise.
 *
 * It never submits, builds the snapshot without frame events, and leaves the
 * game's random stream where it was, so a run plays the same game whatever the
 * probe finds. Native response encoding belongs to Copilot and is deliberately
 * outside this semantic probe.
 *
 * Buckets per prompt family:
 *   - match        — desired decisions are equal
 *   - noise        — they differ, but an answer occurs on both sides
 *   - mismatch     — repeatable, and the snapshot chose
 *   - uncovered    — repeatable, and the snapshot did not choose
 *   - bothUnavailable — neither side produced a desired decision
 *   - error        — state rebuild or consult threw
 */
internal class SnapshotShadowProbe(
    private val harness: MatchFlowHarness,
    private val seat: Int = 1,
    private val snapshotSource: SnapshotProposalSource = SnapshotProposalSource(harness, seat),
    private val consult: (GREToClientMessage) -> SnapshotDecisionConsult = snapshotSource::decide,
) {
    private val log = LoggerFactory.getLogger(SnapshotShadowProbe::class.java)
    private val liveService by lazy { CopilotProposalService(harness.bridge, SeatId(seat)) }
    private val seen = mutableSetOf<Long>()

    data class Bucket(
        var probed: Int = 0,
        var match: Int = 0,
        var noise: Int = 0,
        var mismatch: Int = 0,
        var uncovered: Int = 0,
        var bothUnavailable: Int = 0,
        var error: Int = 0,
    )

    private val byPrompt = linkedMapOf<String, Bucket>()
    private val differences = mutableListOf<SnapshotDifference>()
    private val fidelityGrades = linkedMapOf<String, Int>()
    private val importFindings = linkedMapOf<String, Int>()
    private val decisionSources = linkedMapOf<String, Int>()
    private val unavailableReasons = linkedMapOf<String, Int>()

    /** Per-prompt-family counts accumulated so far. */
    fun stats(): Map<String, Bucket> = byPrompt.mapValues { it.value.copy() }

    /** Every repeatable difference, in game order. */
    fun differences(): List<SnapshotDifference> = differences.toList()

    fun fidelityGrades(): Map<String, Int> = fidelityGrades.toMap()

    fun importFindings(): Map<String, Int> = importFindings.toMap()

    fun decisionSources(): Map<String, Int> = decisionSources.toMap()

    fun unavailableReasons(): Map<String, Int> = unavailableReasons.toMap()

    /** Probe [prompt] once. Deduped by (msgId, gsId) so loop revisits don't double-count. */
    fun observe(prompt: GREToClientMessage) {
        val fingerprint = (prompt.msgId.toLong() shl 32) or (prompt.gameStateId.toLong() and 0xffffffffL)
        if (!seen.add(fingerprint)) return
        val gameStream = MyRandom.getRandom()
        MyRandom.setRandom(Random(fingerprint))
        try {
            compare(prompt)
        } finally {
            MyRandom.setRandom(gameStream)
        }
    }

    private fun compare(prompt: GREToClientMessage) {
        val key = prompt.type.name
        val b = byPrompt.getOrPut(key) { Bucket() }
        b.probed++

        val live =
            runCatching { liveService.decide(prompt) }.getOrElse {
                b.error++
                log.debug("shadow live propose failed {}: {}", key, it.message)
                return
            }
        val snapshot =
            runCatching { consult(prompt) }.getOrElse {
                b.error++
                unavailableReasons.merge("ConsultFailed", 1, Int::plus)
                log.debug("shadow snapshot consult failed {}: {}", key, it.message)
                return
            }
        recordTelemetry(snapshot)

        val liveDecision = live.decision()
        val snapshotDecision = snapshot.result.decision()
        if (liveDecision == snapshotDecision) {
            if (liveDecision == null) b.bothUnavailable++ else b.match++
            return
        }
        val liveAnswers = answers(liveDecision) { liveService.decide(prompt) }
        val snapshotAnswers = answers(snapshotDecision) { consult(prompt).result }
        when {
            liveAnswers.any { it in snapshotAnswers } -> {
                b.noise++
                return
            }
            snapshotDecision == null -> b.uncovered++
            else -> b.mismatch++
        }
        val board = runCatching { snapshotSource.boardDifferences() }.getOrElse { mapOf("board not compared" to listOf("${it.message}")) }
        val difference =
            SnapshotDifference(
                prompt = key,
                cause = (listOfNotNull(answeredHow(live, snapshot.result)) + board.keys).joinToString().ifEmpty { "same board" },
                turn = runCatching { harness.turn() }.getOrDefault(0),
                gameStateId = prompt.gameStateId,
                live = liveAnswers.map(::describe),
                snapshot = snapshotAnswers.map(::describe),
                board = board,
            )
        differences += difference
        log.warn("SNAPSHOT-SHADOW difference {}", difference)
    }

    private fun PromptDecisionResult.decision(): SimDecision? = (this as? PromptDecisionResult.Chosen)?.decision

    private fun answers(
        first: SimDecision?,
        ask: () -> PromptDecisionResult,
    ): Set<SimDecision?> = setOf(first) + List(ASKS - 1) { runCatching { ask().decision() }.getOrNull() }

    /** How the snapshot came to its answer, when that already tells it apart from the live one. */
    private fun answeredHow(
        live: PromptDecisionResult,
        snapshot: PromptDecisionResult,
    ): String? =
        when (snapshot) {
            is PromptDecisionResult.Unavailable -> "no answer (${snapshot.reason})"
            is PromptDecisionResult.Chosen ->
                "answered by ${snapshot.source}".takeIf {
                    snapshot.source != PromptDecisionSource.ForgeAi && snapshot.source != (live as? PromptDecisionResult.Chosen)?.source
                }
        }

    /** The decision's digest, with card names beside the instance ids it holds. */
    private fun describe(decision: SimDecision?): String =
        decision?.auditDigest()?.replace(Regex("\\b\\d+\\b")) { id ->
            val card = id.value.toIntOrNull()?.let(harness.accumulator.objects::get)
            val name = card?.let { harness.bridge.cardRepository.findNameByGrpId(it.grpId) }
            if (name == null) id.value else "${id.value}($name)"
        } ?: "none"

    private fun recordTelemetry(snapshot: SnapshotDecisionConsult) {
        fidelityGrades.merge(snapshot.fidelity.grade, 1, Int::plus)
        snapshot.fidelity.unavailableReasons.forEach { importFindings.merge(it, 1, Int::plus) }
        when (val result = snapshot.result) {
            is PromptDecisionResult.Chosen -> decisionSources.merge(result.source.name, 1, Int::plus)
            is PromptDecisionResult.Unavailable -> unavailableReasons.merge(result.reason.name, 1, Int::plus)
        }
    }

    fun logSummary(tag: String) {
        val probed = byPrompt.values.sumOf { it.probed }
        if (probed == 0) return
        val match = byPrompt.values.sumOf { it.match }
        val mismatch = byPrompt.values.sumOf { it.mismatch }
        val uncovered = byPrompt.values.sumOf { it.uncovered }
        val covered = match + mismatch
        val rate = if (covered > 0) 100.0 * match / covered else 0.0
        val perPrompt =
            byPrompt.entries.joinToString(";") { (k, v) ->
                "$k[p=${v.probed},m=${v.match},n=${v.noise},x=${v.mismatch},u=${v.uncovered},b=${v.bothUnavailable},e=${v.error}]"
            }
        log.info(
            "SNAPSHOT-SHADOW summary tag={} probed={} match={} mismatch={} uncovered={} decisionMatch%={} :: {}",
            tag,
            probed,
            match,
            mismatch,
            uncovered,
            "%.1f".format(rate),
            perPrompt,
        )
    }

    companion object {
        /** Times each side is asked before a difference counts as repeatable. */
        private const val ASKS = 4
    }
}

/** A prompt the rebuilt board answers differently from the live game however often both are asked, with what the two boards disagree about. */
@Serializable
data class SnapshotDifference(
    val prompt: String,
    /** How the snapshot answered and which parts of its board differ: the key the run summary groups by. */
    val cause: String,
    val turn: Int,
    val gameStateId: Int,
    val live: List<String>,
    val snapshot: List<String>,
    /** Per differing part of the board, the entries only one side has: `-` live only, `+` snapshot only. */
    val board: Map<String, List<String>>,
)

/** Differences of one prompt type and cause across a run. */
@Serializable
data class SnapshotDifferenceTotal(
    val count: Int,
    val rows: Int,
    val sample: SnapshotDifference,
)
