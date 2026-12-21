package leyline.game.annotations

import leyline.bridge.types.InstanceId
import leyline.game.state.PredictedDirectDamageKind

/**
 * `PredictedDirectDamage`: one persistent row per stack object whose damage the
 * client predicts, published once the object is on the stack and retired when it
 * leaves (protocol: PredictedDirectDamage.lifecycle). Pure and persistent-only.
 */
object PredictedDirectDamageContributor : AnnotationContributor {
    override val rank: Int = 21

    override fun contribute(ctx: AnnotationContext): Contribution {
        val stack = ctx.snap.stack
        val rows =
            stack.entries
                .filter { it.predictedDamage != null && it != stack.resolvingEntry }
                .map { entry ->
                    val iid =
                        if (entry.isSpell) {
                            ctx.frameIds.cardIid(entry.forgeCardId)
                        } else {
                            InstanceId(ctx.stackAbilityIid(entry.forgeAbilityId, entry.forgeCardId))
                        }
                    AnnotationBuilder.predictedDirectDamage(iid, entry.predictedDamage!!)
                }
        return Contribution(persistent = mapOf(PredictedDirectDamageKind to rows))
    }
}
