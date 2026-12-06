package leyline.tooling.offerdiff

import forge.StaticData
import leyline.bridge.bootstrap.GameBootstrap
import leyline.bridge.handoff.optionGaps
import leyline.bridge.types.SeatId
import leyline.game.bundle.InvariantSelection
import leyline.game.data.CardRepository
import leyline.tooling.headless.HeadlessResponseMode
import leyline.tooling.headless.MatchFlowHarness
import leyline.tooling.simclient.AiTimeoutCounter
import leyline.tooling.simclient.GameLogCollector
import leyline.tooling.simclient.PromptRouteAuditor
import leyline.tooling.simclient.actionFingerprint
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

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
) {
    /** What failed, in the order a row reports it. */
    enum class Kind {
        /** The driver or harness threw. */
        Exception,

        /** The row ran past its wall-clock limit. */
        Timeout,

        /** The match ended. Every state starts at 40 life with nothing that ends the game. */
        GameOver,

        /** A prompt no request-only answer exists for. */
        Unanswerable,

        /** The same prompt came back after its answer, so the engine rejected it. */
        Rejected,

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
    ) {
        val passed: Boolean get() = findings.isEmpty()
    }

    data class StateResult(
        val state: PlayProbeState,
        val plays: List<PlayResult>,
        /** Why the state ran no play: the card failed to load or the game threw. */
        val error: String? = null,
        /** Forge knows the card, but state-based actions removed it before the window. */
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
        val labels = labelPlays(plays)
        return StateResult(state, plays.mapIndexed { i, play -> runPlay(state, play, labels[i]) })
    }

    /** The window's plays for the card under test, or null when the card is not in its zone. */
    private fun scanPlays(state: PlayProbeState): List<Action>? {
        val harness = newHarness()
        try {
            harness.connect(puzzleText = puzzle(state))
            val driver = PlayThroughDriver(harness)
            setUp(harness, driver, state)
            val iid = cardUnderTest(harness, state) ?: return null
            return driver.windowActions().filter { it.instanceId == iid && it.isPlay() }
        } finally {
            runCatching { harness.shutdown() }
        }
    }

    private fun runPlay(
        state: PlayProbeState,
        play: Action,
        label: String,
    ): PlayResult {
        val executor = Executors.newSingleThreadExecutor { Thread(it, "play-probe").apply { isDaemon = true } }
        var harness: MatchFlowHarness? = null
        val aiTimeouts = AiTimeoutCounter().apply { start() }
        return try {
            executor
                .submit<PlayResult> {
                    val h = newHarness().also { harness = it }
                    playThrough(h, state, play, label)
                }.get(rowTimeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            PlayResult(label, listOf(Finding(Step.Game, Kind.Timeout, "")))
        } catch (ex: java.util.concurrent.ExecutionException) {
            PlayResult(label, listOf(Finding(Step.Game, Kind.Exception, exceptionDetail(ex.cause ?: ex))))
        } finally {
            aiTimeouts.stop()
            runCatching { harness?.shutdown() }
            executor.shutdownNow()
        }
    }

    private fun playThrough(
        harness: MatchFlowHarness,
        state: PlayProbeState,
        play: Action,
        label: String,
    ): PlayResult {
        harness.connect(puzzleText = puzzle(state))
        val driver = PlayThroughDriver(harness)
        setUp(harness, driver, state)
        val baseline = GameSignals.capture(harness)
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
            if (first.failure == null) {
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
            if (findings.isEmpty()) {
                step = Step.FollowUp
                val followUp =
                    driver.windowActions().firstOrNull {
                        it.instanceId in created && it.isPlay() && it.actionFingerprint() != play.actionFingerprint()
                    }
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
        return PlayResult(label, findings.distinct(), followSteps, driver.trail)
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
            val card = checkNotNull(player.getAllCards().firstOrNull { it.name == name }) { "setup card missing: $name" }
            val iid = harness.bridge.instanceId(card)
            val action =
                checkNotNull(
                    driver.windowActions().firstOrNull { it.instanceId == iid && it.isPlay() },
                ) { "setup card offers no play: $name" }
            driver.take(action).failure?.let { error("setup play of $name failed: ${it.kind} ${it.detail}") }
        }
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

    private fun puzzle(state: PlayProbeState): String = state.puzzle(CardPoolOfferDiff(cardRepository).startingCounters(state.card))

    /**
     * The card under test's instance id. The puzzle loader skips names Forge does
     * not know; a known card that is missing was removed by state-based actions.
     */
    private fun cardUnderTest(
        harness: MatchFlowHarness,
        state: PlayProbeState,
    ): Int? {
        val player = checkNotNull(harness.bridge.getPlayer(SeatId(1))) { "no seat-1 player" }
        val card =
            player.getZone(state.zone).cards.firstOrNull { it.name == state.card }
                ?: run {
                    check(StaticData.instance().commonCards.getCard(state.card) != null) { "card unknown to Forge" }
                    return null
                }
        return harness.bridge.instanceId(card)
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
            .replace('|', '/')
            .replace(WHITESPACE, " ")
            .trim()
            .take(LABEL_LENGTH)
            .trim()
    }

    companion object {
        private const val SEED = 7L
        private const val ERROR_LENGTH = 200
        private const val LABEL_LENGTH = 90
        const val ROW_TIMEOUT_MS = 30_000L
        private val WHITESPACE = Regex("\\s+")

        /** Lambda indices, inline-class mangling and module suffixes, which vary between builds. */
        private val SYNTHETIC_SUFFIX = Regex("""\$\d+(?=[.$]|$)|-[A-Za-z0-9_-]{7}(?=[.$]|$)|\$[a-z_]+_engine(?=[.$]|$)""")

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
 * Game-wide failure signals the play's game accumulated: stream check violations,
 * unnamed automatic answers, prompt option gaps, ability identity mismatches and
 * offer differences. [since] reports only what is new after the state's first
 * window, so the board's own setup never counts against a play.
 */
private data class GameSignals(
    val validation: Map<String, Int>,
    val unnamedDefaults: Set<String>,
    val optionGaps: Set<String>,
    val rowMismatches: Set<String>,
    val ambiguousCatalogs: Set<String>,
    val offerKeys: Set<String>,
    val offerFailures: Map<String, Int>,
) {
    fun since(baseline: GameSignals): List<CardPoolPlayProbe.Finding> {
        fun findings(
            kind: CardPoolPlayProbe.Kind,
            details: Collection<String>,
        ) = details.sorted().map { CardPoolPlayProbe.Finding(CardPoolPlayProbe.Step.Game, kind, it) }
        return findings(CardPoolPlayProbe.Kind.Validation, validation.filter { (check, n) -> n > (baseline.validation[check] ?: 0) }.keys) +
            findings(CardPoolPlayProbe.Kind.UnnamedDefaultAnswer, unnamedDefaults - baseline.unnamedDefaults) +
            findings(CardPoolPlayProbe.Kind.PromptOptionGap, optionGaps - baseline.optionGaps) +
            findings(CardPoolPlayProbe.Kind.AbilityRowMismatch, rowMismatches - baseline.rowMismatches) +
            findings(CardPoolPlayProbe.Kind.AmbiguousActionCatalog, ambiguousCatalogs - baseline.ambiguousCatalogs) +
            findings(CardPoolPlayProbe.Kind.OfferAfterPlay, offerKeys - baseline.offerKeys) +
            findings(
                CardPoolPlayProbe.Kind.OfferAfterPlay,
                offerFailures.filter { (type, n) -> n > (baseline.offerFailures[type] ?: 0) }.keys.map { "Failure $it" },
            )
    }

    companion object {
        fun capture(harness: MatchFlowHarness): GameSignals {
            val promptBridge = runCatching { harness.bridge.promptBridge(SeatId(1)) }.getOrNull()
            val ledger = runCatching { harness.bridge.abilityIdentities.ledger }.getOrNull()
            val offers = runCatching { harness.bridge.offerDiffDiagnostics.snapshot() }.getOrNull()
            return GameSignals(
                validation =
                    harness.validatingSink
                        ?.violationsByCheck
                        ?.toMap()
                        .orEmpty(),
                unnamedDefaults =
                    PromptRouteAuditor
                        .unnamedDefaultAnswers(promptBridge?.defaultHistory.orEmpty())
                        .map { listOf(it.askedBy, it.promptType, it.semantic).filter(String::isNotEmpty).joinToString(" | ") }
                        .toSet(),
                optionGaps = PromptRouteAuditor.promptOptionGaps(promptBridge?.optionGaps.orEmpty()).map { it.key }.toSet(),
                rowMismatches = ledger?.rowMismatches()?.keys.orEmpty(),
                ambiguousCatalogs = ledger?.ambiguousCatalogs()?.keys.orEmpty(),
                offerKeys =
                    offers
                        ?.unnamed
                        .orEmpty()
                        .map { listOf(it.key.card, it.key.zone, it.key.bucket.name, it.key.apiType, it.key.ability).joinToString(" ") }
                        .toSet(),
                offerFailures = offers?.failures.orEmpty(),
            )
        }
    }
}
