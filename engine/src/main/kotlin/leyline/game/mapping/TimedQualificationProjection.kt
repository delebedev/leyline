package leyline.game.mapping

import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.GrpId
import leyline.bridge.types.InstanceId
import leyline.game.annotations.AnnotationBuilder
import leyline.game.annotations.TransferCategory
import leyline.game.annotations.TransferResult
import leyline.game.state.PersistentFeedFacts
import leyline.game.state.TimedQualificationSources
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo

/** Retains the source identity of a timed qualification for the Forge effect's lifetime. */
internal object TimedQualificationProjection {
    data class Result(
        val annotations: List<AnnotationInfo>,
        val sources: TimedQualificationSources,
    )

    fun build(
        facts: PersistentFeedFacts,
        prior: TimedQualificationSources,
        transferResult: TransferResult,
        frameIds: FrameIdResolver,
    ): Result {
        val triggerParents =
            buildMap {
                for ((rootId, currentParent) in facts.pendingTriggerParents) {
                    val parent = prior.triggerParents[rootId] ?: currentParent?.let(frameIds::cardIid) ?: continue
                    put(rootId, parent)
                }
            }
        if (facts.exilePlayPermissions.isEmpty() && facts.landPlayPermissions.isEmpty()) {
            return Result(emptyList(), TimedQualificationSources(triggerParents = triggerParents))
        }
        val resolvingSources =
            transferResult.transfers
                .filter { it.category == TransferCategory.Resolve && it.srcZoneId == ZoneIds.STACK }
                .mapNotNull { it.forgeCardId?.let { source -> source to InstanceId(it.origId) } }
                .toMap()
        val sourceIds = mutableMapOf<ForgeCardId, InstanceId>()
        val exile =
            facts.exilePlayPermissions.mapNotNull { fact ->
                val sourceId = prior.effects[fact.effectForgeId] ?: resolvingSources[fact.sourceForgeId] ?: return@mapNotNull null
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
                val rootId = fact.triggerRootId
                val newSource =
                    if (rootId == null) {
                        resolvingSources[fact.sourceForgeId]
                    } else {
                        prior.triggerParents[rootId] ?: triggerParents[rootId]
                            ?: fact.sourceForgeId.takeIf { fact.sourceStillOnBattlefield }?.let(frameIds::cardIid)
                    }
                val sourceId = prior.effects[fact.effectForgeId] ?: newSource ?: return@mapNotNull null
                sourceIds[fact.effectForgeId] = sourceId
                AnnotationBuilder.additionalLandPlay(fact.seat, sourceId, GrpId(fact.grantGrpId))
            }
        return Result(exile + lands, TimedQualificationSources(sourceIds, triggerParents))
    }
}
