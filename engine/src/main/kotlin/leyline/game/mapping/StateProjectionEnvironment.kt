package leyline.game.mapping

import leyline.game.data.CardProtoBuilder
import leyline.game.state.GameBridge

/** Stable reference data and match configuration used by state projection. */
data class StateProjectionEnvironment(
    val cardProto: CardProtoBuilder,
    val matchConfig: MatchProjectionConfig,
    val cardReferences: ProjectionCardReferences,
)

/** Match-scoped protocol configuration frozen before state projection begins. */
data class MatchProjectionConfig(
    val isBrawlOrCommander: Boolean,
    val freeMulliganCount: Int,
    val isArchenemyCommander: Boolean = false,
)

/** Shell adapter that materializes the read-only state-projection environment. */
object StateProjectionEnvironmentCapture {
    fun from(bridge: GameBridge): StateProjectionEnvironment =
        StateProjectionEnvironment(
            cardProto = bridge.cardProto,
            matchConfig =
                MatchProjectionConfig(
                    bridge.isBrawlOrCommander,
                    if (bridge.getGame()?.let { it.rules.hasFreeFirstMulligan(it.players.size) } == true) 1 else 0,
                    bridge.isArchenemyCommander,
                ),
            cardReferences = ProjectionCardReferences(bridge.cardRepository),
        )
}
