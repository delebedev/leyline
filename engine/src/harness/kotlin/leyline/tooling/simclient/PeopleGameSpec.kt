package leyline.tooling.simclient

/** [line] as one shell argument. The simclient recipe passes no escapes on, so a line with an apostrophe goes in double quotes. */
internal fun shellQuoted(line: String): String = if ('\'' in line) "\"$line\"" else "'$line'"

/** What one person does at a turn other than play. */
enum class SeatEventKind {
    /** Concedes for good. */
    Leave,

    /** Loses the connection; the seat and its game stay. */
    Drop,

    /** Connects again after a drop. Without this event a dropped seat rejoins once the table waits for it. */
    Rejoin,
}

/**
 * [seat] does [kind] at the first question asked from [turn] on: a question to [seat] itself, or to
 * [whileAsked] when another player should be deciding at that moment.
 */
data class SeatEvent(
    val kind: SeatEventKind,
    val seat: Int,
    val turn: Int,
    val whileAsked: Int? = null,
) {
    override fun toString(): String = "${kind.name.lowercase()}=$seat@$turn${whileAsked?.let { "/$it" }.orEmpty()}"
}

/**
 * One Commander game with several people, written on one line so that a failed game is replayed from
 * its report: `seed=3 people=1,2,4 leave=2@12/1 drop=4@8 decks=commander/ghalta; precon:Party Time [CLB] [2022]`.
 *
 * `people` lists the synthetic people and defaults to every seat; the rest are Forge AI. Decks come
 * last, in seat order, because their names hold spaces and commas. A line without a seed takes the
 * run's `--seeds`.
 */
data class PeopleGameSpec(
    val decks: List<String>,
    val people: List<Int> = decks.indices.map { it + 1 },
    val events: List<SeatEvent> = emptyList(),
    val seed: Long? = null,
) {
    init {
        require(decks.size in 2..4) { "a game needs two to four decks, got ${decks.size}" }
        require(people.size >= 2 && people == people.distinct().sorted()) { "people must name at least two seats in order: $people" }
        require(1 in people) { "seat 1 hosts the match, so it is always a person: $people" }
        require(people.all { it in 1..decks.size }) { "people $people sit outside the ${decks.size} seats" }
        events.forEach { event ->
            require(event.seat in people) { "$event names a seat that is not a person" }
            require(
                event.seat != 1 || event.kind == SeatEventKind.Leave,
            ) { "$event: seat 1 hosts the match and cannot lose its connection" }
            require(event.whileAsked == null || (event.whileAsked in people && event.whileAsked != event.seat)) {
                "$event needs another person to be deciding"
            }
        }
        events.filter { it.kind == SeatEventKind.Rejoin }.forEach { rejoin ->
            require(events.any { it.kind == SeatEventKind.Drop && it.seat == rejoin.seat && it.turn <= rejoin.turn }) {
                "$rejoin has no earlier drop"
            }
        }
    }

    override fun toString(): String =
        (
            listOfNotNull(seed?.let { "seed=$it" }, "people=${people.joinToString(",")}") +
                events.map { it.toString() } +
                "decks=${decks.joinToString("; ")}"
        ).joinToString(" ")

    companion object {
        private val EVENT = Regex("""(\d+)@(\d+)(?:/(\d+))?""")

        fun parse(line: String): PeopleGameSpec {
            require("decks=" in line) { "a game line ends with decks=<deck>; <deck>...: $line" }
            val decks = line.substringAfter("decks=").split(";").map { it.trim() }
            var people: List<Int>? = null
            var seed: Long? = null
            val events = mutableListOf<SeatEvent>()
            for (word in line.substringBefore("decks=").split(" ").filter { it.isNotBlank() }) {
                val key = word.substringBefore('=')
                val value = word.substringAfter('=', "")
                when (key) {
                    "people" -> people = value.split(",").map { it.toInt() }
                    "seed" -> seed = value.toLong()
                    else -> {
                        val kind = SeatEventKind.entries.firstOrNull { it.name.equals(key, ignoreCase = true) }
                        val parts = EVENT.matchEntire(value)?.groupValues
                        require(kind != null && parts != null) { "unknown word '$word' in game line: $line" }
                        events += SeatEvent(kind, parts[1].toInt(), parts[2].toInt(), parts[3].toIntOrNull())
                    }
                }
            }
            return PeopleGameSpec(decks, people ?: decks.indices.map { it + 1 }, events, seed)
        }

        /** Game lines of a file; blank lines and `#` comments are skipped. */
        fun parseLines(lines: List<String>): List<PeopleGameSpec> =
            lines.map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.map(::parse)
    }
}
