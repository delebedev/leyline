package leyline.tooling.offerdiff

import forge.game.zone.ZoneType
import leyline.tooling.simclient.SimClientCardCatalog
import leyline.tooling.simclient.mapToJson
import leyline.tooling.simclient.openSimClientCardRepository
import leyline.tooling.simclient.simJsonString
import java.io.File
import kotlin.system.exitProcess

/**
 * Command-line entry for [CardPoolOfferDiff]: reads card names, runs one state
 * per card and zone, and writes `results.jsonl` (one line per card and zone),
 * `summary.json` (verdicts, gap counts by bucket and API type, coverage) and
 * `gaps.txt` (every gap in the [KnownGaps] line format).
 *
 * `--affordability` replaces the offer diff with [CardPoolOfferDiff.runAffordability], and
 * `--payment-parity` with [CardPoolPaymentParity].
 *
 * `--strict` fails the run on any gap; in the payment-parity mode, on any row where the offered
 * solution is not the payment made. With `--known-gaps`, it fails only on a
 * gap the file does not list, on a listed gap that no longer reproduces, and
 * on a malformed file.
 */
fun main(args: Array<String>) {
    exitProcess(CardPoolOfferDiffTool.run(args.toList()))
}

internal object CardPoolOfferDiffTool {
    fun run(args: List<String>): Int {
        val options =
            try {
                parse(args) ?: return 0
            } catch (ex: IllegalArgumentException) {
                return usageError(ex)
            } catch (ex: IllegalStateException) {
                return usageError(ex)
            }
        val cards = options.cards
        options.outDir.mkdirs()
        val repository = openSimClientCardRepository(options.catalog, System.getenv("LEYLINE_CARD_DB"))
        val pool = CardPoolOfferDiff(repository, options.zones)
        if (options.affordability) return runAffordability(pool, options)
        if (options.paymentParity) return runPaymentParity(pool, options)
        val started = System.nanoTime()
        val resultsFile = File(options.outDir, "results.jsonl")
        resultsFile.writeText("")
        val results =
            pool.runAll(cards) { result ->
                resultsFile.appendText(resultToJson(result) + "\n")
                println("[${result.verdict}] ${result.card} ${result.zone}${result.error?.let { " $it" }.orEmpty()}")
            }
        val elapsedMs = (System.nanoTime() - started) / NANOS_PER_MILLI
        val summary = summaryJson(cards, results, elapsedMs, options)
        File(options.outDir, "summary.json").writeText(summary)
        printSummary(cards, results, elapsedMs)
        val gaps = results.flatMapTo(sortedSetOf()) { KnownGaps.of(it) }
        File(options.outDir, "gaps.txt").writeText(gaps.joinToString("") { "$it #?\n" })
        val witnessesPassed =
            options.witnessGaps?.let { known ->
                val rich = RichOfferChecks(repository).run()
                File(options.outDir, "witness-gaps.txt").writeText(rich.joinToString("") { "$it #?\n" })
                checkGaps(rich, known)
            } ?: true
        // A run that compared nothing is broken, not clean.
        if (results.isEmpty() || results.all { it.verdict == CardPoolOfferDiff.Verdict.Error }) return 1
        if (!options.strict) return 0
        val poolPassed = checkGaps(gaps, options.knownGaps)
        return if (poolPassed && witnessesPassed) 0 else 1
    }

