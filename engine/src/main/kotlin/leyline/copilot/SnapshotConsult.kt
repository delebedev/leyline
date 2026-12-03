package leyline.copilot

import kotlinx.serialization.Serializable
import leyline.bridge.types.SeatId
import leyline.config.EngineSettings
import leyline.game.data.CardRepository
import org.slf4j.LoggerFactory
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage

/**
 * One-shot consult against a serialized game state: hydrate a standalone game
 * from [wotc.mtgo.gre.external.messaging.Messages.GameStateMessage] via
 * [SnapshotHydration], answer the supplied pending prompt with the copilot
 * decision stack, and score the position with the Forge-AI heuristic
 * evaluator. The hydrated game lives only for the duration of the consult.
 */
object SnapshotConsult {
    private val log = LoggerFactory.getLogger(SnapshotConsult::class.java)

    internal fun decide(
        gsm: GameStateMessage,
        prompt: GREToClientMessage,
        seat: Int,
        cardRepository: CardRepository,
        engineSettings: EngineSettings = EngineSettings(),
    ): SnapshotDecisionConsult {
        val hydrated =
            try {
                SnapshotHydration.hydrateWithReport(gsm, seat, cardRepository, engineSettings)
            } catch (
                @Suppress("TooGenericExceptionCaught") thrown: Throwable,
            ) {
                val failure = containHydrationFailure(gsm, thrown)
                return SnapshotDecisionConsult(
                    PromptDecisionResult.Unavailable(PromptUnavailableReason.ConsultFailed, failure.reason),
                    failure.fidelity,
                )
            }
        val bridge = hydrated.bridge
        val normalizedPrompt = normalizePayCostsSource(gsm, prompt)
        return try {
            val fidelity = hydrated.fidelity.forPrompt(normalizedPrompt)
            if (fidelity.delivery == "unavailable") {
                return SnapshotDecisionConsult(
                    if (fidelity.canSafelyPass(normalizedPrompt)) {
                        PromptDecisionResult.Chosen(SimDecision.PassPriority, PromptDecisionSource.CopilotSafeguard)
                    } else {
                        PromptDecisionResult.Unavailable(
                            PromptUnavailableReason.ConsultFailed,
                            "snapshot unavailable: ${fidelity.unavailableReasons.joinToString()}",
                        )
                    },
                    fidelity,
                )
            }
            syncLandDrop(bridge, normalizedPrompt, seat)
            val service = CopilotProposalService(bridge, SeatId(seat))
            SnapshotDecisionConsult(
                service.decide(normalizedPrompt),
                fidelity,
            )
        } finally {
            bridge.teardownResources()
        }
    }

    /**
     * Consult the decision stack about [prompt] given [gsm]. Never throws for
     * hydration or decision-layer failures — those surface as an `unrealizable`
     * proposal, with an `unsafe` fidelity grade when the board could not be
     * rebuilt; eval is null when the evaluator itself fails.
     */
    fun consult(
        gsm: wotc.mtgo.gre.external.messaging.Messages.GameStateMessage,
        prompt: GREToClientMessage?,
        seat: Int,
        cardRepository: CardRepository,
        engineSettings: EngineSettings = EngineSettings(),
    ): ConsultResponse {
        val hydrated =
            try {
                SnapshotHydration.hydrateWithReport(gsm, seat, cardRepository, engineSettings)
            } catch (
                @Suppress("TooGenericExceptionCaught") thrown: Throwable,
            ) {
                val failure = containHydrationFailure(gsm, thrown)
                return ConsultResponse(
                    proposal =
                        CopilotProposalRealizer.unrealizable(
                            prompt?.type ?: wotc.mtgo.gre.external.messaging.Messages.GREMessageType.PromptReq,
                            seat,
                            failure.reason,
                        ),
                    fidelity = failure.fidelity,
                )
            }
        val bridge = hydrated.bridge
        val normalizedPrompt = prompt?.let { normalizePayCostsSource(gsm, it) }
        return try {
            val fidelity = hydrated.fidelity.forPrompt(normalizedPrompt)
            if (fidelity.delivery == "unavailable") {
                return ConsultResponse(
                    proposal =
                        if (normalizedPrompt != null && fidelity.canSafelyPass(normalizedPrompt)) {
                            CopilotProposalRealizer.realize(
                                SimDecision.PassPriority,
                                normalizedPrompt.type,
                                seat,
                                gsId = normalizedPrompt.gameStateId,
                                respId = normalizedPrompt.msgId,
                            )
                        } else {
                            CopilotProposalRealizer.unrealizable(
                                normalizedPrompt?.type ?: wotc.mtgo.gre.external.messaging.Messages.GREMessageType.PromptReq,
                                seat,
                                "snapshot unavailable: ${fidelity.unavailableReasons.joinToString()}",
                            )
                        },
                    fidelity = fidelity,
                )
            }
            syncLandDrop(bridge, normalizedPrompt, seat)
            val service = CopilotProposalService(bridge, SeatId(seat))
            ConsultResponse(
                proposal = service.propose(normalizedPrompt),
                eval = service.evaluate(),
                fidelity = fidelity,
            )
        } finally {
            bridge.teardownResources()
        }
    }

