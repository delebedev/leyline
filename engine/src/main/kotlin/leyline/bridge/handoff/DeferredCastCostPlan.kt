package leyline.bridge.handoff

import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.SelectedAdditionalCost
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor
import java.util.Collections

/** Immutable client-prompt facts and opaque runtime choices for one offered cast. */
@ConsistentCopyVisibility
internal data class DeferredCastCostPlan private constructor(
    val sourceCardId: ForgeCardId,
    val instanceId: Int,
    val grpId: Int,
    val hybrid: HybridManaPlan?,
    val optional: OptionalCostPlan?,
    val alternate: AlternateCostPlan?,
) {
    val manaAfterOptional: Boolean
        get() =
            optional?.entries.orEmpty().any { entry ->
                entry.manaPlan?.alternatives?.contains(ManaColor.Phyrexian_afc9) == true && entry.manaPlan != hybrid
            }

    @ConsistentCopyVisibility
    data class HybridManaPlan private constructor(
        val promptColors: List<ManaColor>,
        val paymentColors: List<ManaColor>,
        val manaCost: List<ManaRequirementSpec>,
        val alternatives: List<ManaColor>,
        /**
         * The answers, in payment order, whose cost Forge can pay on the board the cast was offered on; null when not
         * worked out, and then every answer goes on to payment.
         */
        val payableChoices: Set<List<ManaColor>>?,
    ) {
        /** Whether [choices], in payment order, leave a cost Forge can pay. */
        fun pays(choices: List<ManaColor>): Boolean = payableChoices?.contains(choices) ?: true

        companion object {
            fun frozen(
                promptColors: List<ManaColor>,
                paymentColors: List<ManaColor>,
                manaCost: List<ManaRequirementSpec>,
                alternatives: List<ManaColor> = List(promptColors.size) { ManaColor.TwoGeneric },
                payableChoices: Set<List<ManaColor>>? = null,
            ) = HybridManaPlan(
                frozenList(promptColors),
                frozenList(paymentColors),
                frozenList(manaCost.map { ManaRequirementSpec.frozen(it.colors, it.count) }),
                frozenList(alternatives),
                payableChoices?.let { choices -> Collections.unmodifiableSet(choices.mapTo(linkedSetOf()) { frozenList(it) }) },
            )
        }
    }

    @ConsistentCopyVisibility
    data class OptionalCostPlan private constructor(
        val entries: List<OptionalCostEntry>,
        val baseManaCost: List<Pair<ManaColor, Int>>,
    ) {
        companion object {
            fun frozen(
                entries: List<OptionalCostEntry>,
                baseManaCost: List<Pair<ManaColor, Int>>,
            ) = OptionalCostPlan(frozenList(entries), frozenList(baseManaCost))
        }
    }

    data class OptionalCostEntry(
        val type: CastingTimeOptionType,
        val abilityGrpId: Int,
        val keywordName: String?,
        val description: String? = null,
        val manaPlan: HybridManaPlan? = null,
    )

    @ConsistentCopyVisibility
    data class AlternateCostPlan private constructor(
        val choices: List<AlternateCostChoice>,
    ) {
        companion object {
            fun frozen(choices: List<AlternateCostChoice>) = AlternateCostPlan(frozenList(choices))
        }
    }

    data class AlternateCostChoice(
        val runtimeToken: Long,
        val description: String,
        val kind: AdditionalCostKind,
    ) {
        val selectedCost: SelectedAdditionalCost?
            get() = SelectedAdditionalCost.Blight.takeIf { kind == AdditionalCostKind.Blight }
    }

    /** Bounded classification for the supported alternate additional-cost label mappings. */
    sealed interface AdditionalCostKind {
        data object Mana : AdditionalCostKind

        data object Blight : AdditionalCostKind

        data object Sacrifice : AdditionalCostKind

        data object SacrificeArtifact : AdditionalCostKind

        data object DiscardCard : AdditionalCostKind

        data object Exile : AdditionalCostKind

        data object Unsupported : AdditionalCostKind

        data class PayLife(
            val amount: Int,
        ) : AdditionalCostKind
    }

    companion object {
        fun frozen(
            sourceCardId: ForgeCardId,
            instanceId: Int,
            grpId: Int,
            hybrid: HybridManaPlan?,
            optional: OptionalCostPlan?,
            alternate: AlternateCostPlan?,
        ): DeferredCastCostPlan =
            DeferredCastCostPlan(
                sourceCardId,
                instanceId,
                grpId,
                hybrid?.let {
                    HybridManaPlan.frozen(
                        frozenList(it.promptColors),
                        frozenList(it.paymentColors),
                        frozenList(it.manaCost.map { requirement -> ManaRequirementSpec.frozen(requirement.colors, requirement.count) }),
                        it.alternatives,
                        it.payableChoices,
                    )
                },
                optional?.let { OptionalCostPlan.frozen(it.entries, it.baseManaCost) },
                alternate?.let { AlternateCostPlan.frozen(it.choices) },
            )

        fun hybrid(
            promptColors: List<ManaColor>,
            paymentColors: List<ManaColor>,
            manaCost: List<ManaRequirementSpec>,
            alternatives: List<ManaColor> = List(promptColors.size) { ManaColor.TwoGeneric },
            payableChoices: Set<List<ManaColor>>? = null,
        ): HybridManaPlan = HybridManaPlan.frozen(promptColors, paymentColors, manaCost, alternatives, payableChoices)

        fun optional(
            entries: List<OptionalCostEntry>,
            baseManaCost: List<Pair<ManaColor, Int>>,
        ): OptionalCostPlan = OptionalCostPlan.frozen(entries, baseManaCost)

        fun alternate(choices: List<AlternateCostChoice>): AlternateCostPlan = AlternateCostPlan.frozen(choices)

        private fun <T> frozenList(values: List<T>): List<T> = Collections.unmodifiableList(values.toList())
    }
}