    /**
     * The affordability mode: one `results.jsonl` line per card and zone, `summary.json`, and
     * `gaps.txt` with every disagreement in the known-gaps line format.
     */
    private fun runAffordability(
        pool: CardPoolOfferDiff,
        options: Options,
    ): Int {
        val started = System.nanoTime()
        val resultsFile = File(options.outDir, "results.jsonl")
        resultsFile.writeText("")
        val results =
            pool.runAffordability(options.cards) { result ->
                resultsFile.appendText(affordabilityToJson(result) + "\n")
                val outcome =
                    when {
                        result.notPlaceable -> "NotPlaceable"
                        result.error != null -> "Error ${result.error}"
                        result.disagreements.isEmpty() -> "Agrees (${result.plays} plays)"
                        else -> result.disagreements.joinToString("; ") { "${it.direction} ${it.play}" }
                    }
                println("[affordability] ${result.card} ${result.zone} $outcome")
            }
        val elapsedMs = (System.nanoTime() - started) / NANOS_PER_MILLI
        val gaps = results.flatMapTo(sortedSetOf()) { KnownGaps.of(it) }
        val compared = results.filter { it.error == null && !it.notPlaceable }
        File(options.outDir, "summary.json").writeText(
            "{\"cards\":${options.cards.size},\"states\":${results.size},\"comparedStates\":${compared.size}," +
                "\"plays\":${compared.sumOf { it.plays }},\"bases\":${CardPoolOfferDiff.MANA_BASES.size}," +
                "\"gaps\":${gaps.size},\"elapsedMs\":$elapsedMs}",
        )
        File(options.outDir, "gaps.txt").writeText(gaps.joinToString("") { "$it #?\n" })
        println("\n=== affordability card pool ===")
        println(
            "cards: ${options.cards.size} states: ${results.size} compared: ${compared.size} " +
                "plays: ${compared.sumOf { it.plays }} gaps: ${gaps.size} elapsedMs: $elapsedMs",
        )
        // A run that compared nothing is broken, not clean.
        if (compared.isEmpty()) return 1
        if (!options.strict) return 0
        return if (checkGaps(gaps, options.knownGaps)) 0 else 1
    }

    /**
     * The payment-parity mode: one `results.jsonl` line per card and zone, `summary.json` with the
     * rows per verdict, and `gaps.txt` with every row that is not an agreement in the known-gaps line format.
     */
    private fun runPaymentParity(
        pool: CardPoolOfferDiff,
        options: Options,
    ): Int {
        val started = System.nanoTime()
        val resultsFile = File(options.outDir, "results.jsonl")
        resultsFile.writeText("")
        val results =
            CardPoolPaymentParity(pool).run(options.cards) { result ->
                resultsFile.appendText(paymentParityToJson(result) + "\n")
                val outcome =
                    when {
                        result.notPlaceable -> "NotPlaceable"
                        result.error != null -> "Error ${result.error}"
                        else ->
                            result.rows
                                .groupingBy { it.verdict }
                                .eachCount()
                                .entries
                                .joinToString(" ") { "${it.key}=${it.value}" }
                    }
                println("[payment-parity] ${result.card} ${result.zone} $outcome")
            }
        val elapsedMs = (System.nanoTime() - started) / NANOS_PER_MILLI
        val gaps = results.flatMapTo(sortedSetOf()) { KnownGaps.of(it) }
        val rows = results.flatMap { it.rows }
        val payable = rows.filter { it.verdict != CardPoolPaymentParity.Verdict.NeitherPays }
        val verdicts =
            CardPoolPaymentParity.Verdict.entries.associate { verdict -> verdict.name to rows.count { it.verdict == verdict } }
        val dead = rows.count { it.dead.isNotEmpty() }
        val errored = results.count { it.error != null }
        File(options.outDir, "summary.json").writeText(
            "{\"cards\":${options.cards.size},\"states\":${results.size},\"erroredStates\":$errored," +
                "\"rows\":${rows.size},\"payableRows\":${payable.size},\"verdicts\":${mapToJson(verdicts)}," +
                "\"deadSourceRows\":$dead,\"gaps\":${gaps.size},\"elapsedMs\":$elapsedMs}",
        )
        File(options.outDir, "gaps.txt").writeText(gaps.joinToString("") { "$it #?\n" })
        println("\n=== payment parity card pool ===")
        println("cards: ${options.cards.size} states: ${results.size} errored: $errored rows: ${rows.size} payable: ${payable.size}")
        verdicts.forEach { (verdict, count) -> println("  $verdict = $count") }
        println("  rows tapping a source that added no mana = $dead")
        println("gaps: ${gaps.size} elapsedMs: $elapsedMs")
        if (payable.isEmpty()) return 1
        if (!options.strict) return 0
        return if (checkGaps(results.flatMapTo(sortedSetOf()) { KnownGaps.of(it, breaksOnly = true) }, options.knownGaps)) 0 else 1
    }

