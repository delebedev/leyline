package leyline.tooling.parity

import leyline.config.CostChoicePresentation
import leyline.config.EngineSettings
import leyline.config.RuntimeMatchConfig
import leyline.domain.deck.DeckSource
import leyline.domain.service.MatchCoordinator
import leyline.game.data.CardRepository
import leyline.match.InProcessMatchRuntime
import leyline.match.MatchRuntimeLaunch
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AuthenticateRequest
import wotc.mtgo.gre.external.messaging.Messages.CancelActionReq
import wotc.mtgo.gre.external.messaging.Messages.ClientMessageType
import wotc.mtgo.gre.external.messaging.Messages.ClientToGREMessage
import wotc.mtgo.gre.external.messaging.Messages.ClientToMatchDoorConnectRequest
import wotc.mtgo.gre.external.messaging.Messages.ClientToMatchServiceMessage
import wotc.mtgo.gre.external.messaging.Messages.ClientToMatchServiceMessageType
import wotc.mtgo.gre.external.messaging.Messages.DamageRecType
import wotc.mtgo.gre.external.messaging.Messages.DamageRecipient
import wotc.mtgo.gre.external.messaging.Messages.DeclareAttackersResp
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.MatchGameRoomStateType
import wotc.mtgo.gre.external.messaging.Messages.MatchServiceToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.MulliganOption
import wotc.mtgo.gre.external.messaging.Messages.MulliganResp
import wotc.mtgo.gre.external.messaging.Messages.OptionResponse
import wotc.mtgo.gre.external.messaging.Messages.OptionalResp
import wotc.mtgo.gre.external.messaging.Messages.PerformActionResp
import wotc.mtgo.gre.external.messaging.Messages.SelectAction
import wotc.mtgo.gre.external.messaging.Messages.SelectNResp
import wotc.mtgo.gre.external.messaging.Messages.SelectTargetsResp
import wotc.mtgo.gre.external.messaging.Messages.Target
import wotc.mtgo.gre.external.messaging.Messages.TargetSelection
import java.io.File

/** One fixed-seed game: decks by `data/decks` basename, or a puzzle from `data/puzzles`. */
data class ParityGame(
    val name: String,
    val seed: Long,
    val deck1: String? = null,
    val deck2: String? = null,
    val variant: String? = null,
    val puzzle: String? = null,
    val spectator: Boolean = false,
)

/** Frames one game emitted, and how it ended. */
class ParityRun(
    val frames: List<ByteArray>,
    val outcome: String,
)

/**
 * Plays [ParityGame]s through [InProcessMatchRuntime] the way an embedding host
 * does: serialized client messages in, serialized frames out. The human seat is
 * [ScriptedSeat], which decides from the frames alone; seat 2, and both seats of
 * a spectator game, are Forge AI. Every wall-clock limit that could change a
 * decision is raised past the length of a game.
 */
