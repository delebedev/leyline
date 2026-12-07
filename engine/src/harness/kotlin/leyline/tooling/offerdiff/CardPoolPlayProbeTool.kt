package leyline.tooling.offerdiff

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import forge.game.zone.ZoneType
import leyline.tooling.knowngaps.KnownGapList
import leyline.tooling.simclient.SimClientCardCatalog
import leyline.tooling.simclient.mapToJson
import leyline.tooling.simclient.openSimClientCardRepository
import leyline.tooling.simclient.simJsonString
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.File
import kotlin.system.exitProcess

/**
 * Command-line entry for [CardPoolPlayProbe]: reads card names and companion
 * states, takes every offered play of each state, and writes `results.jsonl`
 * (one line per card, zone and play), `summary.json` (verdicts and failure counts
 * by kind) and `gaps.txt` (every finding in the [KnownGapList] line format).
 *
 * `--strict` fails the run on any finding. With `--known-gaps`, it fails only on
 * a finding the list does not name, on a listed finding that no longer
 * reproduces, and on a malformed list.
 */
fun main(args: Array<String>) {
    exitProcess(CardPoolPlayProbeTool.run(args.toList()))
}

internal object CardPoolPlayProbeTool {
    fun run(args: List<String>): Int {
        val options =
            try {
                parse(args) ?: return 0
            } catch (ex: IllegalArgumentException) {
                return usageError(ex)
            } catch (ex: IllegalStateException) {
                return usageError(ex)
            }
        options.outDir.mkdirs()
        if (!options.verbose) quietLogs()
        val repository = openSimClientCardRepository(options.catalog, System.getenv("LEYLINE_CARD_DB"))
        val probe = CardPoolPlayProbe(repository)
        val states = probe.poolStates(options.cards, options.zones) + options.states
        val started = System.nanoTime()
        val resultsFile = File(options.outDir, "results.jsonl")
        resultsFile.writeText("")
        val results =
            probe.runAll(states) { result ->
                resultsFile.appendText(resultToJson(result))
                printResult(result)
            }
        val elapsedMs = (System.nanoTime() - started) / NANOS_PER_MILLI
        File(options.outDir, "summary.json").writeText(summaryJson(results, elapsedMs, options))
        printSummary(results, elapsedMs)
        val gaps = results.flatMapTo(sortedSetOf()) { CardPoolPlayProbe.keys(it) }
        File(options.outDir, "gaps.txt").writeText(KnownGapList.draft(gaps))
        // A run that played nothing is broken, not clean.
        if (results.none { it.plays.isNotEmpty() }) return 1
        if (!options.strict) return 0
        return if (checkGaps(gaps, options.knownGaps)) 0 else 1
    }

    /** Prints what a strict run found against the known gaps; true when the run passes. */
    private fun checkGaps(
        gaps: Set<String>,
        knownGaps: File?,
    ): Boolean {
        val report = (knownGaps?.let(KnownGapList::read) ?: KnownGapList(emptyMap())).reconcile(gaps)
        println("\n=== strict play probe: ${gaps.size} gap(s), known-gaps ${knownGaps ?: "none"} ===")
        report.malformed.forEach { println("  malformed known-gaps file: $it") }
        report.unlisted.forEach { println("  new gap, add it with its issue or fix it: $it #<issue>") }
        report.stale.forEach { println("  fixed gap, delete its line: $it") }
        println(if (report.failed) "strict: FAILED" else "strict: passed")
        return !report.failed
    }

    /** Logs at WARN: the rows' own findings carry what a run reports, and a game's debug log is large. */
    private fun quietLogs() {
        val context = LoggerFactory.getILoggerFactory() as? LoggerContext ?: return
        context.getLogger(Logger.ROOT_LOGGER_NAME).level = Level.WARN
    }

    private fun usageError(ex: RuntimeException): Int {
        System.err.println("play-probe: ${ex.message}")
        System.err.println(USAGE)
        return 2
    }

    private data class Options(
        val cards: List<String>,
        val states: List<PlayProbeState>,
        val zones: List<ZoneType>,
        val catalog: SimClientCardCatalog,
        val outDir: File,
        val strict: Boolean = false,
        val knownGaps: File? = null,
        val verbose: Boolean = false,
    )