    private fun paymentParityToJson(result: CardPoolPaymentParity.Result): String =
        buildString {
            fun names(values: List<String>) = values.joinToString(",", "[", "]") { simJsonString(it) }
            append('{')
            append("\"card\":${simJsonString(result.card)},")
            append("\"zone\":${simJsonString(result.zone.name)},")
            append(
                result.rows.joinToString(",", "\"rows\":[", "],") {
                    "{\"base\":${simJsonString(it.base)},\"play\":${simJsonString(it.play)}," +
                        "\"affordability\":${simJsonString(it.affordability.name)},\"verdict\":${simJsonString(it.verdict.name)}," +
                        "\"offered\":${names(it.offered)},\"tapped\":${names(it.tapped)},\"dead\":${names(it.dead)}}"
                },
            )
            append("\"notPlaceable\":${result.notPlaceable},")
            append("\"error\":${result.error?.let { simJsonString(it) } ?: "null"}")
            append('}')
        }

    private fun affordabilityToJson(result: CardPoolOfferDiff.AffordabilityResult): String =
        buildString {
            append('{')
            append("\"card\":${simJsonString(result.card)},")
            append("\"zone\":${simJsonString(result.zone.name)},")
            append("\"plays\":${result.plays},")
            append(
                result.disagreements.joinToString(",", "\"disagreements\":[", "],") {
                    "{\"direction\":${simJsonString(it.direction.name)},\"play\":${simJsonString(it.play)}," +
                        "\"bases\":${it.bases.joinToString(",", "[", "]") { base -> simJsonString(base) }}}"
                },
            )
            append("\"notPlaceable\":${result.notPlaceable},")
            append("\"error\":${result.error?.let { simJsonString(it) } ?: "null"}")
            append('}')
        }

    /** Prints what a strict run found against the known gaps; true when the run passes. */
    private fun checkGaps(
        gaps: Set<String>,
        knownGaps: File?,
    ): Boolean {
        val comparison = KnownGaps.compare(gaps, knownGaps?.readLines().orEmpty())
        println("\n=== strict card pool: ${gaps.size} gap(s), known-gaps ${knownGaps ?: "none"} ===")
        comparison.malformed.forEach { println("  malformed known-gaps file: $it") }
        comparison.unlisted.forEach { println("  new gap, add it with its issue or fix it: $it #<issue>") }
        comparison.stale.forEach { println("  fixed gap, delete its line: ${it.key} #${it.issue}") }
        println(if (comparison.passed) "strict: passed" else "strict: FAILED")
        return comparison.passed
    }

    private fun usageError(ex: RuntimeException): Int {
        System.err.println("offer-diff-pool: ${ex.message}")
        System.err.println(USAGE)
        return 2
    }

    private data class Options(
        val cards: List<String>,
        val zones: List<ZoneType>,
        val catalog: SimClientCardCatalog,
        val outDir: File,
        val strict: Boolean = false,
        val knownGaps: File? = null,
        val affordability: Boolean = false,
        val paymentParity: Boolean = false,
        val witnessGaps: File? = null,
    )

