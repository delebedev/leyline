package leyline.tooling.offerdiff

import leyline.copilot.SimDecision
import leyline.tooling.headless.MatchFlowHarness
import leyline.tooling.offerdiff.CardPoolPlayProbe.Companion.isPlay
import leyline.tooling.simclient.ActionAttemptLedger
import leyline.tooling.simclient.ActivePrompt
import leyline.tooling.simclient.SimDecisionSubmitter
import leyline.tooling.simclient.SimPromptLedger
import leyline.tooling.simclient.SimPromptResponseValue
import leyline.tooling.simclient.SimSubmitResult
import leyline.tooling.simclient.aarActions
import leyline.tooling.simclient.auditDigest
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GameObjectInfo
import wotc.mtgo.gre.external.messaging.Messages.ManaInfo
import wotc.mtgo.gre.external.messaging.Messages.Phase
import wotc.mtgo.gre.external.messaging.Messages.PlayerInfo
import wotc.mtgo.gre.external.messaging.Messages.ZoneInfo
import wotc.mtgo.gre.external.messaging.Messages.ZoneType

/**
 * Takes one offered play and settles it as a client would: answers every prompt
 * from the request's own contents and passes priority until a priority window
 * with an empty stack comes back.
 *
 * Answers come from the simclient greedy policy, whose answers for every prompt
 * family below read only the request and the client's own view of the game, and
 * take the first legal option. The driver never reads Forge or bridge state to
 * build an answer: a prompt of a family outside [ANSWERABLE] is a failure, as is a
 * request that comes back unchanged twice in a row after its answer ([RequestJudge]).
 */
