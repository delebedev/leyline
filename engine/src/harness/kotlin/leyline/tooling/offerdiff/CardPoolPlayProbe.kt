package leyline.tooling.offerdiff

import forge.StaticData
import forge.game.zone.ZoneType
import leyline.bridge.bootstrap.GameBootstrap
import leyline.bridge.handoff.InteractivePromptBridge
import leyline.bridge.handoff.PromptCallStatus
import leyline.bridge.handoff.optionGaps
import leyline.bridge.types.AbilityIdentitySource
import leyline.bridge.types.SeatId
import leyline.game.bundle.InvariantSelection
import leyline.game.data.CardRepository
import leyline.tooling.headless.HeadlessResponseMode
import leyline.tooling.headless.MatchFlowHarness
import leyline.tooling.offerdiff.CardPoolOfferDiff.Companion.isNamed
import leyline.tooling.simclient.AiTimeoutCounter
import leyline.tooling.simclient.GameLogCollector
import leyline.tooling.simclient.PromptRouteAuditor
import leyline.tooling.simclient.actionFingerprint
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

/**
 * Takes every play Leyline offers for the card under test in each [PlayProbeState]
 * through the match connection, as a client would, and reports what broke.
 *
 * Each play runs in its own game. The play is submitted from the state's first
 * priority window, every prompt it raises is answered by [PlayThroughDriver] from
 * the request alone, and priority passes until the stack is empty. Two steps
 * follow when the board allows them: the same play again, when it is still
 * offered, and the first play offered on an object the play created or changed,
 * such as the permanent a cast put onto the battlefield or a token it made.
 *
 * The plays are the ones the window offers. A play Forge allows that the window
 * does not offer is the card-pool offer diff's finding, not this probe's; a play
 * the window stops offering after the first play is a finding here
 * ([Kind.OfferAfterPlay]), since the offer diff runs on every window of the game.
 */
