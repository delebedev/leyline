package leyline.tooling.simclient

import leyline.tooling.knowngaps.KnownGapReport
import java.io.File

private const val DEFAULT_DECKS = "forest-only,bears,mono-g-curve,mono-r-burn"
private const val DEFAULT_SEEDS = "7,13,42,99,314"
private const val PEOPLE_MAX_TURNS = 200
private const val PEOPLE_TIMEOUT_SECONDS = 600L
private const val DEFAULT_QUARANTINE_FILE = "data/simclient/quarantine.txt"

data class SimClientConfig(
    val deckSpec: String = DEFAULT_DECKS,
    val opponentDeck: String? = null,
    val seedSpec: String = DEFAULT_SEEDS,
    val puzzleSpec: String? = null,
    /** Puzzle rows run after the deck rows, so a deck matrix can also reach a fixed game state. */
    val extraPuzzleSpec: String? = null,
    val policy: SimClientPolicyMode = SimClientPolicyMode.Greedy,
    val cardCatalog: SimClientCardCatalog = SimClientCardCatalog.Client,
    /** Match variant of deck rows, such as `commander`; null plays an ordinary constructed game. */
    val variant: String? = null,
    /** Commander tables of three or four decks in seat order, each list one table; seat 1 is the synthetic player. */
    val tables: List<List<String>> = emptyList(),
    /** Commander games with several synthetic people; they replace the deck matrix. */
    val peopleGames: List<PeopleGameSpec> = emptyList(),
    val maxTurns: Int = 25,
    val gameTimeoutSeconds: Long = 120,
    val outDir: File = File("engine/build/simclient"),
    val continueOnException: Boolean = true,
    val strict: Boolean = false,
    val resume: Boolean = false,
    val shardIndex: Int? = null,
    val shardCount: Int? = null,
    val ingestScry: Boolean = false,
    val summaryJson: File? = null,
    val excludeCards: String = "",
    val excludeCardsFile: File? = defaultQuarantineFile(),
    val excludePolicy: SimClientExcludePolicy = SimClientExcludePolicy.ReplaceBasic,
    val verbose: Boolean = false,
    /** Compare every published priority window with Forge's ability enumeration. */
    val offerDiff: Boolean = true,
    /**
     * Strict findings the run accepts, read as one list. The run then fails on a finding no list
     * names and, over a whole matrix, on a listed finding the run did not observe.
     */
    val knownGapsFiles: List<File> = emptyList(),
) {
    init {
        require(variant == null || variant in setOf("commander", "brawl")) { "unknown --variant: $variant" }
        require(tables.all { it.size in 3..4 }) { "--tables needs three or four decks per table" }
        require(maxTurns > 0) { "--max-turns must be > 0" }
        require(gameTimeoutSeconds > 0) { "--game-timeout-seconds must be > 0" }
    }

    /** People play whole games, so these start from longer limits than a deck row; later options still win. */
    private fun withPeopleGames(games: List<PeopleGameSpec>) =
        copy(
            peopleGames = peopleGames + games,
            maxTurns = maxOf(maxTurns, PEOPLE_MAX_TURNS),
            gameTimeoutSeconds = maxOf(gameTimeoutSeconds, PEOPLE_TIMEOUT_SECONDS),
        )

    fun validate() {
        if (shardIndex != null || shardCount != null) {
            require(shardIndex != null && shardCount != null) { "--shard-index and --shard-count must be set together" }
            require(shardCount > 0) { "--shard-count must be > 0" }
            require(shardIndex in 0 until shardCount) { "--shard-index must be in [0, shard-count)" }
        }
    }

    companion object {
        @Suppress("CyclomaticComplexMethod")
        fun parse(
            args: List<String>,
            env: Map<String, String>,
        ): SimClientConfig? {
            fun envOrDefault(name: String): String? = env[name]?.takeIf { it.isNotBlank() }
            var config =
                SimClientConfig(
                    deckSpec = envOrDefault("SIMCLIENT_DECKS") ?: DEFAULT_DECKS,
                    opponentDeck = envOrDefault("SIMCLIENT_OPPONENT_DECK"),
                    seedSpec = envOrDefault("SIMCLIENT_SEEDS") ?: DEFAULT_SEEDS,
                    puzzleSpec = envOrDefault("SIMCLIENT_PUZZLE"),
                    policy = SimClientPolicyMode.parse(envOrDefault("SIMCLIENT_POLICY") ?: "greedy"),
                    cardCatalog = SimClientCardCatalog.parse(envOrDefault("SIMCLIENT_CARD_CATALOG") ?: "client"),
                    maxTurns = (envOrDefault("SIMCLIENT_MAX_TURNS") ?: "25").toInt().coerceAtLeast(1),
                    gameTimeoutSeconds = (envOrDefault("SIMCLIENT_GAME_TIMEOUT_SECONDS") ?: "120").toLong().coerceAtLeast(1),
                    continueOnException = envOrDefault("SIMCLIENT_CONTINUE_ON_EXCEPTION")?.equals("true", ignoreCase = true) ?: true,
                    excludeCards = envOrDefault("SIMCLIENT_EXCLUDE_CARDS").orEmpty(),
                    excludeCardsFile = envOrDefault("SIMCLIENT_EXCLUDE_CARDS_FILE")?.let(::File) ?: defaultQuarantineFile(),
                    excludePolicy = SimClientExcludePolicy.parse(envOrDefault("SIMCLIENT_EXCLUDE_POLICY") ?: "replace-basic"),
                    verbose = envOrDefault("SIMCLIENT_VERBOSE")?.equals("true", ignoreCase = true) ?: false,
                )
            var i = 0
            while (i < args.size) {
                val arg = args[i]

                fun value(allowSpaces: Boolean = false): String {
                    require(i + 1 < args.size) { "$arg requires a value" }
                    i += 1
                    if (!allowSpaces) return args[i]
                    val values = mutableListOf(args[i])
                    while (i + 1 < args.size && !args[i + 1].startsWith("--")) {
                        i += 1
                        values += args[i]
                    }
                    return values.joinToString(" ")
                }

                config =
                    when (arg) {
                        "--decks" -> config.copy(deckSpec = value(allowSpaces = true), puzzleSpec = null)
                        "--opponent-deck" -> config.copy(opponentDeck = value(allowSpaces = true))
                        "--seeds" -> config.copy(seedSpec = value())
                        "--puzzles" -> config.copy(puzzleSpec = value(allowSpaces = true))
                        "--also-puzzles" -> config.copy(extraPuzzleSpec = value(allowSpaces = true))
                        "--policy" -> config.copy(policy = SimClientPolicyMode.parse(value()))
                        "--card-catalog" -> config.copy(cardCatalog = SimClientCardCatalog.parse(value()))
                        "--tables" ->
                            config.copy(
                                tables = value(allowSpaces = true).split(";").map { table -> table.split(",").map { it.trim() } },
                                variant = "commander",
                                puzzleSpec = null,
                            )
                        "--people-game" -> config.withPeopleGames(listOf(PeopleGameSpec.parse(value(allowSpaces = true))))
                        "--people-games" -> config.withPeopleGames(PeopleGameSpec.parseLines(File(value()).readLines()))
                        "--variant" -> config.copy(variant = value())
                        "--max-turns" -> config.copy(maxTurns = value().toInt())
                        "--game-timeout-seconds" -> config.copy(gameTimeoutSeconds = value().toLong())
                        "--out-dir" -> config.copy(outDir = File(value()))
                        "--continue-on-exception" -> config.copy(continueOnException = true)
                        "--fail-on-exception" -> config.copy(continueOnException = false)
                        "--strict" -> config.copy(strict = true)
                        "--resume" -> config.copy(resume = true)
                        "--shard-index" -> config.copy(shardIndex = value().toInt())
                        "--shard-count" -> config.copy(shardCount = value().toInt())
                        "--ingest-scry" -> config.copy(ingestScry = true)
                        "--summary-json" -> config.copy(summaryJson = File(value()))
                        "--exclude-cards" -> config.copy(excludeCards = value(allowSpaces = true))
                        "--exclude-cards-file" -> config.copy(excludeCardsFile = File(value()))
                        "--no-exclude-cards-file" -> config.copy(excludeCardsFile = null)
                        "--exclude-policy" -> config.copy(excludePolicy = SimClientExcludePolicy.parse(value()))
                        "--verbose" -> config.copy(verbose = true)
                        "--no-offer-diff" -> config.copy(offerDiff = false)
                        "--known-gaps" ->
                            config.copy(
                                knownGapsFiles =
                                    config.knownGapsFiles + File(value()).also { require(it.isFile) { "no such known-gaps file: $it" } },
                            )
                        "--help", "-h" -> {
                            printUsage()
                            return null
                        }
                        else -> error("unknown simclient arg: $arg")
                    }
                i += 1
            }
            config.validate()
            return config
        }

        private fun printUsage() {
            println(
                """
                Usage: simclient [options]

                Card data defaults to the client database — LEYLINE_CARD_DB
                override or standard-location autodiscovery. Forge Web work
                can select Forge's generated catalog instead.

                  --decks <a,b>                 Deck matrix, data/decks basenames.
                  --opponent-deck <name>        Fixed seat-2 deck; omitted means mirror.
                  --puzzles <a.pzl,b.pzl>       Puzzle matrix instead of decks.
                  --also-puzzles <a.pzl,b.pzl>  Puzzle rows after the deck rows.
                  --seeds <1..20|1,2,3>         Seed matrix.
                  --policy <greedy|forge-ai|shadow-ai|snapshot-shadow|snapshot>
                                                  snapshot drives reconstructed-state proposals; snapshot-shadow compares.
                  --card-catalog <client|forge>   GRE card identities; defaults to the native client catalog.
                  --variant <commander|brawl>     Match variant of deck rows; decks then need a Commander section.
                  --tables <a,b,c,d;...>        Commander tables in seat order; seat 1 answers, the others are Forge AI.
                  --people-game '[seed=<n>] [people=1,2] [leave|drop|rejoin=<seat>@<turn>[/<deciding seat>]] decks=<a>; <b>'
                                                  One Commander game with a synthetic person in each named seat (all by
                                                  default), the rest Forge AI. Decks are data/decks names or precon:<name>.
                  --people-games <path>         A file of such lines.
                  --max-turns <n>               Turn cap.
                  --game-timeout-seconds <n>    Per-game wall-clock watchdog.
                  --out-dir <path>              Artifact directory.
                  --continue-on-exception       Keep running and write exception rows.
                  --fail-on-exception           Abort on exception rows.
                  --resume                      Skip rows with existing stats.
                  --shard-index <n>             Zero-based shard index.
                  --shard-count <n>             Number of shards.
                  --strict                      Nonzero exit on row failures/validation.
                  --ingest-scry                 Copy log/meta artifacts into ~/.scry/games.
                  --summary-json <path>         Run summary JSON path.
                  --exclude-cards <a,b>         Quarantine card names or grpIds for deck rows.
                  --exclude-cards-file <path>   Quarantine file; defaults to data/simclient/quarantine.txt when present.
                  --no-exclude-cards-file       Ignore the default quarantine file.
                  --exclude-policy <policy>     replace-basic|skip-deck.
                  --verbose                     Keep detailed console logging; default stdout is compact.
                  --no-offer-diff               Skip comparing priority windows with Forge's ability enumeration.
                  --known-gaps <path>           Judge every strict finding against this list, repeatable: an unlisted,
                                                  stale or malformed entry exits nonzero, whether or not --strict is set.
                """.trimIndent(),
            )
        }
    }
}

