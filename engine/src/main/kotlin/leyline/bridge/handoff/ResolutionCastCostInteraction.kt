package leyline.bridge.handoff

import forge.game.card.Card
import forge.game.spellability.OptionalCostValue
import forge.game.spellability.SpellAbility
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.PrioritySignal
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

/** Immutable input for the optional costs of a spell cast while another spell or ability resolves. */
internal data class ResolutionCastCostWindowValue(
    val spellForgeCardId: ForgeCardId,
    /** One row per Forge optional cost, in Forge's order; row `ctoId` is its index plus one. */
    val entries: List<DeferredCastCostPlan.OptionalCostEntry>,
    val baseManaCost: List<Pair<ManaColor, Int>>,
)

/**
 * The optional costs chosen, as indices into Forge's list; empty declines them all.
 * [cancelled] means the player withdrew the cast itself.
 */
data class ResolutionCastCostResult(
    val chosenIndices: List<Int>,
    val timedOut: Boolean = false,
    val cancelled: Boolean = false,
)

/** Engine-thread owner for the optional costs of a spell cast during resolution. */
internal interface ResolutionCastCostRuntime {
    fun awaitOptionalCosts(
        spell: SpellAbility,
        costs: List<OptionalCostValue>,
        timeoutMs: Long?,
    ): ResolutionCastCostResult

    /** Forget the additional-cost row chosen for [cardId], whose cast did not happen. */
    fun castAbandoned(cardId: ForgeCardId)
}

/**
 * Asks which optional costs a spell cast while another spell or ability resolves pays. A seat
 * that publishes no prompts, and a request left unanswered, decline them all.
 */
internal class ResolutionCastCostPromptAdapter(
    private val bridge: InteractivePromptBridge,
    private val timeoutMs: Long?,
    private val prioritySignal: PrioritySignal?,
    private val record: (PromptRequest, PromptCallStatus, List<Int>) -> Unit,
) {
    fun request(
        spell: SpellAbility,
        costs: List<OptionalCostValue>,
    ): ResolutionCastCostResult {
        val request =
            PromptRequest(
                promptType = "optional_costs",
                message = "Choose optional costs for ${spell.hostCard?.name}",
                options = costs.map { it.toString() } + "Done",
                defaultIndex = costs.size,
            )
        val runtime = bridge.runtimeBindings.resolutionCastCosts
        if (runtime == null || !bridge.publishesPrompts()) {
            record(request, unpublishedStatus(timeoutMs, noRuntime = runtime == null), listOf(request.defaultIndex))
            return ResolutionCastCostResult(emptyList())
        }
        return try {
            runtime.awaitOptionalCosts(spell, costs, timeoutMs).also { result ->
                val status = if (result.timedOut) PromptCallStatus.TIMEOUT else PromptCallStatus.RESPONDED
                // A cancel answers nothing, as on the modal route; an empty choice is Done.
                val answer = if (result.cancelled) emptyList() else result.chosenIndices.ifEmpty { listOf(request.defaultIndex) }
                record(request, status, answer)
                if (result.timedOut) prioritySignal?.signal() else prioritySignal?.markPromptResolved()
            }
        } catch (ex: Exception) {
            record(request, PromptCallStatus.ERROR, emptyList())
            throw ex
        }
    }

    fun castAbandoned(card: Card) {
        bridge.runtimeBindings.resolutionCastCosts?.castAbandoned(ForgeCardId(card.id))
    }
}
