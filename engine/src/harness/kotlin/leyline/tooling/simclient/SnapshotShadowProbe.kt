package leyline.tooling.simclient

import forge.util.MyRandom
import kotlinx.serialization.Serializable
import leyline.bridge.types.SeatId
import leyline.copilot.CopilotProposalService
import leyline.copilot.PromptDecisionResult
import leyline.copilot.PromptDecisionSource
import leyline.copilot.PromptUnavailableReason
import leyline.copilot.SimDecision
import leyline.copilot.SnapshotDecisionConsult
import leyline.game.state.GameBridge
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
 * [SnapshotDifference]; the rest count as noise. Both sides' nth ask draws from
 * the same seeded random stream, so a rerun finds the same differences.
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
 *   - uncovered    — repeatable, and the snapshot did not choose or could not be asked
 *   - bothUnavailable — both sides were asked and neither chose
 *   - error        — state rebuild or consult threw, or neither side could be asked
 */
internal class SnapshotShadowProbe(
    private val harness: MatchFlowHarness,
    private val seat: Int = 1,
    snapshotSource: SnapshotProposalSource = SnapshotProposalSource(harness, seat),
    /** Owned by the caller, who reads it even when the game throws or runs out of time. */
    private val differences: MutableList<SnapshotDifference> = mutableListOf(),
    private val consult: (GREToClientMessage, onBoard: (GameBridge) -> Unit) -> SnapshotDecisionConsult = snapshotSource::decide,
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
        try {
            compare(prompt, fingerprint)
        } finally {
            MyRandom.setRandom(gameStream)
        }
    }

    private fun compare(
        prompt: GREToClientMessage,
        fingerprint: Long,
    ) {
        val key = prompt.type.name
        val b = byPrompt.getOrPut(key) { Bucket() }
        b.probed++

        fun seed(ask: Int) = MyRandom.setRandom(Random(31 * fingerprint + ask))

        fun askLive(ask: Int): PromptDecisionResult {
            seed(ask)
            return liveService.decide(prompt)
        }

        val live =
            runCatching { askLive(0) }.getOrElse {
                b.error++
                log.debug("shadow live propose failed {}: {}", key, it.message)
                return
            }
        val snapshot =
            runCatching { consult(prompt) { seed(0) } }.getOrElse {
                b.error++
                unavailableReasons.merge("ConsultFailed", 1, Int::plus)
                log.debug("shadow snapshot consult failed {}: {}", key, it.message)
                return
            }
        recordTelemetry(snapshot)

        val snapshotAnswer = snapshot.result.answer()
        if (live.answer() == snapshotAnswer) {
            when {
                snapshotAnswer.failed -> b.error++
                snapshotAnswer.decision == null -> b.bothUnavailable++
                else -> b.match++
            }
            return
        }
        var rebuiltFacts: Map<String, Set<String>>? = null
        val liveAnswers = answers(live, ::askLive)
        val snapshotAnswers =
            answers(snapshot.result) { ask ->
                consult(prompt) { rebuilt ->
                    rebuiltFacts = runCatching { boardFacts(rebuilt) }.getOrNull()
                    seed(ask)
                }.result
            }
        when {
            liveAnswers.any { !it.failed && it in snapshotAnswers } -> {
                b.noise++
                return
            }
            snapshotAnswer.decision == null -> b.uncovered++
            else -> b.mismatch++
        }
        val board =
            runCatching { boardDifferences(boardFacts(harness.bridge), checkNotNull(rebuiltFacts)) }
                .getOrElse { mapOf("board not compared" to emptyList()) }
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

    /** One answer to a prompt: a [decision], none, or [failed] when the side could not be asked at all. */
    private data class Answer(
        val decision: SimDecision?,
        val failed: Boolean = false,
    )

    private fun PromptDecisionResult.answer(): Answer =
        when (this) {
            is PromptDecisionResult.Chosen -> Answer(decision.withoutIdOrder())
            is PromptDecisionResult.Unavailable -> Answer(null, failed = reason == PromptUnavailableReason.ConsultFailed)
        }

    private fun answers(
        first: PromptDecisionResult,
        ask: (Int) -> PromptDecisionResult,
    ): Set<Answer> =
        setOf(first.answer()) + (1 until ASKS).map { n -> runCatching { ask(n).answer() }.getOrElse { Answer(null, failed = true) } }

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
    private fun describe(answer: Answer): String =
        answer.decision?.auditDigest()?.replace(Regex("\\b\\d+\\b")) { id ->
            val card = id.value.toIntOrNull()?.let(harness.accumulator.objects::get)
            val name = card?.let { harness.bridge.cardRepository.findNameByGrpId(it.grpId) }
            if (name == null) id.value else "${id.value}($name)"
        } ?: if (answer.failed) "failed" else "none"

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

/** The decision with its ids sorted wherever their order carries no meaning: the two boards list the same cards differently. */
private fun SimDecision.withoutIdOrder(): SimDecision =
    when (this) {
        is SimDecision.DeclareAttackers -> copy(attackerInstanceIds = attackerInstanceIds.sorted())
        is SimDecision.SelectTargets -> copy(targetGroups = targetGroups.mapValues { it.value.sorted() })
        is SimDecision.UnselectTargets -> copy(targetGroups = targetGroups.mapValues { it.value.sorted() })
        is SimDecision.SelectN -> copy(selectedInstanceIds = selectedInstanceIds.sorted())
        is SimDecision.Search -> copy(itemsFound = itemsFound.sorted())
        is SimDecision.GroupedSearch -> copy(itemsFound = itemsFound.sorted())
        is SimDecision.GroupedSearchAcrossGroups -> copy(rows = rows.map { it.copy(itemsFound = it.itemsFound.sorted()) })
        is SimDecision.EffectCost -> copy(selectedInstanceIds = selectedInstanceIds.sorted())
        is SimDecision.SelectCounters -> copy(selections = selections.sortedWith(compareBy({ it.instanceId }, { it.counterType })))
        is SimDecision.ModalChoice -> copy(selectedGrpIds = selectedGrpIds.sorted())
        else -> this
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