    private fun parse(args: List<String>): Options? {
        var cards = emptyList<String>()
        var zones = CardPoolOfferDiff.DEFAULT_ZONES
        var catalog = SimClientCardCatalog.Client
        var outDir: File? = null
        var strict = false
        var affordability = false
        var paymentParity = false
        var knownGaps: File? = null
        var witnessGaps: File? = null
        var i = 0
        while (i < args.size) {
            val value = { requireNotNull(args.getOrNull(i + 1)) { "missing value for ${args[i]}" } }
            when (args[i]) {
                "--strict" -> {
                    strict = true
                    i += 1
                    continue
                }
                "--affordability" -> {
                    affordability = true
                    i += 1
                    continue
                }
                "--payment-parity" -> {
                    paymentParity = true
                    i += 1
                    continue
                }
                "--known-gaps" -> {
                    knownGaps = File(value()).also { require(it.isFile) { "no such known-gaps file: $it" } }
                    strict = true
                }
                "--witness-gaps" -> {
                    witnessGaps = File(value()).also { require(it.isFile) { "no such witness-gaps file: $it" } }
                    strict = true
                }
                "--cards" -> cards = cards + value().split(";").map { it.trim() }.filter { it.isNotEmpty() }
                "--cards-file" ->
                    cards = cards + readCardsFile(File(value()))
                "--zones" -> zones = parseZones(value())
                "--card-catalog" -> catalog = SimClientCardCatalog.parse(value())
                "--out-dir" -> outDir = File(value())
                "--help", "-h" -> {
                    println(USAGE)
                    return null
                }
                else -> throw IllegalArgumentException("unknown argument: ${args[i]}")
            }
            i += 2
        }
        require(cards.isNotEmpty()) { "no cards given: use --cards or --cards-file" }
        require(!(affordability && paymentParity)) { "--affordability and --payment-parity are separate runs" }
        require(witnessGaps == null || !(affordability || paymentParity)) { "--witness-gaps only applies to offer diff" }
        val out =
            outDir ?: File(
                when {
                    affordability -> "engine/build/affordability-pool"
                    paymentParity -> "engine/build/payment-parity"
                    else -> "engine/build/offer-diff-pool"
                },
            )
        return Options(cards.distinct(), zones, catalog, out, strict, knownGaps, affordability, paymentParity, witnessGaps)
    }

    private fun readCardsFile(file: File): List<String> {
        require(file.isFile) { "no such cards file: $file" }
        return file.readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
    }

    private fun parseZones(value: String): List<ZoneType> =
        value.split(",").map { name ->
            CardPoolOfferDiff.DEFAULT_ZONES.firstOrNull { it.name.equals(name.trim(), ignoreCase = true) }
                ?: throw IllegalArgumentException(
                    "unsupported zone: $name; use ${CardPoolOfferDiff.DEFAULT_ZONES.joinToString(",") { it.name.lowercase() }}",
                )
        }

    private fun resultToJson(result: CardPoolOfferDiff.ZoneResult): String =
        buildString {
            append('{')
            append("\"card\":${simJsonString(result.card)},")
            append("\"zone\":${simJsonString(result.zone.name)},")
            append("\"verdict\":${simJsonString(result.verdict.name)},")
            append("\"extraPlays\":${result.extraPlays.joinToString(",", "[", "]") { simJsonString(it) }},")
            append(
                result.findings.joinToString(",", "\"findings\":[", "],") { finding ->
                    val key = finding.key
                    "{\"bucket\":${simJsonString(key.bucket.name)},\"rule\":${key.rule?.let { simJsonString(it.name) } ?: "null"}," +
                        "\"apiType\":${simJsonString(key.apiType)},\"ability\":${simJsonString(key.ability)}" +
                        finding.hint?.let { ",\"hint\":${simJsonString(it)}" }.orEmpty() + "}"
                },
            )
            append("\"baselineFindings\":${result.baselineFindings.size},")
            append("\"failures\":${mapToJson(result.failures)},")
            append("\"error\":${result.error?.let { simJsonString(it) } ?: "null"}")
            append('}')
        }

    private fun cardVerdicts(results: List<CardPoolOfferDiff.ZoneResult>): Map<String, CardPoolOfferDiff.Verdict> =
        results.groupBy { it.card }.mapValues { (_, zones) ->
            // An errored zone does not hide what the card's other zones found.
            zones.map { it.verdict }.filter { it != CardPoolOfferDiff.Verdict.Error }.minOrNull()
                ?: CardPoolOfferDiff.Verdict.Error
        }

