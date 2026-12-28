package leyline.bridge.handoff

import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor
import java.util.Collections

/** One answer to a mana symbol occurrence, identified by Forge's immutable enum name. */
data class HybridManaAnswer(
    val shardKey: String,
    val choice: ManaColor,
)

/** Immutable client-prompt facts and opaque runtime choices for one offered cast. */
@ConsistentCopyVisibility
internal data class DeferredCastCostPlan private constructor(
    val instanceId: Int,
    val grpId: Int,
    val hybrid: HybridManaPlan?,
    val optional: OptionalCostPlan?,
    val alternate: AlternateCostPlan?,
) {
    val manaAfterOptional: Boolean
        get() =
            optional?.entries.orEmpty().any { entry ->
                entry.manaPlan?.hasLifeChoice == true && entry.manaPlan != hybrid
            }

    @ConsistentCopyVisibility
    data class HybridManaPlan private constructor(
        val rows: List<List<ManaColor>>,
        val shardKeys: List<String>,
        val manaCost: List<ManaRequirementSpec>,
        /**
         * The answers, in prompt order, whose cost Forge can pay on the board the cast was offered on; null when not
         * worked out, and then every answer goes on to payment.
         */
        val payableChoices: Set<List<ManaColor>>?,
    ) {
        val hasLifeChoice: Boolean get() = rows.any { ManaColor.Phyrexian_afc9 in it }

        fun answers(choices: List<ManaColor>): List<HybridManaAnswer> = shardKeys.zip(choices, ::HybridManaAnswer)

        /** Whether [choices], in prompt order, leave a cost Forge can pay. */
        fun pays(choices: List<ManaColor>): Boolean = payableChoices?.contains(choices) ?: true

        companion object {
            fun frozen(
                rows: List<List<ManaColor>>,
                shardKeys: List<String>,
                manaCost: List<ManaRequirementSpec>,
                payableChoices: Set<List<ManaColor>>?,
            ) = HybridManaPlan(
                frozenList(rows.map(::frozenList)),
                frozenList(shardKeys),
                frozenList(manaCost.map { ManaRequirementSpec.frozen(it.colors, it.count) }),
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
        val effectComparison: CastEffectComparison? = null,
    )

    /** A literal instruction comparison, independent of payment and resolution. */
    data class CastEffectComparison(
        val plainDamage: Int,
        val paidDamage: Int,
        val paidScry: Int,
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
    )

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
            instanceId: Int,
            grpId: Int,
            hybrid: HybridManaPlan?,
            optional: OptionalCostPlan?,
            alternate: AlternateCostPlan?,
        ): DeferredCastCostPlan =
            DeferredCastCostPlan(
                instanceId,
                grpId,
                hybrid,
                optional?.let { OptionalCostPlan.frozen(it.entries, it.baseManaCost) },
                alternate?.let { AlternateCostPlan.frozen(it.choices) },
            )

        fun optional(
            entries: List<OptionalCostEntry>,
            baseManaCost: List<Pair<ManaColor, Int>>,
        ): OptionalCostPlan = OptionalCostPlan.frozen(entries, baseManaCost)

        fun alternate(choices: List<AlternateCostChoice>): AlternateCostPlan = AlternateCostPlan.frozen(choices)

        private fun <T> frozenList(values: List<T>): List<T> = Collections.unmodifiableList(values.toList())
    }
}