private fun defaultQuarantineFile(): File? =
    listOf(
        File(DEFAULT_QUARANTINE_FILE),
        File("../$DEFAULT_QUARANTINE_FILE"),
        File("../../$DEFAULT_QUARANTINE_FILE"),
    ).firstOrNull { it.exists() }

enum class SimClientCardCatalog {
    Client,
    Forge,
    ;

    companion object {
        fun parse(value: String): SimClientCardCatalog =
            when (value.trim().lowercase()) {
                "client" -> Client
                "forge" -> Forge
                else -> error("unknown SIMCLIENT_CARD_CATALOG: $value")
            }
    }
}

enum class SimClientPolicyMode {
    Greedy,
    ForgeAi,
    ShadowAi,

    /**
     * Greedy driver plus the [SnapshotShadowProbe]: each prompt the seat answers
     * is proposed twice — on the live game and on a game hydrated from its wire
     * state — to measure snapshot hydration fidelity as desired-decision agreement.
     */
    SnapshotShadow,

    /** Rebuild each prompted position and submit the response produced by [leyline.copilot.SnapshotConsult]. */
    Snapshot,
    ;

    companion object {
        fun parse(value: String): SimClientPolicyMode =
            when (value.trim().lowercase()) {
                "greedy" -> Greedy
                "forge-ai" -> ForgeAi
                "shadow-ai" -> ShadowAi
                "snapshot-shadow" -> SnapshotShadow
                "snapshot" -> Snapshot
                else -> error("unknown SIMCLIENT_POLICY: $value")
            }
    }
}