class ParityGames(
    private val cards: CardRepository,
    private val contentRoot: File,
) {
    fun play(game: ParityGame): ParityRun {
        val frames = FrameLog()
        val runtime =
            InProcessMatchRuntime(
                EngineSettings(
                    seed = game.seed,
                    aiSpeed = 0.0,
                    promptFailsafeMs = null,
                    bridgeTimeoutMs = null,
                    aiTurnWaitMs = LONG_WAIT_MS,
                    mulliganWaitMs = LONG_WAIT_MS,
                    aiTimeoutSeconds = AI_TIMEOUT_SECONDS,
                    dieRollWinner = 1,
                    costChoicePresentation = CostChoicePresentation.ForgeText,
                ),
                MatchCoordinator.NOOP,
                cards,
                File(contentRoot, "data/puzzles"),
            )
        val matchId = "parity-${game.name}"
        val handle =
            runtime.launch(
                MatchRuntimeLaunch(
                    RuntimeMatchConfig(
                        matchId = matchId,
                        seat1 = game.deck1?.let(::deck),
                        seat2 = game.deck2?.let(::deck),
                        gameVariant = game.variant,
                        seed = game.seed,
                        puzzle = game.puzzle,
                        spectatorMode = game.spectator,
                    ),
                    onFrame = frames::add,
                    onClosed = frames::close,
                ),
            )
        var outcome = "completed"
        try {
            handle.receive(authenticate())
            handle.receive(connect(matchId))
            val seat = ScriptedSeat()
            var answers = 0
            while (true) {
                var reply: ClientToGREMessage? = null
                val progressed =
                    frames.await(LONG_WAIT_MS) {
                        completed(it) || seat.next(it)?.also { answer -> reply = answer } != null
                    }
                if (!progressed) {
                    outcome = "stalled after ${frames.size()} frames"
                    break
                }
                if (completed(frames.snapshot())) break
                if (++answers > MAX_ANSWERS) {
                    outcome = "answer cap"
                    handle.receive(
                        gre(
                            ClientToGREMessage
                                .newBuilder()
                                .setSystemSeatId(1)
                                .setType(ClientMessageType.ConcedeReq_097b)
                                .build(),
                        ),
                    )
                    continue
                }
                handle.receive(gre(reply!!))
            }
        } finally {
            handle.close()
        }
        return ParityRun(frames.snapshot(), outcome)
    }

    private fun deck(basename: String) = DeckSource.ForgeText(File(contentRoot, "data/decks/$basename.txt").readText())

    private fun completed(frames: List<ByteArray>): Boolean {
        val last = frames.lastOrNull() ?: return false
        val message = MatchServiceToClientMessage.parseFrom(last)
        return message.hasMatchGameRoomStateChangedEvent() &&
            message.matchGameRoomStateChangedEvent.gameRoomInfo.stateType == MatchGameRoomStateType.MatchCompleted
    }

    private fun authenticate(): ByteArray =
        ClientToMatchServiceMessage
            .newBuilder()
            .setClientToMatchServiceMessageType(ClientToMatchServiceMessageType.AuthenticateRequest_f487)
            .setPayload(
                AuthenticateRequest
                    .newBuilder()
                    .setClientId("parity")
                    .build()
                    .toByteString(),
            ).build()
            .toByteArray()

    private fun connect(matchId: String): ByteArray =
        ClientToMatchServiceMessage
            .newBuilder()
            .setClientToMatchServiceMessageType(ClientToMatchServiceMessageType.ClientToMatchDoorConnectRequest_f487)
            .setPayload(
                ClientToMatchDoorConnectRequest
                    .newBuilder()
                    .setMatchId(matchId)
                    .setClientToGreMessageBytes(
                        ClientToGREMessage
                            .newBuilder()
                            .setSystemSeatId(1)
                            .setType(ClientMessageType.ConnectReq_097b)
                            .build()
                            .toByteString(),
                    ).build()
                    .toByteString(),
            ).build()
            .toByteArray()

    private fun gre(message: ClientToGREMessage): ByteArray =
        ClientToMatchServiceMessage
            .newBuilder()
            .setClientToMatchServiceMessageType(ClientToMatchServiceMessageType.ClientToGremessage)
            .setPayload(message.toByteString())
            .build()
            .toByteArray()

    private companion object {
        const val LONG_WAIT_MS = 600_000L
        const val AI_TIMEOUT_SECONDS = 600
        const val MAX_ANSWERS = 3000
    }
}

/** Frames as the runtime emits them, with a monitor the driver waits on. */
private class FrameLog {
    private val lock = Object()
    private val frames = ArrayList<ByteArray>()
    private var closed = false

    fun add(frame: ByteArray) =
        synchronized(lock) {
            frames.add(frame)
            lock.notifyAll()
        }

    fun close() =
        synchronized(lock) {
            closed = true
            lock.notifyAll()
        }

    fun size(): Int = synchronized(lock) { frames.size }

    fun snapshot(): List<ByteArray> = synchronized(lock) { ArrayList(frames) }

    /** Waits until [ready] holds for the frames so far, the runtime closes, or [ms] pass. */
    fun await(
        ms: Long,
        ready: (List<ByteArray>) -> Boolean,
    ): Boolean {
        val deadline = System.currentTimeMillis() + ms
        synchronized(lock) {
            while (!ready(frames)) {
                val left = deadline - System.currentTimeMillis()
                if (closed || left <= 0) return false
                lock.wait(left)
            }
            return true
        }
    }
}

/**
 * A deterministic human seat that reads only emitted frames: keep the opening
 * hand, play the first land, cast the first castable spell, attack with
 * everything, never block, pick the first legal choice elsewhere, and back out
 * of casts whose costs or targets it cannot complete.
 */
internal class ScriptedSeat {
    private var parsed = 0
    private var latest: GREToClientMessage? = null
    private var answered = -1
    private val backedOut = HashSet<Int>()
    private var lastCast = 0
    private var lastPrompt: GREMessageType? = null

    fun next(frames: List<ByteArray>): ClientToGREMessage? {
        while (parsed < frames.size) {
            val message = MatchServiceToClientMessage.parseFrom(frames[parsed++])
            for (gre in message.greToClientEvent.greToClientMessagesList) {
                if (gre.type in PROMPTS && (gre.systemSeatIdsCount == 0 || 1 in gre.systemSeatIdsList)) latest = gre
            }
        }
        val prompt = latest ?: return null
        if (prompt.msgId <= answered) return null
        answered = prompt.msgId
        return decide(prompt).also { lastPrompt = prompt.type }
    }

    private fun reply(
        prompt: GREToClientMessage,
        type: ClientMessageType,
    ) = ClientToGREMessage
        .newBuilder()
        .setSystemSeatId(1)
        .setType(type)
        .setGameStateId(prompt.gameStateId)
        .setRespId(prompt.msgId)

    private fun backOut(prompt: GREToClientMessage): ClientToGREMessage {
        backedOut.add(lastCast)
        return reply(prompt, ClientMessageType.CancelActionReq_097b).setCancelActionReq(CancelActionReq.newBuilder()).build()
    }

