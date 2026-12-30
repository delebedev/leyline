package leyline.bridge.handoff

import forge.game.card.Card
import forge.game.spellability.AbilitySub
import forge.game.spellability.SpellAbility
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.SeatId
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

/** One modal option in the full Forge mode list; [weight] is its share of a weighted choice's budget. */
data class ModalChoiceOptionValue(
    val fullIndex: Int,
    val grpId: Int,
    val cost: List<Pair<ManaColor, Int>> = emptyList(),
    val weight: Int = 0,
)

/** Immutable protocol input for one modal CastingTimeOptionsReq window. */
data class ModalChoiceWindowValue(
    val sourceForgeCardId: ForgeCardId,
    val sourceCardGrpId: Int,
    val sourceForgeAbilityId: Int,
    /** Forge id of the invocation's root ability; the chosen mode is recorded against it. */
    val rootForgeAbilityId: Int,
    val parentGrpId: Int,
    val ctoGrpId: Int,
    val ctoId: Int,
    val min: Int,
    val max: Int,
    val defaultOptionIndex: Int,
    val allowRepeat: Boolean,
    val possible: List<ModalChoiceOptionValue>,
    val excluded: List<ModalChoiceOptionValue>,
    val triggered: Boolean,
    val isVote: Boolean = false,
    val allowCancel: Boolean = !isVote,
    /**
     * A triggered ability's own mode choice, not a vote or an effect choice made while it
     * resolves. Its request carries no cancellation policy.
     */
    val triggerModeChoice: Boolean = false,
    /**
     * An activated ability's own mode choice, made while it is being put on the stack. Its
     * request names the activation staged on the stack, as a trigger's does.
     */
    val activationModeChoice: Boolean = false,
    /** Total weight the chosen modes may spend, such as a season's paw budget; null when the choice is unweighted. */
    val budget: Int? = null,
    val activatorSeatId: SeatId? = null,
) {
    init {
        require(min in 0..max)
        require(budget == null || budget >= 0)
        require(allowRepeat || max <= possible.size)
        require(possible.map { it.grpId }.distinct().size == possible.size)
        require(possible.map { it.fullIndex }.distinct().size == possible.size)
        require(excluded.map { it.grpId }.distinct().size == excluded.size)
        require(excluded.map { it.fullIndex }.distinct().size == excluded.size)
        require((possible + excluded).map { it.fullIndex }.distinct().size == possible.size + excluded.size)
        require((possible + excluded).map { it.grpId }.distinct().size == possible.size + excluded.size)
        require(excluded.none { option -> option.grpId in possible.map { it.grpId } })
        require(defaultOptionIndex in possible.indices)
    }
}

/** Session-visible identity of the latest modal prompt. */
data class PublishedModalChoiceInteraction(
    val interactionId: String,
    val gameStateId: Int,
    val sourceInstanceId: Int,
)

/** Exact result returned to Forge after a modal response is accepted. */
data class ModalChoiceInteractionResult(
    val optionIndices: List<Int>,
    val handles: List<AbilitySub>,
    val timedOut: Boolean,
    val cancelled: Boolean = false,
)

/** Unwinds a cancelled cast-time mode choice before Forge commits the cast. */
internal class ModalCastCancelledException : RuntimeException(null, null, false, false)

/** Exact Forge context retained for the harness policy while a modal window is active. */
internal data class ModalChoiceAiContext(
    val sourceAbility: SpellAbility,
    val possible: List<AbilitySub>,
    val possibleFullIndices: List<Int>,
)

/** Engine-thread owner for route-bound modal choices. */
interface ModalChoiceInteractionRuntime {
    /** True when the client card data identifies every option in [possible] as a mode of [sourceCard]. */
    fun identifiesModes(
        possible: List<AbilitySub>,
        sourceCard: Card,
        sourceAbility: SpellAbility,
    ): Boolean = true

    /** True when the player may cancel this mode choice, as the modal window allows. */
    fun mayCancel(
        semantic: PromptSemantic,
        sourceAbility: SpellAbility,
    ): Boolean = false

    fun awaitSelection(
        request: PromptRequest,
        possible: List<AbilitySub>,
        sourceCard: Card,
        sourceAbility: SpellAbility,
        timeoutMs: Long?,
    ): ModalChoiceInteractionResult
}

/**
 * A choice whose modes each spend part of a budget, such as the paw points of a
 * Bloomburrow season ("choose up to {P}{P}{P}{P}{P} worth of modes"). Forge
 * states the budget as `Pawprint` on the charm and each mode's share as
 * `Pawprint` on the mode, and refuses a mode once it no longer fits.
 */
object ModeBudget {
    /** The budget [sourceAbility]'s modes spend, or null when its choice is unweighted. */
    fun of(sourceAbility: SpellAbility): Int? =
        sourceAbility
            .getParam(
                "Pawprint",
            )?.let {
                forge.game.ability.AbilityUtils
                    .calculateAmount(sourceAbility.hostCard, it, sourceAbility)
            }

    /** [mode]'s share of the budget. */
    fun weight(mode: AbilitySub): Int =
        mode.getParam("Pawprint")?.let {
            forge.game.ability.AbilityUtils
                .calculateAmount(mode.hostCard, it, mode)
        } ?: 0
}
