package leyline.tooling.knowngaps

import java.io.File

/**
 * A checked-in list of gaps a strict gate accepts. One sorted line per gap, the
 * gap key followed by the issue that tracks it: `<key> #<issue>`, where the key's
 * columns are separated by ` | `. Lines that start with `# ` are comments. A gate
 * fails on an observed key the list does not name, on a listed key the run did
 * not observe, and on a malformed list, so the list only shrinks unless a change
 * adds a gap together with its issue.
 */
data class KnownGapList(
    val issueByKey: Map<String, Int>,
    /** Lines that are not a gap with an issue, or that break the sort order. */
    val malformed: List<String> = emptyList(),
) {
    /** Compares [observed] gap keys with the list. */
    fun reconcile(observed: Collection<String>): KnownGapReport {
        val seen = observed.toSortedSet()
        return KnownGapReport(
            unlisted = (seen - issueByKey.keys).toList(),
            stale = (issueByKey.keys - seen).sorted(),
            malformed = malformed,
        )
    }

    /** Both lists read as one; a gap listed in both is malformed. */
    operator fun plus(other: KnownGapList): KnownGapList =
        KnownGapList(
            issueByKey + other.issueByKey,
            malformed + other.malformed + (issueByKey.keys intersect other.issueByKey.keys).sorted().map { "duplicate gap: $it" },
        )

    companion object {
        private val LINE = Regex("""^(.+?)\s+#(\d+)$""")

        fun read(file: File): KnownGapList = parse(file.readLines())

        fun parse(lines: List<String>): KnownGapList {
            val gapLines = lines.map(String::trim).filter { it.isNotEmpty() && !it.startsWith("# ") && it != "#" }
            val malformed = mutableListOf<String>()
            val entries =
                gapLines.mapNotNull { line ->
                    val match = LINE.matchEntire(line)
                    if (match == null) malformed += "no issue link: $line"
                    val issue = match?.groupValues?.get(2)?.toIntOrNull()
                    if (match != null && issue == null) malformed += "issue number out of range: $line"
                    issue?.let { match.groupValues[1] to it }
                }
            val ordered = gapLines.map { line -> LINE.matchEntire(line)?.groupValues?.get(1) ?: line }
            if (ordered != ordered.sorted()) malformed += "gap lines are not sorted"
            entries
                .groupingBy { it.first }
                .eachCount()
                .filterValues { it > 1 }
                .keys
                .forEach { malformed += "duplicate gap: $it" }
            return KnownGapList(entries.toMap(), malformed)
        }

        /** [keys] as list lines with an unknown issue, for copying new gaps into the list. */
        fun draft(keys: Collection<String>): String = keys.toSortedSet().joinToString("") { "$it #?\n" }
    }
}

/**
 * [unlisted] gaps a run observed that the list does not name; [stale] listed gaps the
 * run did not observe, whose lines must be deleted; [malformed] list lines.
 */
data class KnownGapReport(
    val unlisted: List<String>,
    val stale: List<String>,
    val malformed: List<String> = emptyList(),
) {
    val failed: Boolean get() = unlisted.isNotEmpty() || stale.isNotEmpty() || malformed.isNotEmpty()
}
