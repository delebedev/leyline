package leyline.game.state

import forge.card.GamePieceType
import forge.game.ability.ApiType
import forge.game.trigger.Trigger
import forge.game.trigger.TriggerType

/** The inherent life-loss trigger Forge puts on the player-owned speed effect. */
internal object PlayerSpeedTrigger {
    const val GRP_ID = 355

    fun matches(trigger: Trigger?): Boolean =
        trigger?.mode == TriggerType.LifeLostAll &&
            trigger.overridingAbility?.api == ApiType.ChangeSpeed &&
            trigger.hostCard.gamePieceType == GamePieceType.EFFECT
}