internal class PlayThroughDriver(
    private val harness: MatchFlowHarness,
    private val maxSteps: Int = MAX_STEPS,
) {
    data class Failure(
        val kind: CardPoolPlayProbe.Kind,
        val detail: String = "",
    )

    data class StepResult(
        val failure: Failure?,
        /** The client view before the play was submitted. */
        val before: ClientView,
    )

    private val ledger = SimPromptLedger(harness)
    private val policy = PlayThroughPolicy(harness)
    private var fallback: Throwable? = null
    private val submitter = SimDecisionSubmitter(harness) { fallback = it }
    private val judge = RequestJudge()
    private val attempts = ActionAttemptLedger { runCatching { harness.turn() }.getOrNull() }
    private val answers = mutableListOf<String>()

    /** Each prompt the driver answered, as `<prompt type> <answer>`, in order. */
    val trail: List<String> get() = answers.toList()

    private val duplicates = sortedSetOf<String>()

    /**
     * Plays a priority window offered twice with one identity, as
     * `<action type> <ability grpId>`. A client cannot tell the two apart, so it
     * cannot answer the window with either one.
     */
    val duplicateOffers: Set<String> get() = duplicates.toSortedSet()

    /** The actions of the priority window the driver stands in, or none when it stands elsewhere. */
    fun windowActions(): List<Action> =
        ledger
            .activePrompt()
            ?.takeIf { it.type == GREMessageType.ActionsAvailableReq_695e }
            ?.aarActions()
            .orEmpty()
            .also(::recordDuplicates)

    private fun recordDuplicates(actions: List<Action>) {
        duplicates += duplicateOfferKeys(actions)
    }

    /**
     * Submits [action] from the current priority window and settles it. [first]
     * marks the play on the state as built, whose mana abilities have the
     * resources the board gave them; a later step may find them spent.
     */
    fun take(
        action: Action,
        first: Boolean = false,
    ): StepResult {
        val before = ClientView.capture(harness.accumulator)
        val window = checkNotNull(ledger.activePrompt()) { "no priority window to take a play from" }
        val startTurn = harness.turn()
        ledger.markHandled(window)
        harness.submitAction(action)
        val failure = settle(startTurn) ?: noChange(action, first, before, ClientView.capture(harness.accumulator))
        return StepResult(failure, before)
    }

    /**
     * A settled play that changed nothing the client sees. A mana ability's effect
     * is its mana, so on the state as built one that added none failed even though
     * paying it tapped its source.
     */
    private fun noChange(
        action: Action,
        first: Boolean,
        before: ClientView,
        after: ClientView,
    ): Failure? {
        if (after == before) return Failure(CardPoolPlayProbe.Kind.NoChange)
        val addedMana = after.manaPool().size > before.manaPool().size
        return Failure(CardPoolPlayProbe.Kind.NoChange, "no mana").takeIf {
            first &&
                action.actionType == ActionType.ActivateMana &&
                !addedMana
        }
    }

    /**
     * Passes priority through the rest of this turn and the opponent's, declaring
     * no attackers or blockers and answering every prompt, until the first main
     * phase of the player's next turn.
     */
    fun advanceToNextOwnMain(): Failure? {
        val startTurn = harness.turn()
        return settle(startTurn) { turn ->
            val info = harness.accumulator.turnInfo
            turn > startTurn && info?.activePlayer == SEAT && info.phase == Phase.Main1_a549
        }
    }

    /**
     * Answers prompts and passes priority until a priority window with an empty
     * stack in which [settled] holds. By default a play settles in its own turn,
     * and a play that ends the turn has settled with it.
     */
    private fun settle(
        startTurn: Int,
        settled: ((Int) -> Boolean)? = null,
    ): Failure? {
        var idle = 0
        repeat(maxSteps) {
            if (harness.isGameOver()) return Failure(CardPoolPlayProbe.Kind.GameOver)
            val turn = harness.turn()
            // A play that ends the turn has settled; nothing of this turn is left to answer.
            if (settled == null && turn != startTurn) return null
            val prompt = ledger.activePrompt()
            if (prompt == null || (prompt.requiresActionBridge && !harness.hasPendingAction())) {
                // A client with no request waits for the next message; an engine that waits on it too has stalled.
                prompt?.let { ledger.retire(it, "no-pending") }
                val before = harness.allMessages.size
                harness.awaitNextClientOutput()
                idle = if (harness.allMessages.size == before) idle + 1 else 0
                if (idle >= MAX_IDLE) return Failure(CardPoolPlayProbe.Kind.Stall, stallDetail())
                return@repeat
            }
            idle = 0
            if (prompt.type == GREMessageType.ActionsAvailableReq_695e) {
                recordDuplicates(prompt.aarActions())
                if (stackEmpty() && (settled == null || settled(turn))) return null
            }
            answer(prompt)?.let { return it }
        }
        return Failure(CardPoolPlayProbe.Kind.Stall, "step limit at ${lastMessageType()}")
    }

    private fun stallDetail(): String =
        if (harness.hasPendingAction()) "engine waits with no request after ${lastMessageType()}" else "idle after ${lastMessageType()}"

    /** Answers one request: passes priority, declares no attackers or blockers, or takes the policy's answer. */
    private fun answer(prompt: ActivePrompt): Failure? {
        val decision =
            when (prompt.type) {
                GREMessageType.ActionsAvailableReq_695e -> {
                    judge.windowAnswered()
                    SimDecision.PassPriority
                }
                GREMessageType.DeclareAttackersReq_695e -> SimDecision.DeclareAttackers(emptyList())
                GREMessageType.DeclareBlockersReq_695e -> SimDecision.DeclareNoBlockers
                GREMessageType.IntermissionReq_695e -> return Failure(CardPoolPlayProbe.Kind.GameOver)
                else -> null
            }
        if (decision != null) {
            ledger.markHandled(prompt)
            submitter.submit(SimPromptResponseValue.Decision(decision))
            return null
        }
        judge.judge(prompt.type, contentFingerprint(prompt), promptName(prompt))?.let { return it }
        val response = policy.respondToPrompt(prompt, attempts)
        answers += "${promptName(prompt)} ${response.value.auditDigest(prompt)}"
        fallback = null
        when (submitter.submit(response.value)) {
            SimSubmitResult.Submitted -> ledger.markHandled(prompt)
            SimSubmitResult.NoPending -> ledger.retire(prompt, "no-pending")
            SimSubmitResult.NotSubmitted -> return Failure(CardPoolPlayProbe.Kind.Unanswerable, promptName(prompt))
        }
        fallback?.let { return Failure(CardPoolPlayProbe.Kind.Rejected, "${promptName(prompt)} ${CardPoolPlayProbe.exceptionDetail(it)}") }
        harness.takeConsumedPromptMsgIds().forEach { ledger.markHandled(it) }
        return null
    }

    private fun stackEmpty(): Boolean =
        harness.accumulator.zones.values
            .filter { it.type == ZoneType.Stack }
            .all { it.objectInstanceIdsCount == 0 }

    private fun lastMessageType(): String =
        harness.allMessages
            .lastOrNull()
            ?.type
            ?.let { typeName(it) } ?: "nothing"

    private fun promptName(prompt: ActivePrompt): String = typeName(prompt.type)

    private fun typeName(type: GREMessageType): String = type.name.replace(ENUM_TAG_SUFFIX, "")

    companion object {
        /** Plays offered more than once with one identity, as `<action type> ability <ability grpId>`. */
        internal fun duplicateOfferKeys(actions: List<Action>): Set<String> =
            actions
                .filter { it.isPlay() }
                .groupBy { listOf(it.actionType, it.instanceId, it.grpId, it.abilityGrpId, it.alternativeGrpId, it.uniqueAbilityId) }
                .filterValues { it.size > 1 }
                .values
                .map { "${it.first().actionType.name.substringBefore('_')} ability ${it.first().abilityGrpId}" }
                .toSet()

        /** The request's own contents, without the ids that change each time it is sent. */
        private fun contentFingerprint(prompt: ActivePrompt): String =
            "${prompt.type}:" +
                prompt.msg
                    .toBuilder()
                    .clearMsgId()
                    .clearGameStateId()
                    .build()
                    .toByteString()
                    .hashCode()

        const val MAX_STEPS = 120
        private const val SEAT = 1
        private const val MAX_IDLE = 2
        private val ENUM_TAG_SUFFIX = Regex("_[a-f0-9]{4}$")

        /** Prompt families the greedy policy answers from the request alone. */
        val ANSWERABLE =
            setOf(
                GREMessageType.SelectTargetsReq_695e,
                GREMessageType.SelectNreq,
                GREMessageType.OrderReq_695e,
                GREMessageType.DistributionReq_695e,
                GREMessageType.SearchReq_695e,
                GREMessageType.SearchFromGroupsReq_695e,
                GREMessageType.SelectReplacementReq_695e,
                GREMessageType.PayCostsReq_695e,
                GREMessageType.GroupReq_695e,
                GREMessageType.CastingTimeOptionsReq_695e,
                GREMessageType.OptionalActionMessage_695e,
                GREMessageType.NumericInputReq_695e,
                GREMessageType.StringInputReq_695e,
                GREMessageType.AssignDamageReq_695e,
            )
    }
}

