package leyline.tooling.offerdiff

import leyline.bridge.OfferDiffDiagnostics

/**
 * The checked-in list of offer gaps a strict card-pool run accepts.
 *
 * One line per gap, sorted, each ending in the issue that tracks it:
 * `<card> | <zone> | <bucket> | <api type> | <ability> #<issue>`, or in the
 * affordability and payment-parity modes the line [of] their result gives. A gap the contract
 * allows, such as a payment-parity row for a player-chosen reduction, ends in `#contract`. Lines that
 * start with `# ` are comments. A strict run fails on a gap the list does not
 * name and on a listed gap that no longer reproduces, so the list only shrinks
 * unless a change adds a gap together with its issue.
 */
internal object KnownGaps {
    data class Entry(
        val key: String,
        /** An issue number, or `contract`. */
        val issue: String,
    )

    data class Comparison(
        /** Gaps the run found that the list does not name. */
        val unlisted: List<String>,
        /** Listed gaps the run no longer finds. */
        val stale: List<Entry>,
        /** Lines that are not a gap with an issue, or that break the sort order. */
        val malformed: List<String>,
    ) {
        val passed: Boolean get() = unlisted.isEmpty() && stale.isEmpty() && malformed.isEmpty()
    }

    private val LINE = Regex("""^(.+?)\s+#(\d+|contract)$""")

    fun parse(lines: List<String>): Pair<List<Entry>, List<String>> {
        val entries = mutableListOf<Entry>()
        val malformed = mutableListOf<String>()
        val gapLines = lines.filter { it.isNotBlank() && !it.startsWith("# ") && it != "#" }
        for (line in gapLines) {
            val match = LINE.matchEntire(line.trim())
            if (match == null) {
                malformed += "no issue link: $line"
                continue
            }
            entries += Entry(normalize(match.groupValues[1]), match.groupValues[2])
        }
        val ordered = gapLines.map { line -> normalize(LINE.matchEntire(line.trim())?.groupValues?.get(1) ?: line) }
        if (ordered != ordered.sorted()) malformed += "gap lines are not sorted"
        entries
            .map { it.key }
            .groupingBy { it }
            .eachCount()
            .filterValues { it > 1 }
            .keys
            .forEach { malformed += "duplicate gap: $it" }
        return entries to malformed
    }

    fun compare(
        found: Set<String>,
        lines: List<String>,
    ): Comparison {
        val (entries, malformed) = parse(lines)
        val listed = entries.mapTo(mutableSetOf()) { it.key }
        return Comparison(
            unlisted = found.map(::normalize).filterNot { it in listed }.sorted(),
            stale = entries.filterNot { it.key in found.mapTo(mutableSetOf(), ::normalize) },
            malformed = malformed,
        )
    }

    /** Every gap of one card-and-zone state: unnamed differences, failed comparisons, and a state that threw. */
    fun of(result: CardPoolOfferDiff.ZoneResult): Set<String> {
        if (result.notPlaceable) return emptySet()
        val findings =
            (result.findings + result.baselineFindings)
                .filter { it.key.rule == null }
                .map { offer(it.key) }
        val failures = result.failures.keys.map { key(result.card, result.zone.name, "Failure", it, "") }
        val error = result.error?.let { key(result.card, result.zone.name, "Error", it.substringBefore(':'), "") }
        return (findings + failures + listOfNotNull(error)).toSet()
    }

    fun offer(finding: OfferDiffDiagnostics.Key): String =
        key(finding.card, finding.zone, finding.bucket.name, finding.apiType, finding.ability)

    /**
     * Every disagreement of one card-and-zone state in the affordability mode, as
     * `<card> | <zone> | <direction> | <play> | <bases>`, and a state that threw.
     */
    fun of(result: CardPoolOfferDiff.AffordabilityResult): Set<String> {
        if (result.notPlaceable) return emptySet()
        val disagreements =
            result.disagreements.map { key(result.card, result.zone.name, it.direction.name, it.play, it.bases.joinToString(", ")) }
        val error = result.error?.let { key(result.card, result.zone.name, "Error", it.substringBefore(':'), "") }
        return (disagreements + listOfNotNull(error)).toSet()
    }

    /**
     * Every payment-parity row of one card-and-zone state that is not an agreement, as
     * `<card> | <zone> | <verdict> | <play> | <bases>`; a payment that tapped a source which added no
     * mana as `<card> | <zone> | DeadSource | <play> | <bases>`; and a state that threw. With
     * [breaksOnly], only the rows whose verdict [breaks parity][CardPoolPaymentParity.Verdict.breaksParity],
     * and a state that threw.
     */
    fun of(
        result: CardPoolPaymentParity.Result,
        breaksOnly: Boolean = false,
    ): Set<String> {
        if (result.notPlaceable) return emptySet()
        val quiet = setOf(CardPoolPaymentParity.Verdict.Agree, CardPoolPaymentParity.Verdict.NeitherPays)
        val labelled =
            if (breaksOnly) {
                result.rows.filter { it.verdict.breaksParity }.map { it.verdict.name to it }
            } else {
                result.rows.filter { it.verdict !in quiet }.map { it.verdict.name to it } +
                    result.rows.filter { it.dead.isNotEmpty() }.map { "DeadSource" to it }
            }
        val rows =
            labelled
                .groupBy({ (label, row) -> label to row.play }, { (_, row) -> row.base })
                .map { (key, bases) -> key(result.card, result.zone.name, key.first, key.second, bases.distinct().joinToString(", ")) }
        val error = result.error?.let { key(result.card, result.zone.name, "Error", it.substringBefore(':'), "") }
        return (rows + listOfNotNull(error)).toSet()
    }

    private fun key(vararg fields: String): String = fields.map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" | ")

    /** A gap key with each field trimmed, so a field ending in whitespace still matches its listed line. */
    private fun normalize(key: String): String = key.split("|").joinToString(" | ") { it.trim() }
}
