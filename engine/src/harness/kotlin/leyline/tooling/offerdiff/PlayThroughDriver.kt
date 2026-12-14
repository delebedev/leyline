package leyline.tooling.offerdiff

import forge.game.ability.ApiType
import forge.game.card.CardUtil
import forge.game.cost.CostTap
import leyline.bridge.handoff.PlayerAction
import leyline.bridge.types.SeatId
import leyline.copilot.SimDecision
import leyline.tooling.headless.MatchFlowHarness
import leyline.tooling.offerdiff.CardPoolPlayProbe.Companion.isPlay
import leyline.tooling.simclient.ActionAttemptLedger
import leyline.tooling.simclient.ActivePrompt
import leyline.tooling.simclient.SimDecisionSubmitter
import leyline.tooling.simclient.SimPromptLedger
import leyline.tooling.simclient.SimPromptResponse
import leyline.tooling.simclient.SimPromptResponseValue
import leyline.tooling.simclient.SimSubmitResult
import leyline.tooling.simclient.aarActions
import leyline.tooling.simclient.auditDigest
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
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
 * Answers come from [PlayThroughPolicy], built on the simclient greedy policy,
 * whose answers for every prompt family below read only the request and the
 * client's own view of the game, and take the first legal option; a retry's
 * variant takes another legal one. [RequestJudge] may decline a yes/no request
 * that was accepted often enough this step. The driver never reads Forge or
 * bridge state to build an answer: a prompt of a family outside [ANSWERABLE] is
 * a failure, as is a request that keeps coming back unchanged after its answer
 * ([RequestJudge]). The verifier checks the resolved outcome and the expected
 * output of a mana ability against Forge, independently of the client's answers.
 */
internal class PlayThroughDriver(
    private val harness: MatchFlowHarness,
    private val maxSteps: Int = MAX_STEPS,
    /** Which legal answers to take; see [PlayThroughPolicy]. */
    variant: Int = 0,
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
    private val policy = PlayThroughPolicy(harness, variant)
    private var fallback: Throwable? = null
    private val submitter = SimDecisionSubmitter(harness) { fallback = it }
    private val judge = RequestJudge()
    private val attempts = ActionAttemptLedger { runCatching { harness.turn() }.getOrNull() }
    private val answers = mutableListOf<String>()

    // Held from the start: the bridge drops its game once the game ends.
    private val player = runCatching { harness.bridge.getPlayer(SeatId(SEAT)) }.getOrNull()
    private val opponent = runCatching { harness.bridge.getPlayer(SeatId(OPPONENT)) }.getOrNull()

    /** Whether any answer differed from the first legal one; see [PlayThroughPolicy.varied]. */
    val varied: Boolean get() = policy.varied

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
        judge.stepStarted()
        val sent = harness.allMessages.size
        val expectsTapOnly = expectsTapOnly(action)
        harness.submitAction(action)
        val failure =
            settle(startTurn)
                ?: noChange(action, first, before, ClientView.capture(harness.accumulator), expectsTapOnly)
                    .takeUnless { !expectsTapOnly && countersChanged(sent) }
        return StepResult(failure, before)
    }

    /** Verify zero output against the exact offered Forge ability, before paying its tap cost. */
    private fun expectsTapOnly(action: Action): Boolean {
        if (action.actionType != ActionType.ActivateMana ||
            action.manaPaymentOptionsCount != 0 ||
            action.manaSelectionsCount != 0 ||
            action.isBatchable
        ) {
            return false
        }
        val pending = harness.bridge.actionBridge(SeatId(SEAT)).getPending() ?: return false
        val runtime = harness.bridge.cutCoordinator.actions
        val offers = runtime.actionOffersForTest(pending.actionId)
        val command = offers.singleOrNull { it.action == action }?.command
        val ability = (command as? PlayerAction.ActivateMana)?.ability ?: return false
        return ability.api == ApiType.ManaReflected &&
            ability.getParam("ReflectProperty") == "Is" &&
            ability.payCosts.costParts.singleOrNull() is CostTap &&
            ability.subAbility == null &&
            ability.additionalAbilities.isEmpty() &&
            ability.additionalAbilityLists.isEmpty() &&
            CardUtil.getReflectableManaColors(ability).isEmpty()
    }

    /**
     * Counters are not part of [ClientView]: the client learns of a change from
     * the counter annotations of the messages sent since [sent].
     */
    private fun countersChanged(sent: Int): Boolean =
        harness.allMessages
            .drop(sent)
            .filter { it.hasGameStateMessage() }
            .flatMap { it.gameStateMessage.annotationsList }
            .any { annotation -> annotation.typeList.any { it == AnnotationType.CounterAdded || it == AnnotationType.CounterRemoved } }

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
            if (harness.isGameOver()) return gameOver()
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
            if (prompt.type == GREMessageType.IntermissionReq_695e) return gameOver()
            if (prompt.type == GREMessageType.ActionsAvailableReq_695e) {
                recordDuplicates(prompt.aarActions())
                if (stackEmpty() && (settled == null || settled(turn))) return null
            }
            answer(prompt)?.let { return it }
        }
        return Failure(CardPoolPlayProbe.Kind.Stall, "step limit at ${lastMessageType()}")
    }

    /**
     * The game ended: a failure unless the opponent lost and the player did not. A play that wins by its own
     * effect, such as a player losing or drawing from an empty library, has
     * settled with nothing left to check.
     */
    private fun gameOver(): Failure? =
        Failure(CardPoolPlayProbe.Kind.GameOver).takeUnless {
            opponent?.hasLost() == true &&
                player?.hasLost() == false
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
                else -> null
            }
        if (decision != null) {
            ledger.markHandled(prompt)
            submitter.submit(SimPromptResponseValue.Decision(decision))
            return null
        }
        val fingerprint = contentFingerprint(prompt)
        judge.judge(prompt.type, fingerprint, promptName(prompt))?.let { return it }
        val response =
            if (prompt.type == GREMessageType.OptionalActionMessage_695e && !judge.accepts(fingerprint)) {
                SimPromptResponse(SimDecision.OptionalAction(false))
            } else {
                policy.respondToPrompt(prompt, attempts)
            }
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
        /** A zero-output mana activation must visibly tap its source. Other first mana plays must produce mana. */
        internal fun noChange(
            action: Action,
            first: Boolean,
            before: ClientView,
            after: ClientView,
            expectsTapOnly: Boolean,
        ): Failure? {
            if (expectsTapOnly) {
                val source = action.instanceId
                val newlyTapped = before.objects[source]?.isTapped == false && after.objects[source]?.isTapped == true
                if (!newlyTapped) return Failure(CardPoolPlayProbe.Kind.NoChange, "source did not tap")
                val addedUnexpectedMana = after.manaPool() != before.manaPool()
                return Failure(CardPoolPlayProbe.Kind.NoChange, "unexpected mana").takeIf { addedUnexpectedMana }
            }
            if (after == before) return Failure(CardPoolPlayProbe.Kind.NoChange)
            val addedMana = after.manaPool().size > before.manaPool().size
            return Failure(CardPoolPlayProbe.Kind.NoChange, "no mana").takeIf {
                first && action.actionType == ActionType.ActivateMana && !addedMana
            }
        }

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
        private const val OPPONENT = 2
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
 * priority window answered in between starts the count over. One effect may ask
 * the same question several times in a row, such as a colour for each mana of
 * "any combination of colors", so the count allows a few.
 *
 * A yes/no request is never rejected: yes is always legal. Within one step it is
 * accepted [maxYes] times, and yes/no requests together [maxYesInStep] times, and
 * then declined ([accepts]), which ends a legal loop such as "you may repeat this
 * process" or a copy that may copy itself. Asked again after it was declined, it
 * is [CardPoolPlayProbe.Kind.Repeated].
 */
