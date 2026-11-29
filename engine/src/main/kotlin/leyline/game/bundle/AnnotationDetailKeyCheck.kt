package leyline.game.bundle

import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage

/**
 * Fails an emitted annotation that carries a detail key its protocol page does not list.
 *
 * The pages under `docs/protocol/annotations/` are read from the classpath, where the harness
 * build places them; without them the check has no pages and reports nothing. An annotation is
 * checked against the union of the Fields tables of its types that have a page; one whose types
 * have no page is not checked. A pair on [knownGaps] is accepted and recorded in [knownSeen].
 */
internal class AnnotationDetailKeyCheck(
    private val fields: Map<AnnotationType, AnnotationFields> = AnnotationFields.pages,
    private val knownGaps: Set<Pair<String, String>> = KnownAnnotationDetailKeys.entries,
) {
    /** Known-gap keys, in the list's line format, that the checked stream emitted. */
    val knownSeen = sortedSetOf<String>()

    fun check(
        gsm: GameStateMessage,
        report: (String) -> Unit,
    ) {
        (gsm.annotationsList + gsm.persistentAnnotationsList).forEach { check(it, report) }
    }

    private fun check(
        annotation: AnnotationInfo,
        report: (String) -> Unit,
    ) {
        val paged = annotation.typeList.mapNotNull { type -> fields[type]?.let { type to it } }
        if (paged.isEmpty() || paged.any { it.second.openKeys }) return
        for (detail in annotation.detailsList) {
            val key = detail.key
            if (paged.any { (_, table) -> table.allows(key) }) continue
            val known = paged.map { pageName(it.first) }.filter { (it to key) in knownGaps }
            if (known.isNotEmpty()) {
                known.forEach { knownSeen += KnownAnnotationDetailKeys.line(it, key) }
                continue
            }
            report(
                "annotation ${annotation.id} ${paged.joinToString("+") { pageName(it.first) }} carries detail key '$key' " +
                    "that its protocol page Fields table does not list",
            )
        }
    }

    companion object {
        private val SUFFIX = Regex("_[0-9a-f]{4}$")

        /** Page file name, without `.md`, for [type]. */
        fun pageName(type: AnnotationType): String = type.name.replace(SUFFIX, "")
    }
}

/**
 * The detail keys one annotation page's Fields table, the first table under `## Fields`, lists. A row names its keys in backticks,
 * says `details` for none, `<instanceId>` for keys named by an instance ID, or `other keys`
 * for keys whose names are open.
 */
internal data class AnnotationFields(
    val keys: Set<String>,
    val instanceIdKeys: Boolean = false,
    val openKeys: Boolean = false,
) {
    fun allows(key: String): Boolean = key in keys || instanceIdKeys && key.isNotEmpty() && key.all(Char::isDigit)

    companion object {
        private val NAME = Regex("`([^`]+)`")
        private val ID_FIELDS = setOf("affectorId", "affectedIds")

        /**
         * The Fields table of [markdown], or null when the page has none.
         * Throws when a row's field cell is not one of the forms [AnnotationFields] reads.
         */
        fun parse(
            page: String,
            markdown: String,
        ): AnnotationFields? {
            val section =
                markdown
                    .lineSequence()
                    .dropWhile { it.trim() != "## Fields" }
                    .drop(1)
                    .takeWhile { !it.startsWith("#") }
                    .dropWhile { it.isBlank() }
                    .takeWhile { it.startsWith("|") }
                    .toList()
            if (section.isEmpty()) return null
            require(section.size >= 2 && section[1].replace(Regex("[|\\-: ]"), "").isEmpty()) {
                "$page: Fields table has no header separator"
            }
            var keys = emptySet<String>()
            var instanceIdKeys = false
            var openKeys = false
            for (row in section.drop(2)) {
                val cell =
                    row
                        .split('|')
                        .getOrNull(1)
                        ?.trim()
                        .orEmpty()
                when {
                    cell == "details" -> Unit
                    cell == "other keys" -> openKeys = true
                    cell.startsWith("`<instanceId>`") -> instanceIdKeys = true
                    else -> {
                        val names = NAME.findAll(cell).map { it.groupValues[1] }.toList()
                        require(names.isNotEmpty() && cell.replace(NAME, "").replace(",", "").isBlank()) {
                            "$page: unreadable Fields row: $row"
                        }
                        keys = keys + names
                    }
                }
            }
            return AnnotationFields(keys - ID_FIELDS, instanceIdKeys, openKeys)
        }

        /** Every annotation page on the classpath, by annotation type. */
        val pages: Map<AnnotationType, AnnotationFields> by lazy {
            AnnotationType.entries
                .filter { it != AnnotationType.UNRECOGNIZED }
                .mapNotNull { type ->
                    val name = AnnotationDetailKeyCheck.pageName(type)
                    val text =
                        AnnotationFields::class.java
                            .getResource("/protocol/annotations/$name.md")
                            ?.readText() ?: return@mapNotNull null
                    parse("$name.md", text)?.let { type to it }
                }.toMap()
        }
    }
}

/**
 * The shrink-only list of annotation detail keys emitted without a page row, each with its issue:
 * `AnnotationDetailKey | <page> | <key> #<issue>`. The simclient gate reads the same file as a
 * known-gaps list, so every listed pair needs a gate puzzle row that reaches it, and a pair the
 * gate no longer reaches fails it as stale.
 */
internal object KnownAnnotationDetailKeys {
    private const val KIND = "AnnotationDetailKey"
    private val LINE = Regex("""^$KIND \| (\S+) \| (\S+) #\d+$""")

    fun line(
        page: String,
        key: String,
    ): String = "$KIND | $page | $key"

    fun parse(lines: List<String>): Set<Pair<String, String>> =
        lines
            .mapNotNull { LINE.matchEntire(it.trim()) }
            .mapTo(mutableSetOf()) { it.groupValues[1] to it.groupValues[2] }

    val entries: Set<Pair<String, String>> by lazy {
        KnownAnnotationDetailKeys::class.java
            .getResource("/protocol/known-annotation-detail-keys.txt")
            ?.readText()
            ?.lines()
            ?.let(::parse)
            .orEmpty()
    }
}
