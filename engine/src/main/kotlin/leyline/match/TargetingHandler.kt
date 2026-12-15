package leyline.match

import leyline.DevCheck
import leyline.bridge.coord.TargetingCommand
import leyline.bridge.handoff.InteractivePromptBridge
import leyline.bridge.handoff.PromptSideEffect
import leyline.bridge.handoff.TargetToggleValue
import leyline.bridge.handoff.TargetingCommandReceipt
import org.slf4j.LoggerFactory
import wotc.mtgo.gre.external.messaging.Messages.*

/**
 * Handles targeting-related client messages.
 *
 * The interaction owner checks the connected seat and request when it accepts the command.
 */
class TargetingHandler(
    private val sink: GreMessageSink,
    private val counters: SessionCounters,
    private val ctx: SessionContext,
    private val matchId: String,
) {
    companion object {
        /** Stash optional cost indices after client response — writes to journal only. */
        fun stashOptionalCostIndices(
            prompt: InteractivePromptBridge,
            indices: List<Int>,
        ) {
            prompt.journal.record(PromptSideEffect.OptionalCostStash(indices))
        }
    }

    private val log = LoggerFactory.getLogger(TargetingHandler::class.java)
    private val manaSourcePaymentHandler = ManaSourcePaymentHandler(sink, counters, ctx)
    private val deferredCastCostInteractionHandler =
        DeferredCastCostInteractionHandler(
            sink = sink,
            counters = counters,
            ctx = ctx,
            matchId = matchId,
        )

    /** Clear targeting state for puzzle hot-swap. */
    fun reset() {
        ctx.bridge.cutCoordinator
            .deferredCast
            .discard()
    }

    /** Real targets and entity-cost choices share the same two-phase request owner. */
    internal fun onTargetResponse(message: ClientToGREMessage): HandlerResult {
        val targeting =
            ctx.bridge.cutCoordinator
                .promptRuntimes(ctx.seatId)
                .targeting
        val id = targeting.current()?.interactionId ?: return HandlerResult.NotHandled
        val command =
            when (message.type) {
                ClientMessageType.SelectTargetsResp_097b -> {
                    val group = message.selectTargetsResp.target
                    val toggles = group.targetsList.map { TargetToggleValue(it.targetInstanceId, it.legalAction != SelectAction.Unselect) }
                    TargetingCommand.Toggle(id, message.gameStateId, group.targetIdx, toggles)
                }
                ClientMessageType.SubmitTargetsReq -> TargetingCommand.Submit(id, message.gameStateId)
                ClientMessageType.CancelActionReq_097b -> TargetingCommand.Cancel(id, message.gameStateId)
                else -> return HandlerResult.NotHandled
            }
        val receipt = targeting.submitClientCommand(counters.seatId, message.respId, command) ?: return HandlerResult.NotHandled
        return deliverTargetingReceipt(receipt)
    }

    internal fun onEffectCost(greMsg: ClientToGREMessage): HandlerResult {
        val payment = manaSourcePaymentHandler.tryHandleEffectCost(greMsg)
        if (payment != HandlerResult.NotHandled) return payment
        log.warn("TargetingHandler: EffectCostResp did not match a coordinator-owned window")
        DevCheck.failOnAutoPass { "EffectCostResp but no coordinator-owned window" }
        return HandlerResult.NotHandled
    }

    /**
     * Native PayCostsReq mana-payment UIs answer through PerformActionResp.
     * Waterbend reducer clicks are MakePayment actions; the Done button is Pass.
     */
    internal fun tryHandlePayCostsPerformAction(greMsg: ClientToGREMessage): HandlerResult =
        manaSourcePaymentHandler.tryHandlePerformAction(greMsg)

    /** PerformAutoTapActionsResp: the client's auto-pay button in a native mana-payment UI. */
    internal fun onAutoTapActions(greMsg: ClientToGREMessage): HandlerResult {
        val payment = manaSourcePaymentHandler.tryHandleAutoTap(greMsg)
        if (payment != HandlerResult.NotHandled) return payment
        log.warn("TargetingHandler: PerformAutoTapActionsResp did not match a coordinator-owned window")
        DevCheck.failOnAutoPass { "PerformAutoTapActionsResp but no coordinator-owned window" }
        return HandlerResult.NotHandled
    }

    /**
     * Handle CancelActionReq: player backed out of targeting (cancel spell cast).
     *
     * Submits an empty target list to the pending prompt. The engine interprets
     * empty indices as "no targets chosen" → `TargetSelectionResult(false, false)`
     * → spell targeting fails → engine unwinds the cast (removes from stack,
     * returns mana). We then resend the game state so the client sees the
     * board return to pre-cast state with available actions.
     *
     * A triggered ability's targeting window publishes `allowCancel=No`; a cancel
     * against it is ignored and the prompt stays pending.
     */
    internal fun onCancelAction(greMsg: ClientToGREMessage): HandlerResult {
        val bridge = ctx.bridge
        if (bridge.cutCoordinator.deferredCast.hasPrompt(ctx.seatId)) {
            return cancelDeferredCast(greMsg.gameStateId)
        }

        if (bridge.cutCoordinator
                .promptRuntimes(ctx.seatId)
                .targeting
                .current() != null
        ) {
            val result = onTargetResponse(greMsg)
            return if (result == HandlerResult.NotHandled) HandlerResult.Waiting else result
        }

        val payment = manaSourcePaymentHandler.tryHandleCancel(greMsg)
        if (payment != HandlerResult.NotHandled) return payment

        log.warn("TargetingHandler: CancelActionReq but no coordinator-owned window")
        DevCheck.failOnAutoPass { "CancelActionReq but no coordinator-owned window" }
        return HandlerResult.NotHandled
    }

    private fun cancelDeferredCast(gameStateId: Int): HandlerResult {
        val deferredCast = ctx.bridge.cutCoordinator.deferredCast
        if (!deferredCast.cancel(gameStateId)) {
            log.warn("TargetingHandler: CancelActionReq did not match current deferred cast window")
            return HandlerResult.Waiting
        }
        log.info("TargetingHandler: CancelActionReq — cancelling deferred cast before engine submit")
        return HandlerResult.Resume
    }

    private fun deliverTargetingReceipt(receipt: TargetingCommandReceipt): HandlerResult {
        val bridge = ctx.bridge
        receipt.deliveryToken?.let { deliveryToken ->
            val batches = bridge.cutCoordinator.drain(counters.seatId)
            try {
                batches.forEach(sink::sendBundledGRE)
            } catch (ex: Exception) {
                bridge.cutCoordinator.failDelivery(ex)
            }
            check(
                bridge.cutCoordinator
                    .promptRuntimes(ctx.seatId)
                    .targeting
                    .acknowledgeDelivery(receipt.interactionId, deliveryToken),
            ) {
                "Targeting delivery acknowledgement was stale"
            }
        }
        return if (receipt.engineWillResume) HandlerResult.Resume else HandlerResult.Waiting
    }

    // --- Helpers ---

    /**
     * Handle CastingTimeOptionsResp: dispatches to modal or kicker/optional cost handler.
     */
    internal fun onCastingTimeOptions(greMsg: ClientToGREMessage): HandlerResult =
        deferredCastCostInteractionHandler.onCastingTimeOptions(greMsg)

    internal fun checkHybridManaTypeOptions(actionClaim: leyline.bridge.coord.MatchActionWindowRuntime.ActionClaim): Boolean =
        deferredCastCostInteractionHandler.checkHybridManaTypeOptions(actionClaim)

    /**
     * Check if a Cast action targets a card with optional costs (kicker, buyback, etc.).
     * If yes, sends CastingTimeOptionsReq to client and returns true (caller should NOT submit to engine).
     * If no, returns false (caller should proceed normally).
     */
    internal fun checkOptionalCosts(
        actionClaim: leyline.bridge.coord.MatchActionWindowRuntime.ActionClaim,
        preserveHybridStash: Boolean = false,
    ): Boolean =
        deferredCastCostInteractionHandler.checkOptionalCosts(
            actionClaim = actionClaim,
            preserveHybridStash = preserveHybridStash,
        )

    internal fun checkAlternateAdditionalCostChoice(actionClaim: leyline.bridge.coord.MatchActionWindowRuntime.ActionClaim): Boolean =
        deferredCastCostInteractionHandler.checkAlternateAdditionalCostChoice(actionClaim)
}