internal class CardPoolPlayProbe(
    private val cardRepository: CardRepository,
    private val rowTimeoutMs: Long = ROW_TIMEOUT_MS,
    /** Requests a play may take to settle before it stalls. */
    private val maxSteps: Int = PlayThroughDriver.MAX_STEPS,
) {
    /** What failed, in the order a row reports it. */
    enum class Kind {
        /** The driver or harness threw. */
        Exception,

        /** The row ran past its wall-clock limit. */
        Timeout,

        /** The game's engine thread kept running after the row shut the game down. */
        Runaway,

        /** An AI decision of the opponent ran out of time and was defaulted. */
        AiTimeout,

        /** The match ended. Every state starts at 40 life with nothing that ends the game. */
        GameOver,

        /** A prompt no request-only answer exists for. */
        Unanswerable,

        /**
         * The engine threw on an answer, or the same request kept coming back
         * unchanged straight after its answer ([RequestJudge]).
         */
        Rejected,

        /** A yes/no request was asked again unchanged after the probe declined it ([RequestJudge]). */
        Repeated,

        /** No priority window with an empty stack came back. */
        Stall,

        /** The play was accepted and the client view did not change. */
        NoChange,

        /** A stream check failed on a message the play caused. */
        Validation,

        /** An error was logged. */
        LogError,

        /** A choice was answered without asking and without a rule that names why. */
        UnnamedDefaultAnswer,

        /** A prompt hid or misfit options Forge passed. */
        PromptOptionGap,

        /** An ability row disagreed with its Forge ability. */
        AbilityRowMismatch,

        /** An action catalog offered indistinguishable actions. */
        AmbiguousActionCatalog,

        /** A priority window offered two plays with one identity, so neither can be answered. */
        DuplicateOffer,

        /** A window after the play differed from Forge's enumeration in a way no rule names. */
        OfferAfterPlay,
    }

    /** The step of a row a finding came from. */
    enum class Step(
        val prefix: String,
    ) {
        Play(""),
        Again("Again "),
        FollowUp("FollowUp "),
        Game(""),
    }

    data class Finding(
        val step: Step,
        val kind: Kind,
        val detail: String,
    )

    /** One play of one state. */
    data class PlayResult(
        val play: String,
        val findings: List<Finding>,
        /** Labels of the steps the row took after the play: the same play again, a follow-up play. */
        val followSteps: List<String> = emptyList(),
        /** Each prompt answered during the row, as `<prompt type> <answer>`. */
        val trail: List<String> = emptyList(),
        /** The answers the result came from: 0 for the first legal ones, else the retry's [PlayThroughPolicy] variant. */
        val variant: Int = 0,
        /** Ability identity lookups the play caused that are not a clean answer; information, not findings. See [lookupNotes]. */
        val lookups: Map<String, Int> = emptyMap(),
    ) {
        val passed: Boolean get() = findings.isEmpty()
    }

    data class StateResult(
        val state: PlayProbeState,
        val plays: List<PlayResult>,
        /** Why the state ran no play: the card failed to load or the game threw. */
        val error: String? = null,
        /** Forge knows the card, but it is not in its zone at the window, such as an Aura with nothing to enchant. */
        val notPlaceable: Boolean = false,
    ) {
        val verdict: Verdict
            get() =
                when {
                    notPlaceable -> Verdict.NotPlaceable
                    error != null -> Verdict.Error
                    plays.isEmpty() -> Verdict.NoPlays
                    plays.any { !it.passed } -> Verdict.Failed
                    else -> Verdict.Passed
                }
    }

    enum class Verdict { Error, Failed, Passed, NoPlays, NotPlaceable }

    fun runAll(
        states: List<PlayProbeState>,
        onResult: (StateResult) -> Unit = {},
    ): List<StateResult> {
        GameBootstrap.initializeCardDatabase(quiet = true)
        return states.map { runState(it).also(onResult) }
    }

    /** One state per card and zone it can occupy, on the card-pool board. */
    fun poolStates(
        cards: List<String>,
        zones: List<forge.game.zone.ZoneType>,
    ): List<PlayProbeState> {
        GameBootstrap.initializeCardDatabase(quiet = true)
        val pool = CardPoolOfferDiff(cardRepository, zones)
        return cards.flatMap { card -> zones.filter { pool.canOccupy(card, it) }.map { PlayProbeState(card, it) } }
    }

    private fun runState(state: PlayProbeState): StateResult {
        val plays =
            try {
                scanPlays(state) ?: return StateResult(state, emptyList(), notPlaceable = true)
            } catch (error: VirtualMachineError) {
                throw error
            } catch (ex: Throwable) {
                return StateResult(state, emptyList(), error = "${ex::class.simpleName}: ${ex.message?.take(ERROR_LENGTH)}")
            }
        val ordered = plays.sortedWith(playOrder())
        val labels = labelPlays(ordered)
        return StateResult(state, ordered.mapIndexed { i, play -> runPlay(state, play, labels[i]) })
    }

    /** The window's plays for the card under test, or null when the card is not in its zone. */
    private fun scanPlays(state: PlayProbeState): List<Action>? {
        val harness = newHarness()
        try {
            harness.connect(puzzleText = puzzle(state))
            val driver = PlayThroughDriver(harness, maxSteps)
            setUp(harness, driver, state)
            val iid = cardUnderTest(harness, state) ?: return null
            return driver.windowActions().filter { it.instanceId == iid && it.isPlay() }
        } finally {
            runCatching { harness.shutdown() }
        }
    }

    /**
     * Takes [play] with the first legal answers. A play that then changes nothing
     * is taken again, each time in a fresh game, with up to [MAX_VARIANTS] other
     * answers ([PlayThroughPolicy]): a legal first answer can do nothing, such as
     * X = 3 with no card of mana value 3 to return. The first variant that changes
     * something is the row's result; when none does, the first answers' result is.
     */
    private fun runPlay(
        state: PlayProbeState,
        play: Action,
        label: String,
    ): PlayResult {
        val (first, _) = runVariant(state, play, label, 0)
        if (first.findings.none { it.kind == Kind.NoChange }) return first
        for (variant in 1..MAX_VARIANTS) {
            val (result, varied) = runVariant(state, play, label, variant)
            if (!varied) break
            if (result.findings.none { it.kind == Kind.NoChange }) return result.copy(variant = variant)
        }
        return first
    }

    /** One game of [play] with the answers of [variant], and whether any answer differed from the first legal one. */
    private fun runVariant(
        state: PlayProbeState,
        play: Action,
        label: String,
        variant: Int,
    ): Pair<PlayResult, Boolean> {
        val varied =
            java.util.concurrent.atomic
                .AtomicBoolean()
        val executor = Executors.newSingleThreadExecutor { Thread(it, "play-probe").apply { isDaemon = true } }
        // Written on the row's thread and read here, so a timed-out row's game is still shut down.
        val harness = AtomicReference<MatchFlowHarness?>()
        val aiTimeouts = AiTimeoutCounter().apply { start() }
        val result =
            try {
                executor
                    .submit<PlayResult> {
                        playThrough(newHarness().also(harness::set), state, play, label, variant, varied)
                    }.get(rowTimeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                PlayResult(label, listOf(Finding(Step.Game, Kind.Timeout, "")))
            } catch (ex: java.util.concurrent.ExecutionException) {
                PlayResult(label, listOf(Finding(Step.Game, Kind.Exception, exceptionDetail(ex.cause ?: ex))))
            } finally {
                aiTimeouts.stop()
                executor.shutdownNow()
            }
        val runaway = stopGame(harness.get())
        // An AI decision that ran out of time was defaulted, so the row no longer replays the same game.
        return result.copy(
            findings =
                result.findings + aiTimeouts.counts().keys.map { Finding(Step.Game, Kind.AiTimeout, it) } +
                    listOfNotNull(runaway),
        ) to varied.get()
    }

    /**
     * Shuts the row's game down and waits for its engine thread to end. A thread
     * still running would keep logging and answering into the rows after it.
     */
    private fun stopGame(harness: MatchFlowHarness?): Finding? {
        harness ?: return null
        val thread = harness.engineThread()
        runCatching { harness.shutdown() }
        thread?.join(ENGINE_STOP_MS)
        return Finding(Step.Game, Kind.Runaway, "").takeIf { thread?.isAlive == true }
    }

    private fun playThrough(
        harness: MatchFlowHarness,
        state: PlayProbeState,
        play: Action,
        label: String,
        variant: Int,
        varied: java.util.concurrent.atomic.AtomicBoolean,
    ): PlayResult {
        harness.connect(puzzleText = puzzle(state))
        val driver = PlayThroughDriver(harness, maxSteps, variant)
        setUp(harness, driver, state)
        val baseline = GameSignals.capture(harness)
        val lookupsBefore = lookupNotes(harness)
        val logs = GameLogCollector().apply { start() }
        val findings = mutableListOf<Finding>()
        val followSteps = mutableListOf<String>()
        // The step in progress, so an exception names the step that threw.
        var step = Step.Play
        try {
            val offered =
                driver.windowActions().firstOrNull { it.actionFingerprint() == play.actionFingerprint() }
                    ?: error("play not offered on a rebuilt state: $label")
            val first = driver.take(offered, first = true)
            first.failure?.let { findings += Finding(Step.Play, it.kind, it.detail) }
            // What the play created or changed, before later turns add draws and the opponent's plays.
            val created = first.before.newOrChangedObjects(ClientView.capture(harness.accumulator))
            if (first.failure == null && harness.isGameOver()) followSteps += "game over"
            if (first.failure == null && !harness.isGameOver()) {
                step = Step.Again
                val now = driver.windowActions().firstOrNull { it.actionFingerprint() == play.actionFingerprint() }
                // A permanent's play that is not offered again this turn, such as a tap ability, is tried on the
                // next own turn; a window there that misses a play Forge allows is an offer finding.
                val stays = now == null && ClientView.capture(harness.accumulator).isOnBattlefield(play.instanceId)
                val advance = if (stays) driver.advanceToNextOwnMain() else null
                advance?.let { findings += Finding(Step.Again, it.kind, "next turn ${it.detail}".trim()) }
                if (stays && advance == null) followSteps += "next turn"
                val again = now ?: driver.windowActions().firstOrNull { it.actionFingerprint() == play.actionFingerprint() }
                if (advance == null && again != null) {
                    followSteps += "again"
                    driver.take(again).failure?.let { findings += Finding(Step.Again, it.kind, it.detail) }
                }
            }
            if (findings.isEmpty() && !harness.isGameOver()) {
                step = Step.FollowUp
                val followUp =
                    driver
                        .windowActions()
                        .filter { it.instanceId in created && it.isPlay() && it.actionFingerprint() != play.actionFingerprint() }
                        .minWithOrNull(playOrder())
                if (followUp != null) {
                    followSteps += labelPlays(listOf(followUp)).single()
                    driver.take(followUp).failure?.let { findings += Finding(Step.FollowUp, it.kind, it.detail) }
                }
            }
        } catch (error: VirtualMachineError) {
            throw error
        } catch (ex: Throwable) {
            findings += Finding(step, Kind.Exception, exceptionDetail(ex))
        } finally {
            val collected = logs.stopAndDrain()
            findings +=
                collected.errorsByType.keys
                    .sorted()
                    .map { Finding(Step.Game, Kind.LogError, it) }
        }
        findings += driver.duplicateOffers.map { Finding(Step.Game, Kind.DuplicateOffer, it) }
        findings += GameSignals.capture(harness).since(baseline)
        varied.set(driver.varied)
        val lookups = lookupNotes(harness).mapValues { (key, n) -> n - (lookupsBefore[key] ?: 0) }.filterValues { it > 0 }
        return PlayResult(label, findings.distinct(), followSteps, driver.trail, lookups = lookups)
    }

    /**
     * Takes the first offered play of each [PlayProbeState.first] companion and
     * settles it. A companion that is missing, offers nothing or fails to settle
     * leaves the state unusable, which the state reports as an error.
     */
    private fun setUp(
        harness: MatchFlowHarness,
        driver: PlayThroughDriver,
        state: PlayProbeState,
    ) {
        for (name in state.first) {
            val player = checkNotNull(harness.bridge.getPlayer(SeatId(1))) { "no seat-1 player" }
            val card = checkNotNull(player.getAllCards().firstOrNull { it.isNamed(name) }) { "setup card missing: $name" }
            val iid = harness.bridge.instanceId(card)
            val action =
                checkNotNull(
                    driver.windowActions().filter { it.instanceId == iid && it.isPlay() }.minWithOrNull(playOrder()),
                ) { "setup card offers no play: $name" }
            driver.take(action).failure?.let { error("setup play of $name failed: ${it.kind} ${it.detail}") }
        }
    }

    /**
     * The ability identity ledger's outcomes that are not a clean answer, as
     * counts: each missed lookup (`missed <site>/<reason>`), each lookup a
     * fallback source answered (`fallback <site>/<source>`), and each offer
     * dropped because the client could not tell it from an earlier one
     * (`kept-first <action>`).
     */
    private fun lookupNotes(harness: MatchFlowHarness): Map<String, Int> {
        val ledger = runCatching { harness.bridge.abilityIdentities.ledger }.getOrNull() ?: return emptyMap()
        return ledger.missedByReason().mapKeys { "missed ${it.key}" } +
            ledger.resolvedBySource().filterKeys { key -> FALLBACK_SOURCES.any { key.endsWith("/$it") } }.mapKeys { "fallback ${it.key}" } +
            ledger.ambiguousCatalogs().mapKeys { "kept-first ${it.key}" }
    }

    private fun newHarness(): MatchFlowHarness =
        MatchFlowHarness(
            seed = SEED,
            validation = InvariantSelection.protocolFacts(),
            validationStrict = false,
            cardRepositoryOverride = cardRepository,
            responseMode = HeadlessResponseMode.PolicyVisible,
            engineSettings =
                MatchFlowHarness.headlessEngineSettings().let { it.copy(dev = it.dev.copy(offerDiff = true)) },
        )

    /**
     * The state's board. A permanent whose ability costs removing counters starts
     * with enough of them to pay it, unless the state sets its counters itself.
     */
    private fun puzzle(state: PlayProbeState): String {
        val pool = CardPoolOfferDiff(cardRepository).startingCounters(state.card)
        val own = state.cardTags.any { it.startsWith("Counters:") }
        val cost = if (state.zone == ZoneType.Battlefield && !own) costCounters(state.card) else emptyMap()
        val counters =
            (
                pool
                    ?.split(',')
                    .orEmpty()
                    .associate { it.substringBefore('=') to it.substringAfter('=').toInt() }
                    .toMutableMap()
            ).apply { cost.forEach { (type, n) -> merge(type, n, ::maxOf) } }
        return state.puzzle(counters.entries.joinToString(",") { "${it.key}=${it.value}" }.ifEmpty { null })
    }

    /** The card under test's instance id, or null when it is not in its zone at the window. */
    private fun cardUnderTest(
        harness: MatchFlowHarness,
        state: PlayProbeState,
    ): Int? {
        val player = checkNotNull(harness.bridge.getPlayer(SeatId(1))) { "no seat-1 player" }
        return CardPoolOfferDiff.placedCard(player, state.zone, state.card)?.let { harness.bridge.instanceId(it) }
    }

    /**
     * A label per play: its action type and ability text. A label that repeats on
     * one card gets its position, so each play has its own row.
     */
    private fun labelPlays(plays: List<Action>): List<String> {
        val base = plays.map { label(it) }
        val seen = mutableMapOf<String, Int>()
        return base.map { label ->
            val n = seen.merge(label, 1, Int::plus)!!
            if (base.count { it == label } > 1) "$label #$n" else label
        }
    }

    /**
     * Plays in the order of their labels, then of their identities, so the rows,
     * their `#n` suffixes and the follow-up choice do not depend on window order.
     */
    private fun playOrder(): Comparator<Action> =
        compareBy<Action>({ label(it) }, { it.abilityGrpId }, { it.alternativeGrpId }, { it.grpId }, { it.sourceId }, { it.instanceId })

    private fun label(action: Action): String {
        fun text(grpId: Int): String? =
            grpId.takeIf { it != 0 }?.let { id ->
                cardRepository.findAbilityLocalization(id)?.text?.takeIf { it.isNotBlank() } ?: "ability $id"
            }
        val parts =
            listOfNotNull(
                action.actionType.name.substringBefore('_'),
                text(action.abilityGrpId),
                text(action.alternativeGrpId)?.let { "alt $it" },
            )
        return parts
            .joinToString(" ")
            .let(::keyField)
            .trim()
            .take(LABEL_LENGTH)
            .trim()
    }

    companion object {
        private const val SEED = 7L

        /** Identity sources that answer only when the ability's own row could not be found. */
        private val FALLBACK_SOURCES =
            listOf(AbilityIdentitySource.SpawningSoleTrigger, AbilityIdentitySource.CallerFallback).map { it.label }

        /** Counters of each type a counter-removal cost may ask for at least. */
        private const val COST_COUNTERS = 3
        private val SUB_COUNTER = Regex("""SubCounter<(\w+)/(\w+)""")

        /** The counters the card's activated abilities remove as a cost, each type at least [COST_COUNTERS]. */
        internal fun costCounters(card: String): Map<String, Int> {
            val rules =
                StaticData
                    .instance()
                    .commonCards
                    .getCard(card)
                    ?.rules ?: return emptyMap()
            return listOfNotNull(rules.mainPart, rules.otherPart)
                .flatMap { it.abilities }
                .flatMap { SUB_COUNTER.findAll(it).toList() }
                .groupBy({ it.groupValues[2].uppercase() }, { it.groupValues[1].toIntOrNull() ?: 0 })
                .mapValues { (_, amounts) -> maxOf(COST_COUNTERS, amounts.max()) }
                .toSortedMap()
        }

        /** Other answers a play that changed nothing is retried with. */
        private const val MAX_VARIANTS = 3
        private const val ERROR_LENGTH = 200
        private const val LABEL_LENGTH = 90

        /**
         * A backstop above the harness's own waits, which bound every step: a row
         * takes a few steps, each of which may wait out one AI decision.
         */
        const val ROW_TIMEOUT_MS = 4 * MatchFlowHarness.GAMEPLAY_WAIT_MS

        /** How long a shut-down game's engine thread may take to end. */
        private const val ENGINE_STOP_MS = 5_000L
        private val WHITESPACE = Regex("\\s+")

        /** Lambda indices, inline-class mangling and module suffixes, which vary between builds. */
        private val SYNTHETIC_SUFFIX = Regex("""\$\d+(?=[.$]|$)|-[A-Za-z0-9_-]{7}(?=[.$]|$)|\$[a-z_]+_engine(?=[.$]|$)""")

        /** [text] as one known-gaps key field: no field separator, on one line. */
        internal fun keyField(text: String): String = text.replace('|', '/').replace(WHITESPACE, " ")

        /** A play is any offered action but passing priority and floating mana. */
        internal fun Action.isPlay(): Boolean = actionType != ActionType.Pass && actionType != ActionType.FloatMana

        /** The exception's class and the named frame that threw, without line numbers that move with unrelated edits. */
        internal fun exceptionDetail(ex: Throwable): String {
            val cause = generateSequence(ex) { it.cause }.last()
            val top =
                cause.stackTrace
                    .firstOrNull()
                    ?.let { "${it.className}.${it.methodName}" }
                    ?.replace(SYNTHETIC_SUFFIX, "")
            return listOfNotNull(cause::class.qualifiedName, top).joinToString(" ")
        }

        /** The known-gaps key of one finding. */
        fun key(
            state: PlayProbeState,
            play: String,
            finding: Finding,
        ): String =
            listOf(state.card, state.zoneLabel, play, finding.step.prefix + finding.kind.name, finding.detail)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .joinToString(" | ")

        /** Every known-gaps key of a state: one per finding, and one for a state that errored. */
        fun keys(result: StateResult): Set<String> {
            if (result.notPlaceable) return emptySet()
            val error =
                result.error?.let {
                    listOf(
                        result.state.card,
                        result.state.zoneLabel,
                        "Error",
                        it.substringBefore(':'),
                    ).joinToString(" | ")
                }
            return (result.plays.flatMap { play -> play.findings.map { key(result.state, play.play, it) } } + listOfNotNull(error)).toSet()
        }
    }
}

/**
 * Game-wide failure signals the play's game accumulated, as a count per key:
 * stream check violations, unnamed automatic answers, prompt option gaps, ability
 * identity mismatches, ambiguous action catalogs and offer comparison failures.
 * [since] reports a key whose count grew after the state's first window, so the
 * board's own setup never counts against a play and never masks the play's own
 * instance of the same key. An offer difference has no count of occurrences, only
 * of the windows it persists in, so it is the play's only when the first window
 * did not have it.
 */
internal data class GameSignals(
    val counts: Map<CardPoolPlayProbe.Kind, Map<String, Int>>,
    /** Each stream check's violation messages, oldest first. */
    val validationMessages: Map<String, List<String>> = emptyMap(),
) {
    /**
     * A stream check violation's finding carries the first message the play
     * caused, so it can be judged from the output alone.
     */
    fun since(baseline: GameSignals): List<CardPoolPlayProbe.Finding> =
        counts.entries
            .sortedBy { it.key }
            .flatMap { (kind, byKey) ->
                val before = baseline.counts[kind].orEmpty()
                byKey
                    .filter { (key, n) -> n > (before[key] ?: 0) }
                    .keys
                    .sorted()
                    .map { key ->
                        val message =
                            validationMessages[key]
                                ?.getOrNull(before[key] ?: 0)
                                ?.takeIf { kind == CardPoolPlayProbe.Kind.Validation }
                                ?.let(CardPoolPlayProbe::keyField)
                        CardPoolPlayProbe.Finding(CardPoolPlayProbe.Step.Game, kind, listOfNotNull(key, message).joinToString(": "))
                    }
            }

    companion object {
        fun capture(harness: MatchFlowHarness): GameSignals {
            val promptBridge = runCatching { harness.bridge.promptBridge(SeatId(1)) }.getOrNull()
            val ledger = runCatching { harness.bridge.abilityIdentities.ledger }.getOrNull()
            val offers = runCatching { harness.bridge.offerDiffDiagnostics.snapshot() }.getOrNull()
            return GameSignals(
                mapOf(
                    CardPoolPlayProbe.Kind.Validation to
                        harness.validatingSink
                            ?.violationsByCheck
                            ?.toMap()
                            .orEmpty(),
                    CardPoolPlayProbe.Kind.UnnamedDefaultAnswer to unnamedDefaults(promptBridge),
                    CardPoolPlayProbe.Kind.PromptOptionGap to
                        PromptRouteAuditor.promptOptionGaps(promptBridge?.optionGaps.orEmpty()).associate { it.key to it.count },
                    CardPoolPlayProbe.Kind.AbilityRowMismatch to ledger?.rowMismatches().orEmpty(),
                    CardPoolPlayProbe.Kind.AmbiguousActionCatalog to ledger?.ambiguousCatalogs().orEmpty(),
                    CardPoolPlayProbe.Kind.OfferAfterPlay to
                        offers
                            ?.unnamed
                            .orEmpty()
                            // A difference counts the windows it appears in, so it grows while it persists;
                            // it is the play's when the first window did not have it.
                            .map { listOf(it.key.card, it.key.zone, it.key.bucket.name, it.key.apiType, it.key.ability).joinToString(" ") }
                            .associateWith { 1 } + offers?.failures.orEmpty().mapKeys { "Failure ${it.key}" },
                ),
                harness.validatingSink
                    ?.messagesByCheck
                    ?.mapValues { it.value.toList() }
                    .orEmpty(),
            )
        }

        /**
         * Seat-1 answers no player was asked for and no rule names. The strict
         * simclient run judges policy defaults this way; the probe applies the same
         * judgment to two more statuses that run does not judge: fallbacks taken
         * inside a non-interactive scope or off the game thread. A fallback a named
         * rule covers stays named. Those statuses are kept only in the capped
         * history, so a full history is itself a finding.
         */
        private fun unnamedDefaults(promptBridge: InteractivePromptBridge?): Map<String, Int> {
            val fallbacks =
                promptBridge
                    ?.history
                    .orEmpty()
                    .filter { it.outcome in UNASKED_FALLBACKS }
                    .map { it.copy(outcome = PromptCallStatus.DEFAULTED_POLICY) }
            val history = promptBridge?.history.orEmpty()
            // The history keeps only the latest calls; once full, a fallback the play caused may be gone from it.
            val full =
                mapOf(
                    HISTORY_FULL to 1,
                ).takeIf { promptBridge != null && history.size >= promptBridge.promptHistory.capacity }.orEmpty()
            return PromptRouteAuditor
                .unnamedDefaultAnswers(promptBridge?.defaultHistory.orEmpty() + fallbacks)
                .associate { listOf(it.askedBy, it.promptType, it.semantic).filter(String::isNotEmpty).joinToString(" | ") to it.count } +
                full
        }

        private const val HISTORY_FULL = "prompt history full, fallbacks may be missing"

        private val UNASKED_FALLBACKS = setOf(PromptCallStatus.NON_INTERACTIVE_SCOPE, PromptCallStatus.NON_GAME_THREAD)
    }
}