enum class SimClientExcludePolicy {
    ReplaceBasic,
    SkipDeck,
    ;

    companion object {
        fun parse(value: String): SimClientExcludePolicy =
            when (value.trim().lowercase()) {
                "replace-basic" -> ReplaceBasic
                "skip-deck" -> SkipDeck
                else -> error("unknown --exclude-policy: $value")
            }
    }
}

/** @param knownGaps the run's strict findings against its known-gaps lists; null when the run has no list */
data class SimClientRunResult(
    val rows: List<SimClientRowResult>,
    val skipped: Int,
    val knownGaps: KnownGapReport? = null,
) {
    /** Rows with a strict finding; with known-gaps lists, only rows with a finding no list names. */
    val strictFailures: List<SimClientRowResult> =
        if (knownGaps == null) {
            rows.filter { isStrictFailure(it.stats) }
        } else {
            val unlisted = knownGaps.unlisted.toSet()
            rows.filter { row -> strictFindings(row.stats, row.row.runLabel).any { it in unlisted } }
        }

    val hasStrictFailures: Boolean = strictFailures.isNotEmpty()
}

/** A strict run fails on a row with any [strictFindings]. */
fun isStrictFailure(stats: GameStats): Boolean = strictFindings(stats).isNotEmpty()

/**
 * Every finding that fails a strict run, as known-gaps keys: an exception, a wall-clock timeout of
 * [rowLabel], a people table that stalled or ran out of turns, each stream validation check, each logged error type, each route deficit or incomplete audit,
 * each prompt option gap, each
 * unnamed default answer, each ability row that disagrees with its Forge ability, each action
 * catalog that offered indistinguishable actions, each unnamed offer difference in the card-pool
 * key format, each failed offer comparison, and each kind of Forge AI decision cut short by its
 * time limit. An offer key reached here and by the card-pool gate is the same key. Forge AI is the
 * only wall-clock input to a fixed-seed greedy row, so a cut-short decision is a finding rather than
 * a silent change to the row's game.
 */