    @Suppress("CyclomaticComplexMethod")
    private fun decide(prompt: GREToClientMessage): ClientToGREMessage =
        when (prompt.type) {
            GREMessageType.MulliganReq_aa0d ->
                reply(prompt, ClientMessageType.MulliganResp_097b)
                    .setMulliganResp(MulliganResp.newBuilder().setDecision(MulliganOption.AcceptHand))
                    .build()
            GREMessageType.ActionsAvailableReq_695e -> {
                val actions = prompt.actionsAvailableReq.actionsList
                val land = actions.firstOrNull { it.actionType == ActionType.Play_add3 }
                val cast = actions.firstOrNull { it.actionType == ActionType.Cast && it.grpId !in backedOut }
                val pass = actions.firstOrNull { it.actionType == ActionType.Pass } ?: actions.first()
                val pick =
                    when {
                        land != null -> land
                        cast != null -> cast.also { lastCast = it.grpId }
                        else -> pass.also { backedOut.clear() }
                    }
                reply(
                    prompt,
                    ClientMessageType.PerformActionResp_097b,
                ).setPerformActionResp(PerformActionResp.newBuilder().addActions(pick)).build()
            }
            GREMessageType.DeclareAttackersReq_695e ->
                if (lastPrompt == GREMessageType.DeclareAttackersReq_695e) {
                    reply(prompt, ClientMessageType.SubmitAttackersReq).build()
                } else {
                    reply(prompt, ClientMessageType.DeclareAttackersResp_097b)
                        .setDeclareAttackersResp(
                            DeclareAttackersResp
                                .newBuilder()
                                .setAutoDeclare(true)
                                .setAutoDeclareDamageRecipient(
                                    DamageRecipient.newBuilder().setType(DamageRecType.Player_a0e5).setPlayerSystemSeatId(2),
                                ),
                        ).build()
                }
            GREMessageType.DeclareBlockersReq_695e -> reply(prompt, ClientMessageType.SubmitBlockersReq).build()
            GREMessageType.SelectNreq ->
                reply(prompt, ClientMessageType.SelectNresp)
                    .setSelectNResp(SelectNResp.newBuilder().addAllIds(prompt.selectNReq.idsList.take(maxOf(prompt.selectNReq.minSel, 0))))
                    .build()
            GREMessageType.OptionalActionMessage_695e ->
                reply(
                    prompt,
                    ClientMessageType.OptionalActionResp,
                ).setOptionalResp(OptionalResp.newBuilder().setResponse(OptionResponse.CancelNo)).build()
            GREMessageType.SelectTargetsReq_695e -> targets(prompt)
            GREMessageType.PayCostsReq_695e, GREMessageType.CastingTimeOptionsReq_695e -> backOut(prompt)
            else -> reply(prompt, ClientMessageType.ConcedeReq_097b).build()
        }

    private fun targets(prompt: GREToClientMessage): ClientToGREMessage {
        val select = SelectAction.Select_a1ad
        val groups = prompt.selectTargetsReq.targetsList
        val open =
            groups.firstOrNull {
                it.selectedTargets < maxOf(it.minTargets, 1) &&
                    it.targetsList.any { t ->
                        t.legalAction == select
                    }
            }
        if (open == null) {
            return if (groups.any { it.selectedTargets < it.minTargets }) {
                backOut(
                    prompt,
                )
            } else {
                reply(prompt, ClientMessageType.SubmitTargetsReq).build()
            }
        }
        val target = open.targetsList.first { it.legalAction == select }
        return reply(prompt, ClientMessageType.SelectTargetsResp_097b)
            .setSelectTargetsResp(
                SelectTargetsResp.newBuilder().setTarget(
                    TargetSelection
                        .newBuilder()
                        .setTargetIdx(open.targetIdx)
                        .addTargets(Target.newBuilder().setTargetInstanceId(target.targetInstanceId).setLegalAction(select)),
                ),
            ).build()
    }

    private companion object {
        val PROMPTS =
            setOf(
                GREMessageType.MulliganReq_aa0d,
                GREMessageType.ActionsAvailableReq_695e,
                GREMessageType.DeclareAttackersReq_695e,
                GREMessageType.DeclareBlockersReq_695e,
                GREMessageType.SelectTargetsReq_695e,
                GREMessageType.SelectNreq,
                GREMessageType.PayCostsReq_695e,
                GREMessageType.OptionalActionMessage_695e,
                GREMessageType.CastingTimeOptionsReq_695e,
                GREMessageType.SearchReq_695e,
                GREMessageType.PromptReq,
                GREMessageType.GroupReq_695e,
                GREMessageType.OrderReq_695e,
                GREMessageType.AssignDamageReq_695e,
                GREMessageType.DistributionReq_695e,
                GREMessageType.NumericInputReq_695e,
                GREMessageType.SelectReplacementReq_695e,
                GREMessageType.ChooseStartingPlayerReq_695e,
            )
    }
}
