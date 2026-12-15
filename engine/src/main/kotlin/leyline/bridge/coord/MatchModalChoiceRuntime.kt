package leyline.bridge.coord

import forge.game.card.Card
import forge.game.spellability.AbilitySub
import forge.game.spellability.SpellAbility
import leyline.bridge.handoff.ModalChoiceAiContext
import leyline.bridge.handoff.ModalChoiceInteractionResult
import leyline.bridge.handoff.ModalChoiceInteractionRuntime
import leyline.bridge.handoff.ModalChoiceWindowValue
import leyline.bridge.handoff.PromptRequest
import leyline.bridge.handoff.PromptSemantic
import leyline.bridge.handoff.PublishedModalChoiceInteraction
import leyline.bridge.types.SeatId
import leyline.game.PendingPromptCut
import leyline.game.PromptMaterializationDiagnostic
import leyline.game.bundle.LogicalSequencePlanner
import leyline.game.bundle.ModalChoiceWindowMaterializer
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionType
import wotc.mtgo.gre.external.messaging.Messages.ClientMessageType
import wotc.mtgo.gre.external.messaging.Messages.ClientToGREMessage
import wotc.mtgo.gre.external.messaging.Messages.ZoneType
import java.util.concurrent.CompletableFuture

/** Exact Forge-handle modal lifecycle beneath [MatchCutCoordinator]. */
internal class MatchModalChoiceRuntime(
    private val owner: MatchCutCoordinator,
    settled: SettledPromptOwner,
    private val runtimeSeat: SeatId = owner.humanSeat,
) : ModalChoiceInteractionRuntime {
    private data class Window(
        val published: PublishedModalChoiceInteraction,
        val value: ModalChoiceWindowValue,
        override val cut: PendingPromptCut<ModalChoiceWindowValue>,
        val handlesByOptionIndex: Map<Int, AbilitySub>,
        val optionIndexByGrpId: Map<Int, Int>,
        val aiContext: ModalChoiceAiContext,
        override val future: CompletableFuture<ModalChoiceInteractionResult> = CompletableFuture(),
    ) : SettledPromptOwner.Window<ModalChoiceInteractionResult> {
        override val interactionId: String get() = published.interactionId
    }

    private data class CleanupReceipt(
        val sourceInstanceId: Int,
        val cut: PendingPromptCut<ModalChoiceWindowValue>,
    )

    private val slot =
        settled.mount<Window, ModalChoiceInteractionResult>(
            PromptTerminalPriority.ModalChoice,
            publicationFailure = { cause, failed -> owner.failPrompt(cause, failed.cut) },
            owns = { _, message ->
                (
                    message.type == ClientMessageType.CastingTimeOptionsResp_097b &&
                        message.castingTimeOptionsResp.castingTimeOptionResp.castingTimeOptionType ==
                        CastingTimeOptionType.Modal_a7b4
                ) ||
                    message.type == ClientMessageType.CancelActionReq_097b
            },
            admitLocked = ::admitLocked,
            cancelCapable = true,
        )

    override fun identifiesModes(
        possible: List<AbilitySub>,
        sourceCard: Card,
        sourceAbility: SpellAbility,
    ): Boolean = ModalChoiceWindowCapture(owner, runtimeSeat).identifiesModes(possible, sourceCard, sourceAbility)

    override fun mayCancel(
        semantic: PromptSemantic,
        sourceAbility: SpellAbility,
    ): Boolean = ModalChoiceWindowCapture(owner, runtimeSeat).mayCancel(semantic, sourceAbility)

    override fun awaitSelection(
        request: PromptRequest,
        possible: List<AbilitySub>,
        sourceCard: Card,
        sourceAbility: SpellAbility,
        timeoutMs: Long?,
    ): ModalChoiceInteractionResult {
        val initial =
            try {
                ModalChoiceWindowCapture(owner, runtimeSeat).capture(request, possible, sourceCard, sourceAbility)
            } catch (ex: Exception) {
                owner.fail(ex)
            }
        return await(publish(initial), timeoutMs)
    }

    fun current(): PublishedModalChoiceInteraction? = slot.current()?.published

    /** Read-only Forge context for the harness policy; no prompt/session lookup. */
    internal fun aiContext(): ModalChoiceAiContext? =
        synchronized(owner.feedLock) {
            slot.current()?.aiContext
        }

    private fun admitLocked(
        pending: Window,
        message: ClientToGREMessage,
    ): SettledPromptOwner.SlotAdmission<ModalChoiceInteractionResult>? {
        if (!pending.value.allowCancel && message.type == ClientMessageType.CancelActionReq_097b) return null
        val selectedGrpIds =
            if (message.type == ClientMessageType.CancelActionReq_097b) {
                emptyList()
            } else {
                if (!message.castingTimeOptionsResp.castingTimeOptionResp.hasChooseModalResp()) return null
                message.castingTimeOptionsResp.castingTimeOptionResp.chooseModalResp.grpIdsList
            }
        if (message.type != ClientMessageType.CancelActionReq_097b) {
            if (selectedGrpIds.size !in pending.value.min..pending.value.max) return null
            if (!pending.value.allowRepeat && selectedGrpIds.size != selectedGrpIds.distinct().size) return null
        }
        val optionIndices = selectedGrpIds.map { pending.optionIndexByGrpId[it] ?: return null }
        if (pending.value.budget != null && optionIndices.sumOf { pending.value.possible[it].weight } > pending.value.budget) return null
        val receipt = cleanupReceipt(pending, optionIndices)
        return SettledPromptOwner.SlotAdmission(
            ModalChoiceInteractionResult(
                optionIndices = optionIndices,
                handles = optionIndices.map(pending.handlesByOptionIndex::getValue),
                timedOut = false,
                cancelled = message.type == ClientMessageType.CancelActionReq_097b,
            ),
            beforeComplete = { recordSelection(pending, selectedGrpIds) },
            afterEngineResume =
                receipt?.let { unchosen ->
                    { synchronized(owner.feedLock) { queueCleanupLocked(unchosen) } }
                },
        )
    }

    private fun publish(initial: ModalChoiceWindowCapture.Initial): Window =
        slot.publish(
            duplicateMessage = "A ModalChoice interaction is already pending",
            prepare = { interactionId, feed, game, planner ->
                val diagnostic = PromptMaterializationDiagnostic(interactionId, initial.value)
                val preparedViewers =
                    try {
                        feed.builder.prepareModalChoiceWindow(
                            game ?: owner.fail(IllegalStateException("Game unavailable")),
                            planner,
                            initial.value,
                            owner.viewerRoutes(runtimeSeat),
                        )
                    } catch (ex: Exception) {
                        owner.failPrompt(ex, diagnostic = diagnostic)
                    }
                val prepared = preparedViewers.player
                val materialization = prepared.materialization
                val published =
                    PublishedModalChoiceInteraction(
                        interactionId,
                        checkNotNull(materialization.bundle.actionGameStateId),
                        prepared.sourceInstanceId,
                    )
                val exact =
                    PendingPromptCut(
                        interactionId,
                        published.gameStateId,
                        initial.value,
                        materialization.bundle.messages,
                        materialization.transition,
                    )
                val created =
                    Window(
                        published,
                        initial.value,
                        exact,
                        initial.handlesByOptionIndex,
                        initial.value.possible
                            .mapIndexed { index, option -> option.grpId to index }
                            .toMap(),
                        initial.aiContext,
                    )
                SettledPromptOwner.Publication(
                    created,
                    materialization.transition,
                    materialization.closesPlaybackFrame,
                    preparedViewers.viewers.map { PreparedViewerOutput(it.seatId, it.batches) },
                    materialization.correlation,
                )
            },
        )

    private fun await(
        pending: Window,
        timeoutMs: Long?,
    ): ModalChoiceInteractionResult =
        slot.await(
            pending = pending,
            timeoutMs = timeoutMs,
            timeoutException = { error("ModalChoice timeout should complete with a default") },
            beforeTimeoutCompleteLocked = {
                val fallback =
                    if (pending.value.isVote && pending.value.min == 0) emptyList() else listOf(pending.value.defaultOptionIndex)
                val grpIds = fallback.map { pending.value.possible[it].grpId }
                recordSelection(pending, grpIds)
                val receipt = cleanupReceipt(pending, fallback)
                slot.completeLocked(
                    pending,
                    ModalChoiceInteractionResult(
                        optionIndices = fallback,
                        handles = fallback.map(pending.handlesByOptionIndex::getValue),
                        timedOut = true,
                    ),
                )
                receipt?.let(::queueCleanupLocked)
            },
        )

    private fun recordSelection(
        pending: Window,
        selectedGrpIds: List<Int>,
    ) {
        if (!pending.value.isVote && selectedGrpIds.singleOrNull() != null) {
            owner.bridge.recordSelectedModalAbilityGrpId(
                pending.value.rootForgeAbilityId,
                selectedGrpIds.single(),
            )
        }
    }

    /**
     * A trigger whose mode prompt ends with no mode chosen, or an activation
     * cancelled at its mode request, never goes on the stack, so the instance
     * the prompt staged must be retired. A chosen mode
     * keeps that instance through targeting to resolution; nothing to retire.
     */
    private fun cleanupReceipt(
        pending: Window,
        chosenOptionIndices: List<Int>,
    ): CleanupReceipt? =
        CleanupReceipt(pending.published.sourceInstanceId, pending.cut)
            .takeIf { (pending.value.triggered || pending.value.activationModeChoice) && chosenOptionIndices.isEmpty() }

    private fun queueCleanupLocked(receipt: CleanupReceipt) {
        val feed = owner.feed(runtimeSeat)
        val prior = owner.bridge.projectionStateSnapshot()
        val planner = LogicalSequencePlanner(prior.sequence)
        // The stack this seat holds now, which may have gained objects since the mode request.
        val stack =
            prior.viewerCursors[runtimeSeat]
                ?.fullState
                ?.zonesList
                ?.firstOrNull { it.type == ZoneType.Stack }
                ?.objectInstanceIdsList
                .orEmpty()
        val cleanup =
            ModalChoiceWindowMaterializer(
                runtimeSeat.value,
            ).retireUnchosen(planner, receipt.sourceInstanceId, stack)
        try {
            owner.cutInstaller.install(
                feed,
                PreparedCut.prepare(prior, planner, listOf(cleanup), projection = null, closesPlaybackFrame = false),
                onFailure = { ex -> owner.failPrompt(ex, pending = receipt.cut) },
            )
        } catch (ex: Exception) {
            owner.failPrompt(ex, pending = receipt.cut)
        }
    }
}
