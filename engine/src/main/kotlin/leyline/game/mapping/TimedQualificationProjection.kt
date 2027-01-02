package leyline.game.mapping

import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.GrpId
import leyline.bridge.types.InstanceId
import leyline.game.annotations.AnnotationBuilder
import leyline.game.annotations.TransferCategory
import leyline.game.annotations.TransferResult
import leyline.game.state.PersistentFeedFacts
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo

/** Retains the source identity of a timed qualification for the Forge effect's lifetime. */
internal object TimedQualificationProjection {
    data class Result(
        val annotations: List<AnnotationInfo>,
        val sourceIds: Map<ForgeCardId, InstanceId>,
    )

    fun build(
        facts: PersistentFeedFacts,
        priorSources: Map<ForgeCardId, InstanceId>,
        transferResult: TransferResult,
        frameIds: FrameIdResolver,
    ): Result {
        if (facts.exilePlayPermissions.isEmpty() && facts.landPlayPermissions.isEmpty()) return Result(emptyList(), emptyMap())
        val resolvingSources =
            transferResult.transfers
                .filter { it.category == TransferCategory.Resolve && it.srcZoneId == ZoneIds.STACK }
                .mapNotNull { it.forgeCardId?.let { source -> source to InstanceId(it.origId) } }
                .toMap()
        val sourceIds = mutableMapOf<ForgeCardId, InstanceId>()
        val exile =
            facts.exilePlayPermissions.mapNotNull { fact ->
                val sourceId = priorSources[fact.effectForgeId] ?: resolvingSources[fact.sourceForgeId] ?: return@mapNotNull null
                sourceIds[fact.effectForgeId] = sourceId
                AnnotationBuilder.exilePlayQualification(
                    instanceId = frameIds.cardIid(fact.affectedForgeId),
                    sourceId = sourceId,
                    sourceGrpId = GrpId(fact.sourceGrpId),
                    grantGrpId = GrpId(fact.grantGrpId),
                )
            }
        val lands =
            facts.landPlayPermissions.mapNotNull { fact ->
                val sourceId =
                    priorSources[fact.effectForgeId]
                        ?: if (fact.fromSpell) {
                            resolvingSources[fact.sourceForgeId]
                        } else {
                            fact.sourceForgeId.takeIf { fact.sourceStillOnBattlefield }?.let(frameIds::cardIid)
                        } ?: return@mapNotNull null
                sourceIds[fact.effectForgeId] = sourceId
                AnnotationBuilder.additionalLandPlay(fact.seat, sourceId, GrpId(fact.grantGrpId))
            }
        return Result(exile + lands, sourceIds)
    }
}