/**
 * Judges a request before the policy answers it: a family outside
 * [PlayThroughDriver.ANSWERABLE] has no request-only answer, and a request asked
 * again unchanged [maxRepeats] times straight after its answer was rejected. A
 * priority window answered in between starts the count over.
 */
internal class RequestJudge(
    private val maxRepeats: Int = 2,
) {
    private var lastAnswered: String? = null
    private var repeats = 0

    fun windowAnswered() {
        lastAnswered = null
        repeats = 0
    }

    /** [fingerprint] is the request's own contents; [name] names its family in a failure. */
    fun judge(
        type: GREMessageType,
        fingerprint: String,
        name: String,
    ): PlayThroughDriver.Failure? {
        if (type !in PlayThroughDriver.ANSWERABLE) return PlayThroughDriver.Failure(CardPoolPlayProbe.Kind.Unanswerable, name)
        repeats = if (fingerprint == lastAnswered) repeats + 1 else 0
        if (repeats >= maxRepeats) return PlayThroughDriver.Failure(CardPoolPlayProbe.Kind.Rejected, name)
        lastAnswered = fingerprint
        return null
    }
}

/** What a client sees of the game: objects, zones and players. */
internal data class ClientView(
    val objects: Map<Int, GameObjectInfo>,
    val zones: Map<Int, ZoneInfo>,
    val players: Map<Int, PlayerInfo>,
) {
    /** Objects in [after] that are new, or whose card or abilities changed, since this view. */
    fun newOrChangedObjects(after: ClientView): Set<Int> =
        after.objects
            .filter { (id, obj) ->
                val old = objects[id]
                old == null || old.grpId != obj.grpId || old.uniqueAbilitiesList != obj.uniqueAbilitiesList
            }.keys

    /** The player's floating mana. */
    fun manaPool(): List<ManaInfo> = players.values.filter { it.systemSeatNumber == 1 }.flatMap { it.manaPoolList }

    fun isOnBattlefield(instanceId: Int): Boolean =
        zones.values.any { it.type == ZoneType.Battlefield && instanceId in it.objectInstanceIdsList }

    companion object {
        fun capture(accumulator: leyline.tooling.headless.ClientAccumulator): ClientView =
            ClientView(accumulator.objects.toMap(), accumulator.zones.toMap(), accumulator.players.toMap())
    }
}