    private fun parse(args: List<String>): Options? {
        var cards = emptyList<String>()
        var states = emptyList<PlayProbeState>()
        var zones = CardPoolOfferDiff.DEFAULT_ZONES
        var catalog = SimClientCardCatalog.Client
        var outDir = File("engine/build/play-probe")
        var strict = false
        var knownGaps: File? = null
        var verbose = false
        var i = 0
        while (i < args.size) {
            val value = { requireNotNull(args.getOrNull(i + 1)) { "missing value for ${args[i]}" } }
            when (args[i]) {
                "--strict" -> {
                    strict = true
                    i += 1
                    continue
                }
                "--verbose" -> {
                    verbose = true
                    i += 1
                    continue
                }
                "--help", "-h" -> {
                    println(USAGE)
                    return null
                }
                "--known-gaps" -> {
                    knownGaps = File(value()).also { require(it.isFile) { "no such known-gaps file: $it" } }
                    strict = true
                }
                "--cards" -> cards = cards + value().split(";").map { it.trim() }.filter { it.isNotEmpty() }
                "--cards-file" -> cards = cards + readLines(File(value()), "cards")
                "--states-file" -> states = states + PlayProbeState.parse(readLines(File(value()), "states"))
                "--zones" -> zones = parseZones(value())
                "--card-catalog" -> catalog = SimClientCardCatalog.parse(value())
                "--out-dir" -> outDir = File(value())
                else -> throw IllegalArgumentException("unknown argument: ${args[i]}")
            }
            i += 2
        }
        require(cards.isNotEmpty() || states.isNotEmpty()) { "no cards given: use --cards, --cards-file or --states-file" }
        return Options(cards.distinct(), states.distinct(), zones, catalog, outDir, strict, knownGaps, verbose)
    }

    private fun readLines(
        file: File,
        what: String,
    ): List<String> {
        require(file.isFile) { "no such $what file: $file" }
        return file.readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
    }

    private fun parseZones(value: String): List<ZoneType> =
        value.split(",").map { name ->
            CardPoolOfferDiff.DEFAULT_ZONES.firstOrNull { it.name.equals(name.trim(), ignoreCase = true) }
                ?: throw IllegalArgumentException(
                    "unsupported zone: $name; use ${CardPoolOfferDiff.DEFAULT_ZONES.joinToString(",") { it.name.lowercase() }}",
                )
        }

    private fun printResult(result: CardPoolPlayProbe.StateResult) {
        val state = result.state
        if (result.plays.isEmpty()) {
            println("[${result.verdict}] ${state.card} | ${state.zoneLabel}${result.error?.let { " $it" }.orEmpty()}")
            return
        }
        result.plays.forEach { play ->
            val verdict = if (play.passed) "Passed" else "Failed"
            println("[$verdict] ${state.card} | ${state.zoneLabel} | ${play.play}")
            play.findings.forEach { println("    ${it.step.prefix}${it.kind} ${it.detail}") }
        }
    }

