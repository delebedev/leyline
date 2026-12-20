package leyline.bridge.coord

import forge.game.spellability.OptionalCostValue
import forge.game.spellability.SpellAbility
import leyline.bridge.handoff.ResolutionCastCostResult
import leyline.bridge.handoff.ResolutionCastCostRuntime
import leyline.bridge.handoff.ResolutionCastCostWindowValue
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.SeatId
import leyline.game.PendingPromptCut
import leyline.game.PromptMaterializationDiagnostic
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionType
import wotc.mtgo.gre.external.messaging.Messages.ClientMessageType
import wotc.mtgo.gre.external.messaging.Messages.ClientToGREMessage
import java.util.concurrent.CompletableFuture

/**
 * The optional costs (kicker, buyback and others) of a spell cast while another spell or ability
 * resolves, such as a spell cast through cascade or discover, asked as a cast from hand asks them.
 */
internal class MatchResolutionCastCostRuntime(
    private val owner: MatchCutCoordinator,
    settled: SettledPromptOwner,
    private val runtimeSeat: SeatId,
) : ResolutionCastCostRuntime {
    private data class Window(
        override val interactionId: String,
        val value: ResolutionCastCostWindowValue,
        override val cut: PendingPromptCut<ResolutionCastCostWindowValue>,
        override val future: CompletableFuture<ResolutionCastCostResult> = CompletableFuture(),
    ) : SettledPromptOwner.Window<ResolutionCastCostResult>

    private val slot =
        settled.mount<Window, ResolutionCastCostResult>(
            PromptTerminalPriority.ResolutionCastCost,
            publicationFailure = { cause, failed -> owner.failPrompt(cause, failed.cut) },
            owns = { _, message ->
                (
                    message.type == ClientMessageType.CastingTimeOptionsResp_097b &&
                        message.castingTimeOptionsResp.castingTimeOptionResp.castingTimeOptionType !=
                        CastingTimeOptionType.Modal_a7b4
                ) ||
                    message.type == ClientMessageType.CancelActionReq_097b
            },
            admitLocked = ::admitLocked,
            cancelCapable = true,
        )

    override fun awaitOptionalCosts(
        spell: SpellAbility,
        costs: List<OptionalCostValue>,
        timeoutMs: Long?,
    ): ResolutionCastCostResult {
        val card = spell.hostCard
        val cardData = owner.bridge.cardGrpId(card)?.let(owner.bridge.cardRepository::findByGrpId)
        val keywordCount =
            owner.bridge
                .abilityRegistryFor(card, cardData)
                ?.slotLayout
                ?.keywordCount ?: 0
        val value =
            ResolutionCastCostWindowValue(
                ForgeCardId(card.id),
                costs.mapIndexed { index, cost ->
                    DeferredCastCostPlanMaterializer.optionalCostEntry(card, cardData, keywordCount, index, cost)
                },
                cardData?.manaCost.orEmpty(),
            )
        val pending = publish(value)
        return slot.await(
            pending = pending,
            timeoutMs = timeoutMs,
            timeoutException = { error("Optional-cost timeout should complete with a default") },
            beforeTimeoutCompleteLocked = {
                check(slot.completeLocked(pending, ResolutionCastCostResult(emptyList(), timedOut = true)))
            },
        )
    }

    override fun castAbandoned(cardId: ForgeCardId) {
        owner.bridge.consumeSelectedAdditionalCostGrpId(cardId)
    }

    private fun admitLocked(
        pending: Window,
        message: ClientToGREMessage,
    ): SettledPromptOwner.SlotAdmission<ResolutionCastCostResult>? {
        if (message.type == ClientMessageType.CancelActionReq_097b) {
            return SettledPromptOwner.SlotAdmission(ResolutionCastCostResult(emptyList(), cancelled = true))
        }
        val ctoId = message.castingTimeOptionsResp.castingTimeOptionResp.ctoId
        if (ctoId == 0) return SettledPromptOwner.SlotAdmission(ResolutionCastCostResult(emptyList()))
        val entry = pending.value.entries.getOrNull(ctoId - 1) ?: return null
        return SettledPromptOwner.SlotAdmission(
            ResolutionCastCostResult(listOf(ctoId - 1)),
            beforeComplete = {
                if (entry.type == CastingTimeOptionType.AdditionalCost) {
                    owner.bridge.setSelectedAdditionalCostGrpId(pending.value.spellForgeCardId, entry.abilityGrpId)
                }
            },
        )
    }

    private fun publish(value: ResolutionCastCostWindowValue): Window =
        slot.publish(
            duplicateMessage = "An optional-cost interaction is already pending",
            prepare = { interactionId, feed, game, planner ->
                val preparedViewers =
                    try {
                        feed.builder.prepareResolutionCastCostWindow(
                            game ?: owner.fail(IllegalStateException("Game unavailable")),
                            planner,
                            value,
                            owner.viewerRoutes(runtimeSeat),
                        )
                    } catch (ex: Exception) {
                        owner.failPrompt(ex, diagnostic = PromptMaterializationDiagnostic(interactionId, value))
                    }
                val prepared = preparedViewers.player
                val cut =
                    PendingPromptCut(
                        interactionId,
                        checkNotNull(prepared.bundle.actionGameStateId),
                        value,
                        prepared.bundle.messages,
                        prepared.transition,
                    )
                SettledPromptOwner.Publication(
                    Window(interactionId, value, cut),
                    prepared.transition,
                    prepared.closesPlaybackFrame,
                    preparedViewers.viewers.map { PreparedViewerOutput(it.seatId, it.batches) },
                    prepared.correlation,
                )
            },
        )
}