    /**
     * A board Forge cannot rebuild fails one consult, never the caller: the failure becomes an
     * `unsafe` report naming the hydration stage and exception class. This includes linkage and
     * initializer errors from Forge or the reflective placement corrections. An interrupt and a
     * failing virtual machine still propagate. The stack is logged here once.
     */
    private fun containHydrationFailure(
        gsm: GameStateMessage,
        thrown: Throwable,
    ): SnapshotHydrationFailure {
        // Puzzle application rethrows a game-thread failure wrapped, so look through the causes.
        SnapshotHydrationFailure
            .causes(thrown)
            .firstOrNull { it is InterruptedException || it is VirtualMachineError }
            ?.let { throw it }
        val failure = SnapshotHydrationFailure.of(thrown)
        log.warn("Snapshot hydration failed at gsId={}: {}", gsm.gameStateId, failure.reason, thrown)
        return failure
    }

    private fun SnapshotFidelityReport.canSafelyPass(prompt: GREToClientMessage): Boolean =
        prompt.hasActionsAvailableReq() &&
            unavailableReasons.isNotEmpty() &&
            unavailableReasons.all { it == "mana_pool:missing" }

    /**
     * Mirror the source game's land-drop state onto the hydrated game. The
     * prompt is the truth: an ActionsAvailableReq with no Play action means
     * the drop is spent this turn. Hydration resets it, and the Forge AI
     * proposes nothing castable while it still wants to play a land from
     * hand — every main-phase consult after the land drop would degrade to
     * a pass. Hydrated-game-only: the bridge is torn down after the consult.
     */
    private fun syncLandDrop(
        bridge: leyline.game.state.GameBridge,
        prompt: GREToClientMessage?,
        seat: Int,
    ) {
        if (prompt == null || !prompt.hasActionsAvailableReq()) return
        val landPlayOffered =
            prompt.actionsAvailableReq.actionsList.any { it.actionType == ActionType.Play_add3 }
        if (landPlayOffered) return
        bridge.getPlayer(SeatId(seat))?.let { player ->
            if (player.landsPlayedThisTurn == 0) player.setLandsPlayedThisTurn(1)
        }
    }
}

/** Resolve an effect-cost prompt's stack ability object back to its source permanent. */
internal fun normalizePayCostsSource(
    gsm: GameStateMessage,
    prompt: GREToClientMessage,
): GREToClientMessage {
    if (!prompt.hasPayCostsReq() || !prompt.payCostsReq.hasEffectCostReq()) return prompt
    val parameterIndex = prompt.prompt.parametersList.indexOfFirst { it.parameterName == "CardId" }
    if (parameterIndex < 0) return prompt
    val sourceId = prompt.prompt.getParameters(parameterIndex).numberValue
    val sourceObject = gsm.gameObjectsList.firstOrNull { it.instanceId == sourceId } ?: return prompt
    if (sourceObject.type != GameObjectType.Ability || sourceObject.parentId <= 0) return prompt
    val normalizedParameter =
        prompt.prompt
            .getParameters(parameterIndex)
            .toBuilder()
            .setNumberValue(sourceObject.parentId)
    val normalizedInnerPrompt = prompt.prompt.toBuilder().setParameters(parameterIndex, normalizedParameter)
    return prompt.toBuilder().setPrompt(normalizedInnerPrompt).build()
}

/** Consult result: the proposed response plus a position eval for the seat. */
@Serializable
data class ConsultResponse(
    val proposal: CopilotProposal,
    val eval: EvalScore? = null,
    val fidelity: SnapshotFidelityReport,
)

/** Forge-AI heuristic position score from the consulted seat's perspective. */
@Serializable
data class EvalScore(
    val value: Int,
    /** Score variant for resources currently available to act. */
    val summonSick: Int,
)

internal data class SnapshotDecisionConsult(
    val result: PromptDecisionResult,
    val fidelity: SnapshotFidelityReport,
)
