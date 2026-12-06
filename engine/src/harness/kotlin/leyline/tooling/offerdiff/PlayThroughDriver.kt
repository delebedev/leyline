package leyline.tooling.offerdiff

import leyline.copilot.SimDecision
import leyline.tooling.headless.MatchFlowHarness
import leyline.tooling.simclient.ActionAttemptLedger
import leyline.tooling.simclient.ActivePrompt
import leyline.tooling.simclient.GreedyPromptPolicy
import leyline.tooling.simclient.SimDecisionSubmitter
import leyline.tooling.simclient.SimPromptLedger
import leyline.tooling.simclient.SimPromptResponseValue
import leyline.tooling.simclient.SimSubmitResult
import leyline.tooling.simclient.aarActions
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GameObjectInfo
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
 * prompt that comes back unchanged after its answer.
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
    private val policy = GreedyPromptPolicy(harness)
    private val submitter = SimDecisionSubmitter(harness)
    private val attempts = ActionAttemptLedger { runCatching { harness.turn() }.getOrNull() }

    /** The actions of the priority window the driver stands in, or none when it stands elsewhere. */
    fun windowActions(): List<Action> =
        ledger
            .activePrompt()
            ?.takeIf { it.type == GREMessageType.ActionsAvailableReq_695e }
            ?.aarActions()
            .orEmpty()

    /** Submits [action] from the current priority window and settles it. */
    fun take(action: Action): StepResult {
        val before = ClientView.capture(harness.accumulator)
        val window = checkNotNull(ledger.activePrompt()) { "no priority window to take a play from" }
        val startTurn = harness.turn()
        ledger.markHandled(window)
        harness.submitAction(action)
        val failure =
            settle(startTurn) ?: Failure(CardPoolPlayProbe.Kind.NoChange).takeIf { ClientView.capture(harness.accumulator) == before }
        return StepResult(failure, before)
    }

    @Suppress("CyclomaticComplexMethod", "ReturnCount")
    private fun settle(startTurn: Int): Failure? {
        var lastAnswered: String? = null
        var repeats = 0
        var idle = 0
        repeat(maxSteps) {
            if (harness.isGameOver()) return Failure(CardPoolPlayProbe.Kind.GameOver)
            // A play that ends the turn has settled; nothing of this turn is left to answer.
            if (harness.turn() != startTurn) return null
            val prompt = ledger.activePrompt()
            if (prompt == null && harness.hasPendingAction()) {
                // The window was answered already and the engine still waits on it: settled when the stack is empty.
                if (stackEmpty()) return null
                submitter.submit(SimPromptResponseValue.Decision(SimDecision.PassPriority))
                return@repeat
            }
            if (prompt == null || (prompt.requiresActionBridge && !harness.hasPendingAction())) {
                prompt?.let { ledger.retire(it, "no-pending") }
                val before = harness.allMessages.size
                harness.awaitNextClientOutput()
                if (harness.allMessages.size == before) idle++ else idle = 0
                if (idle >= MAX_IDLE) return Failure(CardPoolPlayProbe.Kind.Stall, "idle after ${lastMessageType()}")
                return@repeat
            }
            idle = 0
            when (prompt.type) {
                GREMessageType.ActionsAvailableReq_695e -> {
                    if (stackEmpty()) return null
                    ledger.markHandled(prompt)
                    submitter.submit(SimPromptResponseValue.Decision(SimDecision.PassPriority))
                }
                GREMessageType.DeclareAttackersReq_695e -> {
                    ledger.markHandled(prompt)
                    submitter.submit(SimPromptResponseValue.Decision(SimDecision.DeclareAttackers(emptyList())))
                }
                GREMessageType.DeclareBlockersReq_695e -> {
                    ledger.markHandled(prompt)
                    submitter.submit(SimPromptResponseValue.Decision(SimDecision.DeclareNoBlockers))
                }
                GREMessageType.IntermissionReq_695e -> return Failure(CardPoolPlayProbe.Kind.GameOver)
                else -> {
                    if (prompt.type !in ANSWERABLE) return Failure(CardPoolPlayProbe.Kind.Unanswerable, promptName(prompt))
                    val fingerprint = "${prompt.type}:${prompt.fingerprint}"
                    repeats = if (fingerprint == lastAnswered) repeats + 1 else 0
                    if (repeats >= MAX_REPEATS) return Failure(CardPoolPlayProbe.Kind.Rejected, promptName(prompt))
                    lastAnswered = fingerprint
                    val response = policy.respondToPrompt(prompt, attempts)
                    when (submitter.submit(response.value)) {
                        SimSubmitResult.Submitted -> ledger.markHandled(prompt)
                        SimSubmitResult.NoPending -> ledger.retire(prompt, "no-pending")
                        SimSubmitResult.NotSubmitted -> return Failure(CardPoolPlayProbe.Kind.Unanswerable, promptName(prompt))
                    }
                    harness.takeConsumedPromptMsgIds().forEach { ledger.markHandled(it) }
                }
            }
        }
        return Failure(CardPoolPlayProbe.Kind.Stall, "step limit at ${lastMessageType()}")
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
        private const val MAX_STEPS = 60
        private const val MAX_IDLE = 2
        private const val MAX_REPEATS = 2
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

    companion object {
        fun capture(accumulator: leyline.tooling.headless.ClientAccumulator): ClientView =
            ClientView(accumulator.objects.toMap(), accumulator.zones.toMap(), accumulator.players.toMap())
    }
}