    /** Unnamed differences on the cards under test, by bucket and Forge API type. */
    private fun gapsByBucketAndApi(results: List<CardPoolOfferDiff.ZoneResult>): Map<String, Int> =
        results
            .flatMap { result ->
                result.findings.filter { it.key.rule == null }.map {
                    "${it.key.bucket.name}/${it.key.apiType}" to
                        result.card
                }
            }.distinct()
            .groupingBy { it.first }
            .eachCount()
            .toSortedMap()

    private fun summaryJson(
        cards: List<String>,
        results: List<CardPoolOfferDiff.ZoneResult>,
        elapsedMs: Long,
        options: Options,
    ): String {
        val verdicts = cardVerdicts(results)
        val covered = results.filter { it.extraPlays.isNotEmpty() }.map { it.card }.toSet()
        return buildString {
            append('{')
            append("\"cards\":${cards.size},")
            append("\"states\":${results.size},")
            append("\"erroredStates\":${results.count { it.verdict == CardPoolOfferDiff.Verdict.Error }},")
            append("\"zones\":${options.zones.joinToString(",", "[", "]") { simJsonString(it.name) }},")
            append("\"catalog\":${simJsonString(options.catalog.name)},")
            append("\"elapsedMs\":$elapsedMs,")
            append("\"coveredCards\":${covered.size},")
            append(
                "\"verdicts\":${mapToJson(
                    verdicts.values
                        .groupingBy { it.name }
                        .eachCount()
                        .toSortedMap(),
                )},",
            )
            append("\"cardsWithUnnamedGapByBucketAndApi\":${mapToJson(gapsByBucketAndApi(results))},")
            append("\"baselineStatesWithFindings\":${results.count { it.baselineFindings.isNotEmpty() }},")
            append(
                "\"cardVerdicts\":{${verdicts.entries.joinToString(
                    ",",
                ) { (card, v) -> "${simJsonString(card)}:${simJsonString(v.name)}" }}}",
            )
            append('}')
        }
    }

    private fun printSummary(
        cards: List<String>,
        results: List<CardPoolOfferDiff.ZoneResult>,
        elapsedMs: Long,
    ) {
        val verdicts = cardVerdicts(results)
        println("\n=== offer diff card pool ===")
        println(
            "cards: ${cards.size} states: ${results.size} " +
                "errored states: ${results.count { it.verdict == CardPoolOfferDiff.Verdict.Error }} elapsedMs: $elapsedMs",
        )
        println(
            "covered cards (a play beyond the base cast): ${results.filter { it.extraPlays.isNotEmpty() }.map { it.card }.toSet().size}",
        )
        verdicts.values
            .groupingBy { it }
            .eachCount()
            .toSortedMap()
            .forEach { (verdict, count) -> println("  $verdict = $count") }
        gapsByBucketAndApi(results).forEach { (key, count) -> println("  gap $key = $count card(s)") }
    }

    private const val NANOS_PER_MILLI = 1_000_000L
    private const val USAGE =
        """Usage: offer-diff-pool [options]
  --cards "<a;b>"           Card names, semicolon-separated.
  --cards-file <path>       One card name per line; # starts a comment.
  --zones <hand,...>        Zones to place each card in; default hand,battlefield,graveyard,exile,command.
  --card-catalog <client|forge>  Card identities; defaults to the native client catalog.
  --out-dir <path>          Output directory; default engine/build/offer-diff-pool, engine/build/affordability-pool
                            or engine/build/payment-parity.
  --affordability           Instead of the offer diff, compare the mana payment estimate with the automatic payment
                            for each of the card's plays on several mana bases, and report every disagreement.
  --payment-parity          Instead of the offer diff, compare each offered play's auto-tap solution with the sources
                            the automatic payment taps on the same state, on several mana bases.
  --strict                  Fail on any gap: an unnamed difference, a failed comparison or an errored state.
  --known-gaps <path>       Strict, but accept the gaps the file lists; fail on a listed gap that no longer reproduces.
  --witness-gaps <path>     Also compare a bounded panel of interacting boards against its own known-gaps file."""
}
