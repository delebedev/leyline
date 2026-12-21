package leyline.bridge.handoff

import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.SeatId
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

/**
 * A typed side-effect produced while resolving an interactive prompt.
 *
 * Recorded by coordinators on the engine thread via [PromptJournal.record].
 * Consumed by GameEventCollector / StateMapper / CostPaymentCoordinator.
 * Each variant carries the minimum data the consumer needs.
 */
sealed interface PromptSideEffect {
    /** Card chosen for a source-linked exile-under-source effect. */
    data class ExiledUnderSource(
        val forgeCardId: ForgeCardId,
        val sourceForgeCardId: ForgeCardId,
    ) : PromptSideEffect

    /** Legendary about to die to the legend rule SBA. Consumer emits LegendRuleDeath. */
    data class LegendVictim(
        val forgeCardId: ForgeCardId,
    ) : PromptSideEffect

    /** Enlist cost tap; consumer emits tap annotation with the attacker as affector. */
    data class EnlistTapAffector(
        val tappedForgeCardId: ForgeCardId,
        val attackerForgeCardId: ForgeCardId,
    ) : PromptSideEffect

    /** Reveal-choose effect in progress; consumers synthesize RevealedCard proxies. */
    data class RevealStarted(
        val allHandCardIds: List<ForgeCardId>,
        val ownerSeatId: SeatId,
        val lookOnly: Boolean = false,
    ) : PromptSideEffect

    /** Stashed optional cost decision (kicker, buyback, etc.). Indices into OptionalCostValue list. */
    data class OptionalCostStash(
        val indices: List<Int>,
    ) : PromptSideEffect

    /**
     * Stashed keyword-cost decisions (Offspring, Replicate, etc.) keyed by
     * canonical keyword name (`KeywordInterface.getKeyword().toString()`).
     * `true` = pay it, `false` = decline. Consumed by
     * `CostPaymentCoordinator.chooseKeywordCostBinary` when Forge calls
     * `addKeywordCost` post-action-submit.
     */
    data class KeywordCostStash(
        val decisionsByKeyword: Map<String, Boolean>,
    ) : PromptSideEffect

    /** Per-pip choices for `{2/X}` hybrid mana, in prompt order. */
    data class HybridManaStash(
        val choices: List<ManaColor>,
    ) : PromptSideEffect

    /** Active Collect Evidence cost-payment context for AbilityWordActive emission. */
    data class CollectEvidenceCost(
        val sourceForgeCardId: ForgeCardId,
        val threshold: Int,
    ) : PromptSideEffect

    /** Cards tapped for Convoke while paying a spell cost. */
    data class ConvokePayments(
        val sourceForgeCardId: ForgeCardId,
        val payments: List<ConvokePayment>,
    ) : PromptSideEffect

    /** Permission to cast a card a resolving play effect offers without paying its mana cost, from any zone. */
    data class CastingPermission(
        val cardForgeId: ForgeCardId,
        val castAbilityGrpId: Int,
        val sourceAbilityForgeId: Int,
        val sourceForgeCardId: ForgeCardId,
    ) : PromptSideEffect

    data class ConvokePayment(
        val paymentForgeCardId: ForgeCardId,
        /** Client ManaColor enum number used by the ManaPaid annotation. */
        val color: Int,
        val substitutionGrpId: Int = leyline.game.data.KeywordAbilityIds.CONVOKE,
        val paymentAbilityGrpId: Int = leyline.game.data.KeywordAbilityIds.CONVOKE_PAYMENT,
    )

    /** Completed SelectN choice. Consumer emits ChoiceResult transient annotation. */
    data class ChoiceResult(
        val sourceForgeCardId: ForgeCardId,
        val chooserSeatId: SeatId,
        val choiceValue: Int,
        val choiceDomain: Int? = null,
        val sentiment: Int = 2,
        /** A chosen number: `Choice_Domain` is the string `number` instead of a list value. */
        val numberDomain: Boolean = false,
        /** `Choice_Options`, set on a number chosen at random. */
        val options: Int? = null,
    ) : PromptSideEffect
}