internal class RequestJudge(
    private val maxRepeats: Int = 8,
    private val maxYes: Int = 3,
    private val maxYesInStep: Int = 12,
) {
    private var lastAnswered: String? = null
    private var repeats = 0
    private val yeses = mutableMapOf<String, Int>()
    private val declined = mutableSetOf<String>()

    fun windowAnswered() {
        lastAnswered = null
        repeats = 0
    }

    /** A new step starts: its yes/no requests are counted afresh. */
    fun stepStarted() {
        yeses.clear()
        declined.clear()
    }

    /** [fingerprint] is the request's own contents; [name] names its family in a failure. */
    fun judge(
        type: GREMessageType,
        fingerprint: String,
        name: String,
    ): PlayThroughDriver.Failure? {
        if (type !in PlayThroughDriver.ANSWERABLE) return PlayThroughDriver.Failure(CardPoolPlayProbe.Kind.Unanswerable, name)
        if (type == GREMessageType.OptionalActionMessage_695e) {
            return PlayThroughDriver.Failure(CardPoolPlayProbe.Kind.Repeated, name).takeIf { fingerprint in declined }
        }
        repeats = if (fingerprint == lastAnswered) repeats + 1 else 0
        if (repeats >= maxRepeats) return PlayThroughDriver.Failure(CardPoolPlayProbe.Kind.Rejected, name)
        lastAnswered = fingerprint
        return null
    }

    /** Whether to accept the yes/no request [fingerprint]: yes until the step's limits are reached. */
    fun accepts(fingerprint: String): Boolean {
        val accepted = yeses.merge(fingerprint, 1, Int::plus)!! <= maxYes && yeses.values.sum() <= maxYesInStep
        if (!accepted) declined += fingerprint
        return accepted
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