fun strictFindings(
    stats: GameStats,
    rowLabel: String = "",
): List<String> {
    fun key(vararg fields: String) = fields.map(String::trim).filter(String::isNotEmpty).joinToString(" | ")
    val ended =
        when (stats.completionReason) {
            "exception" ->
                listOf(
                    key(
                        "Exception",
                        stats.exceptionMessage.orEmpty().substringBefore(':'),
                        // Line numbers and compiler-numbered lambda or anonymous class suffixes move with
                        // unrelated edits, so the key keeps the named class and method only.
                        stats.exceptionStackTop
                            .orEmpty()
                            .substringBeforeLast(':')
                            .replace(SYNTHETIC_SUFFIX, ""),
                    ),
                )
            "wall-timeout" -> listOf(key("Timeout", rowLabel))
            "table-stalled", "table-unfinished" ->
                listOf(key("UnfinishedTable", stats.completionReason, rowLabel)) + stats.errorsByType.keys.map { key("LogError", it) }
            // Exception and timeout rows record their cause as a logged error too.
            else -> stats.errorsByType.keys.map { key("LogError", it) }
        }
    val offers = stats.offerDiff
    return ended +
        stats.validationViolationsByCheck.keys.map { key("Validation", it) } +
        stats.knownAnnotationDetailKeys +
        stats.promptRouteFindings
            .filterNot { it.bucket == PromptRouteAuditor.SAME_GRE_ROUTE_UNVERIFIED }
            .map { key("PromptRoute", it.bucket, it.routeKey, it.expectedGreType) } +
        stats.promptOptionGaps.map { it.key } +
        stats.unnamedDefaultAnswers.map { key("UnnamedDefaultAnswer", it.askedBy, it.promptType, it.semantic) } +
        stats.abilityRowMismatches.keys.map { key("AbilityRowMismatch", it) } +
        stats.ambiguousActionCatalogs.keys.map { key("AmbiguousActionCatalog", it) } +
        offers?.unnamed.orEmpty().map { key(it.key.card, it.key.zone, it.key.bucket.name, it.key.apiType, it.key.ability) } +
        offers
            ?.failures
            ?.keys
            .orEmpty()
            .map { key("OfferFailure", it) } +
        stats.aiTimeoutsByDecision.keys.map { key("AiTimeout", it) }
}

private val SYNTHETIC_SUFFIX = Regex("""\$\d+(?=[.$]|$)""")

data class SimClientRowResult(
    val row: SimClientRow,
    val stats: GameStats,
)
