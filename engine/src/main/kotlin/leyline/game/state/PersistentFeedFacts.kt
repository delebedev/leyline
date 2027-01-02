package leyline.game.state

import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.SeatId
import leyline.game.codes.QualificationType
import kotlin.ConsistentCopyVisibility

/** Time-sensitive engine observations materialized for one persistent-feed cut. */
@ConsistentCopyVisibility
data class PersistentFeedFacts private constructor(
    val combatQualifications: List<CombatQualificationRow> = emptyList(),
    val collectEvidence: List<CollectEvidenceDisplay> = emptyList(),
    val endStepTokenSources: List<EndStepTokenSource> = emptyList(),
    val exilePlayPermissions: List<ExilePlayPermission> = emptyList(),
    val returningExiles: List<ReturningExile> = emptyList(),
    val landPlayPermissions: List<LandPlayPermission> = emptyList(),
    val pendingTriggerParents: Map<Int, ForgeCardId?> = emptyMap(),
) {
    companion object {
        operator fun invoke(
            combatQualifications: List<CombatQualificationRow> = emptyList(),
            collectEvidence: List<CollectEvidenceDisplay> = emptyList(),
            endStepTokenSources: List<EndStepTokenSource> = emptyList(),
            exilePlayPermissions: List<ExilePlayPermission> = emptyList(),
            returningExiles: List<ReturningExile> = emptyList(),
            landPlayPermissions: List<LandPlayPermission> = emptyList(),
            pendingTriggerParents: Map<Int, ForgeCardId?> = emptyMap(),
        ): PersistentFeedFacts =
            PersistentFeedFacts(
                unmodifiable(combatQualifications),
                unmodifiable(collectEvidence),
                unmodifiable(endStepTokenSources),
                unmodifiable(exilePlayPermissions),
                unmodifiable(returningExiles),
                unmodifiable(landPlayPermissions),
                java.util.Collections.unmodifiableMap(pendingTriggerParents.toMap()),
            )

        private fun <T> unmodifiable(values: List<T>): List<T> = java.util.Collections.unmodifiableList(values.toList())
    }

    @ConsistentCopyVisibility
    data class CombatQualificationRow private constructor(
        val affectorForgeId: ForgeCardId,
        val affectedForgeId: ForgeCardId,
        val sourceParentForgeId: ForgeCardId,
        val abilityGrpId: Int,
        val qualificationType: QualificationType,
        val cantBlockForgeIds: List<ForgeCardId> = emptyList(),
        val cantBeBlockedByForgeIds: List<ForgeCardId> = emptyList(),
    ) {
        companion object {
            operator fun invoke(
                affectorForgeId: ForgeCardId,
                affectedForgeId: ForgeCardId,
                sourceParentForgeId: ForgeCardId,
                abilityGrpId: Int,
                qualificationType: QualificationType,
                cantBlockForgeIds: List<ForgeCardId> = emptyList(),
                cantBeBlockedByForgeIds: List<ForgeCardId> = emptyList(),
            ): CombatQualificationRow =
                CombatQualificationRow(
                    affectorForgeId,
                    affectedForgeId,
                    sourceParentForgeId,
                    abilityGrpId,
                    qualificationType,
                    java.util.Collections.unmodifiableList(cantBlockForgeIds.toList()),
                    java.util.Collections.unmodifiableList(cantBeBlockedByForgeIds.toList()),
                )
        }
    }

    data class CollectEvidenceDisplay(
        val key: PromptFactKey,
        val sourceForgeCardId: ForgeCardId,
        val threshold: Int,
        val graveyardManaValue: Int,
        val abilityGrpId: Int,
    )

    /** One exiled card whose host has registered a return effect. */
    data class ReturningExile(
        val hostId: ForgeCardId,
        val exiledId: ForgeCardId,
    )

    /** One live permission from a resolving spell's effect to play an exiled card. */
    data class ExilePlayPermission(
        val effectForgeId: ForgeCardId,
        val sourceForgeId: ForgeCardId,
        val affectedForgeId: ForgeCardId,
        val sourceGrpId: Int,
        val grantGrpId: Int,
    )

    /** An applied temporary +1 land-play effect. A trigger names its battlefield parent, not its stack ability. */
    data class LandPlayPermission(
        val effectForgeId: ForgeCardId,
        val sourceForgeId: ForgeCardId,
        val seat: SeatId,
        val grantGrpId: Int,
        val triggerRootId: Int?,
        val sourceStillOnBattlefield: Boolean,
    )

    /** A null source preserves the generic end-step cleanup projection. */
    data class EndStepTokenSource(
        val tokenForgeCardId: ForgeCardId,
        val sourceForgeCardId: ForgeCardId?,
    )
}
