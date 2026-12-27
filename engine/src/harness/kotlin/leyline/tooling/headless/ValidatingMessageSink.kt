package leyline.tooling.headless

import leyline.game.bundle.InvariantChecker
import leyline.game.bundle.InvariantSelection
import leyline.game.data.CardRepository
import leyline.infra.ListMessageSink
import leyline.infra.MessageSink
import wotc.mtgo.gre.external.messaging.Messages.*

/**
 * [MessageSink] decorator that wraps [ListMessageSink] and runs invariant checks
 * on every [send] call automatically.
 *
 * Delegates to [InvariantChecker] for the default checks.
 *
 * Swap in for any test that uses [ListMessageSink] to get free invariant coverage
 * without changing assertions. Access captured messages via [inner].
 *
 * @param inner   the underlying [ListMessageSink] (delegates storage)
 * @param strict  when true, throws [AssertionError] on first violation;
 *                when false, logs violations into [violations] for later inspection
 * @param stackTargets optional cross-message check for interactive stack targets
 */
class ValidatingMessageSink(
    val inner: ListMessageSink = ListMessageSink(),
    private val strict: Boolean = true,
    selection: InvariantSelection = InvariantSelection.protocolFacts(),
    cardRepository: CardRepository? = null,
    private val stackTargets: StackTargetSubmissionCheck? = null,
) : MessageSink {
    private val checker = InvariantChecker(selection, cardRepository)
    private var checkedViolations = 0

    /** Accumulated violation descriptions (useful when [strict] = false). */
    val violations = mutableListOf<String>()
    val violationsByCheck = mutableMapOf<String, Int>()

    /** Each check's violation messages, oldest first. */
    val messagesByCheck = mutableMapOf<String, MutableList<String>>()

    /** Known-gap lines for listed annotation detail keys the stream emitted. */
    val knownAnnotationDetailKeys: Set<String> get() = checker.knownAnnotationDetailKeys

    /** The receiving seat's library knowledge, recorded behind each cut; null skips that check. */
    @Volatile
    var libraryKnowledge: LibraryKnowledgeRecorder? = null

    // --- MessageSink ---

    override fun send(messages: List<GREToClientMessage>) {
        for (msg in messages) {
            checker.process(msg)
            recordNew()
            stackTargets?.process(msg) { gsId, violation -> record(gsId, "stack_target_submission", violation) }
        }
        checker.endBatch()
        recordNew()
        libraryKnowledge?.let { knowledge ->
            checker.checkLibraryKnowledge(messages, knowledge.seat.value, knowledge::knowledgeFor)
            recordNew()
        }
        inner.send(messages)
    }

    override fun sendRaw(msg: MatchServiceToClientMessage) {
        inner.sendRaw(msg)
    }

    // --- Public API ---

    /** Convenience: delegate to [inner] messages list. */
    val messages: MutableList<GREToClientMessage> get() = inner.messages
    val rawMessages: MutableList<MatchServiceToClientMessage> get() = inner.rawMessages

    /** Assert no violations accumulated (for use in @AfterMethod). */
    fun assertClean() {
        if (violations.isNotEmpty()) {
            throw AssertionError(
                "ValidatingMessageSink recorded ${violations.size} violation(s):\n" +
                    violations.joinToString("\n") { "  - $it" } +
                    "\n\n$RELAX_GUIDANCE",
            )
        }
    }

    fun clear() {
        inner.clear()
    }

    // --- Seed support ---

    /**
     * Seed the internal checker with a Full GSM (e.g. handshake baseline) delivered to [seatIds].
     * Must be called before processing thin Diffs so zone/object state is populated.
     */
    fun seedFull(
        gsm: GameStateMessage,
        seatIds: List<Int> = emptyList(),
    ) {
        checker.seedFull(gsm, seatIds)
        stackTargets?.seed(gsm, seatIds)
    }

    private fun recordNew() {
        while (checker.violations.size > checkedViolations) {
            val v = checker.violations[checkedViolations++]
            record(v.gsId, v.check, v.message)
        }
    }

    private fun record(
        gsId: Int,
        check: String,
        violation: String,
    ) {
        violations.add("gsId=$gsId $violation")
        violationsByCheck.merge(check, 1) { a, b -> a + b }
        messagesByCheck.getOrPut(check) { mutableListOf() } += violation
        if (strict) {
            throw AssertionError("ValidatingMessageSink: $violation\n\n$RELAX_GUIDANCE")
        }
    }

    companion object {
        /** Shown with every validation failure: how to relax a check. */
        private const val RELAX_GUIDANCE =
            "Relax only for a named, tracked limitation: pass a narrower " +
                "InvariantSelection (protocolFactsExcept / only / none) with a `because` " +
                "reason at the call site, not a global off-switch."
    }
}
