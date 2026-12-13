package leyline.game.bundle

import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.ProjectionKey
import leyline.bridge.types.SeatId
import leyline.game.state.ProjectionState
import leyline.game.state.ProjectionTransition
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameObjectInfo
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.ZoneInfo

/** Shared construction mechanics for one settled prompt projection. */
internal class SettledPromptMaterializationContext(
    val gameState: GameStateMessage,
    val gameStateId: Int,
    val sequence: LogicalSequencePlanner,
    private val projection: ProjectionState,
    private val transition: ProjectionTransition,
    val seatId: Int,
) {
    fun requiredInstanceId(
        key: ProjectionKey,
        subject: String,
    ): Int =
        projection.identities.keyToInstanceId[key]?.value ?: run {
            val label = if (key is ForgeCardId) key.value.toString() else key.toString()
            error("$subject $label has no projected instance id")
        }

    private val fullState: GameStateMessage? get() = projection.viewerCursors[SeatId(seatId)]?.fullState

    /** [zoneId] as the viewer's full state after this projection lists it; null when it holds no such zone. */
    fun projectedZone(zoneId: Int): ZoneInfo? = fullState?.zonesList?.firstOrNull { it.zoneId == zoneId }

    /** Object [instanceId] in the viewer's full state after this projection; null when it holds none. */
    fun projectedObject(instanceId: Int): GameObjectInfo? = fullState?.gameObjectsList?.firstOrNull { it.instanceId == instanceId }

    fun message(
        type: GREMessageType,
        configure: (GREToClientMessage.Builder) -> Unit,
    ): GREToClientMessage =
        GREToClientMessage
            .newBuilder()
            .setType(type)
            .setMsgId(sequence.nextMsgId())
            .setGameStateId(gameStateId)
            .addSystemSeatIds(seatId)
            .also(configure)
            .build()

    fun atCurrentGameState(): SettledPromptMaterializationContext =
        SettledPromptMaterializationContext(
            gameState,
            sequence.currentGsId(),
            sequence,
            projection,
            transition,
            seatId,
        )

    fun prepared(
        messages: List<GREToClientMessage>,
        awaitedRequest: GREToClientMessage,
        closesPlaybackFrame: Boolean = true,
    ): SettledPromptMaterialization =
        SettledPromptMaterialization(
            BundleBuilder.BundleResult(messages, actionGameStateId = gameStateId),
            transition,
            closesPlaybackFrame,
            SettledPromptCorrelation(awaitedRequest.gameStateId, awaitedRequest.msgId),
        )
}

internal data class SettledPromptCorrelation(
    val gameStateId: Int,
    val requestMsgId: Int,
)

internal data class SettledPromptMaterialization(
    val bundle: BundleBuilder.BundleResult,
    val transition: ProjectionTransition,
    val closesPlaybackFrame: Boolean,
    val correlation: SettledPromptCorrelation,
)
