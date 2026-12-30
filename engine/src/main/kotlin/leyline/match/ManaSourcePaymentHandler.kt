package leyline.match

import leyline.bridge.coord.selectedManaColor
import leyline.bridge.handoff.ManaSourcePaymentCommandReceipt
import leyline.bridge.handoff.PublishedManaSourcePaymentInteraction
import org.slf4j.LoggerFactory
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.ClientToGREMessage
import wotc.mtgo.gre.external.messaging.Messages.FailureReason

/** Value-only session adapter for coordinator-owned iterative and one-shot PayCosts windows. */
internal class ManaSourcePaymentHandler(
    private val sink: GreMessageSink,
    private val counters: SessionCounters,
    private val ctx: SessionContext,
) {
    private val log = LoggerFactory.getLogger(ManaSourcePaymentHandler::class.java)

    fun tryHandlePerformAction(greMsg: ClientToGREMessage): HandlerResult {
        val actions = greMsg.performActionResp.actionsList
        val runtime =
            ctx.bridge.cutCoordinator
                .promptRuntimes(ctx.seatId)
                .manaSourcePayments
        val pending = runtime.current() ?: return HandlerResult.NotHandled
        actions.singleOrNull()?.takeIf { it.actionType == ActionType.ActivateMana }?.let { action ->
            val admitted =
                runtime.activateMana(
                    pending.interactionId,
                    greMsg.gameStateId,
                    action.instanceId,
                    action.abilityGrpId,
                    selectedManaColor(action),
                )
            // The horizon wait delivers what the activation publishes: its question, or the payment again.
            return if (admitted) HandlerResult.Resume else refuse(pending, greMsg)
        }
        if (actions.none { it.actionType == ActionType.MakePayment || it.actionType == ActionType.Pass }) {
            return refuse(pending, greMsg)
        }
        val selectedIds =
            actions
                .flatMap { action ->
                    buildList {
                        if (action.actionType == ActionType.MakePayment && action.instanceId != 0) add(action.instanceId)
                        action.manaSelectionsList.mapNotNullTo(this) { it.instanceId.takeIf { id -> id != 0 } }
                    }
                }.distinct()
        val receipt =
            if (actions.any { it.actionType == ActionType.Pass }) {
                runtime.complete(pending.interactionId, greMsg.gameStateId, selectedIds)
            } else {
                runtime.select(pending.interactionId, greMsg.gameStateId, selectedIds)
            }
        return deliverOrRefuse(receipt, pending, greMsg)
    }

    /** The client's auto-pay: Forge pays the rest of the cost, as after Done. */
    fun tryHandleAutoTap(greMsg: ClientToGREMessage): HandlerResult {
        val runtime =
            ctx.bridge.cutCoordinator
                .promptRuntimes(ctx.seatId)
                .manaSourcePayments
        val pending = runtime.current() ?: return HandlerResult.NotHandled
        return deliverOrRefuse(runtime.complete(pending.interactionId, greMsg.gameStateId, emptyList()), pending, greMsg)
    }

    private fun deliverOrRefuse(
        receipt: ManaSourcePaymentCommandReceipt?,
        pending: PublishedManaSourcePaymentInteraction,
        greMsg: ClientToGREMessage,
    ): HandlerResult {
        if (receipt == null) return refuse(pending, greMsg)
        return if (deliver(receipt)) HandlerResult.Resume else HandlerResult.Waiting
    }

    /** Refuse a reply the open payment cannot take and ask the same payment again, as the client waits for an answer. */
    private fun refuse(
        pending: PublishedManaSourcePaymentInteraction,
        greMsg: ClientToGREMessage,
    ): HandlerResult {
        val reason =
            if (greMsg.gameStateId == pending.gameStateId) FailureReason.InvalidOptionSelection else FailureReason.ReqRespMismatch
        log.warn("Mana-source payment refused {}: {}", greMsg.type, reason)
        val coordinator = ctx.bridge.cutCoordinator
        coordinator.publishIllegalRequest(ctx.seatId, greMsg, reason)
        val again =
            coordinator
                .promptRuntimes(ctx.seatId)
                .manaSourcePayments
                .askAgain(pending)
        // A payment that ended meanwhile is not asked again: the next horizon says what came of it.
        return if (again == null || deliver(again)) HandlerResult.Resume else HandlerResult.Waiting
    }

    fun tryHandleCancel(greMsg: ClientToGREMessage): HandlerResult {
        val runtime =
            ctx.bridge.cutCoordinator
                .promptRuntimes(ctx.seatId)
                .manaSourcePayments
        val pending = runtime.current() ?: return HandlerResult.NotHandled
        return deliverOrRefuse(runtime.cancel(pending.interactionId, greMsg.gameStateId), pending, greMsg)
    }

    fun tryHandleEffectCost(greMsg: ClientToGREMessage): HandlerResult {
        val runtime =
            ctx.bridge.cutCoordinator
                .promptRuntimes(ctx.seatId)
                .manaSourcePayments
        val pending = runtime.current() ?: return HandlerResult.NotHandled
        val selectedIds = greMsg.effectCostResp.costSelection.idsList
        return deliverOrRefuse(runtime.complete(pending.interactionId, greMsg.gameStateId, selectedIds), pending, greMsg)
    }

    private fun deliver(receipt: ManaSourcePaymentCommandReceipt): Boolean {
        val bridge = ctx.bridge
        receipt.deliveryToken?.let { token ->
            val batches = bridge.cutCoordinator.drain(counters.seatId)
            try {
                batches.forEach(sink::sendBundledGRE)
            } catch (ex: Exception) {
                bridge.cutCoordinator.failDelivery(ex)
            }
            check(
                bridge.cutCoordinator
                    .promptRuntimes(ctx.seatId)
                    .manaSourcePayments
                    .acknowledgeDelivery(receipt.interactionId, token),
            ) {
                "Mana-source payment delivery acknowledgement was stale"
            }
        }
        return receipt.completed
    }
}
