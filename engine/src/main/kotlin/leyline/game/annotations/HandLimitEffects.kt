package leyline.game.annotations

import leyline.bridge.types.EffectId
import leyline.bridge.types.InstanceId
import leyline.bridge.types.SeatId
import leyline.game.codes.DetailKeys
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

/** Reuse the committed layer for each source and recipient until that pair disappears. */
internal object HandLimitEffects {
    private data class Grant(
        val source: InstanceId,
        val seat: SeatId,
    )

    data class Changes(
        val transient: List<AnnotationInfo>,
        val persistent: List<AnnotationInfo>,
        val destroyed: List<Int>,
    )

    fun diff(
        ctx: AnnotationContext,
        previous: Collection<AnnotationInfo>,
    ): Changes {
        val remaining = mutableMapOf<Grant, EffectId>()
        for (row in previous) {
            if (AnnotationType.MiscContinuousEffect !in row.typeList ||
                row.detailsList.none { it.key == DetailKeys.MAX_HAND_SIZE }
            ) {
                continue
            }
            val id = row.detailsList.single { it.key == DetailKeys.EFFECT_ID }.getValueInt32(0)
            remaining[Grant(InstanceId(row.affectorId), SeatId(row.affectedIdsList.single()))] = EffectId(id)
        }
        val transient = mutableListOf<AnnotationInfo>()
        val added = mutableListOf<AnnotationInfo>()
        for (seat in ctx.snap.seats) {
            for (card in seat.unlimitedHandSources) {
                val source = ctx.frameIds.cardIid(card)
                if (remaining.remove(Grant(source, seat.seatId)) != null) continue
                val id = EffectId(ctx.effects.effects.nextEffectId())
                transient.add(AnnotationBuilder.layeredEffectCreated(id, source))
                added.add(AnnotationBuilder.handLimit(source, seat.seatId, seat.maxHandSize, id))
            }
        }
        for ((grant, id) in remaining) transient.add(AnnotationBuilder.layeredEffectDestroyed(id, grant.source))
        return Changes(transient, added, remaining.values.map { it.value })
    }
}
