package leyline.config

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Which clocks limit how long a player may think. */
@Serializable
enum class MatchTimers {
    /** No clock runs; `bridge_timeout_ms` and `prompt_failsafe_ms` apply. */
    @SerialName("off")
    Off,

    /** One 1020-second inactivity clock per seat, as in a bot match or a direct challenge. */
    @SerialName("inactivity")
    Inactivity,

    /** A clock per turn for each seat, as in a ranked or play queue. Running out has no effect yet. */
    @SerialName("turn_clocks")
    TurnClocks,
}