    /** One line per play, or one line for a state that ran none. */
    private fun resultToJson(result: CardPoolPlayProbe.StateResult): String {
        val state = result.state
        val head = "\"card\":${simJsonString(state.card)},\"zone\":${simJsonString(state.zoneLabel)}"
        if (result.plays.isEmpty()) {
            return "{$head,\"verdict\":${simJsonString(result.verdict.name)}," +
                "\"error\":${result.error?.let { simJsonString(it) } ?: "null"}}\n"
        }
        return result.plays.joinToString("") { play ->
            val findings =
                play.findings.joinToString(",", "[", "]") {
                    "{\"step\":${simJsonString(
                        it.step.name,
                    )},\"kind\":${simJsonString(it.kind.name)},\"detail\":${simJsonString(it.detail)}}"
                }
            "{$head,\"play\":${simJsonString(play.play)},\"verdict\":${simJsonString(if (play.passed) "Passed" else "Failed")}," +
                "\"followSteps\":${play.followSteps.joinToString(",", "[", "]") { simJsonString(it) }}," +
                "\"trail\":${play.trail.joinToString(
                    ",",
                    "[",
                    "]",
                ) { simJsonString(it) }},\"variant\":${play.variant},\"lookups\":${mapToJson(play.lookups.toSortedMap())}," +
                "\"findings\":$findings}\n"
        }
    }

    private fun failuresByKind(results: List<CardPoolPlayProbe.StateResult>): Map<String, Int> =
        results
            .flatMap { it.plays }
            .flatMap { play -> play.findings.map { it.step.prefix + it.kind.name }.distinct() }
            .groupingBy { it }
            .eachCount()
            .toSortedMap()

    private fun summaryJson(
        results: List<CardPoolPlayProbe.StateResult>,
        elapsedMs: Long,
        options: Options,
    ): String {
        val plays = results.flatMap { it.plays }
        return buildString {
            append('{')
            append("\"states\":${results.size},")
            append("\"plays\":${plays.size},")
            append("\"failedPlays\":${plays.count { !it.passed }},")
            append("\"followSteps\":${plays.sumOf { it.followSteps.size }},")
            append("\"catalog\":${simJsonString(options.catalog.name)},")
            append("\"elapsedMs\":$elapsedMs,")
            append(
                "\"stateVerdicts\":${mapToJson(
                    results
                        .groupingBy { it.verdict.name }
                        .eachCount()
                        .toSortedMap(),
                )},",
            )
            append("\"failedPlaysByKind\":${mapToJson(failuresByKind(results))},")
            append("\"abilityLookups\":${lookupsJson(results)}")
            append('}')
        }
    }

    /**
     * Ability identity lookups that were not a clean answer, by ledger key, with
     * the count over all plays and the cards whose plays caused them. Information
     * only: they are not findings.
     */
    private fun lookupsJson(results: List<CardPoolPlayProbe.StateResult>): String {
        val byKey = sortedMapOf<String, Pair<Int, java.util.SortedSet<String>>>()
        for (result in results) {
            for (play in result.plays) {
                for ((key, n) in play.lookups) {
                    val (count, cards) = byKey.getOrPut(key) { 0 to sortedSetOf() }
                    cards += result.state.card
                    byKey[key] = (count + n) to cards
                }
            }
        }
        return byKey.entries.joinToString(",", "{", "}") { (key, value) ->
            "${simJsonString(key)}:{\"count\":${value.first},\"cards\":${value.second.joinToString(",", "[", "]") { simJsonString(it) }}}"
        }
    }

    private fun printSummary(
        results: List<CardPoolPlayProbe.StateResult>,
        elapsedMs: Long,
    ) {
        val plays = results.flatMap { it.plays }
        println("\n=== play probe ===")
        println(
            "states: ${results.size} plays: ${plays.size} failed plays: ${plays.count { !it.passed }} " +
                "follow steps: ${plays.sumOf { it.followSteps.size }} elapsedMs: $elapsedMs",
        )
        results
            .groupingBy { it.verdict }
            .eachCount()
            .toSortedMap()
            .forEach { (verdict, count) -> println("  $verdict = $count state(s)") }
        failuresByKind(results).forEach { (kind, count) -> println("  failed $kind = $count play(s)") }
    }

    private const val NANOS_PER_MILLI = 1_000_000L
    private const val USAGE =
        """Usage: play-probe [options]
  --cards "<a;b>"           Card names, semicolon-separated; one state per card and zone it can occupy.
  --cards-file <path>       One card name per line; # starts a comment.
  --states-file <path>      One state per line: <card>[|<modifier>...] :: <zone> [:: <puzzle key>=<card>;<card>]...
  --zones <hand,...>        Zones for --cards and --cards-file; default hand,battlefield,graveyard,exile,command.
  --card-catalog <client|forge>  Card identities; defaults to the native client catalog.
  --out-dir <path>          Output directory; default engine/build/play-probe.
  --strict                  Fail on any finding.
  --verbose                 Log at the configured level; by default the run logs at WARN.
  --known-gaps <path>       Strict, but accept the findings the file lists; fail on a listed finding that no longer reproduces."""
}
