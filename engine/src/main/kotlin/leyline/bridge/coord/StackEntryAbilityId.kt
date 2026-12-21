package leyline.bridge.coord

import forge.game.Game
import forge.game.trigger.WrappedAbility

/**
 * An ability Forge already holds on the stack is named by its stack entry. A trigger's
 * entry wraps the ability whose choices are made during announcement or resolution, so a
 * window over [abilityId], that ability's root, takes the entry's id: the one its frame
 * object is listed under. An ability not yet on the stack keeps [abilityId].
 */
internal fun Game?.stackEntryAbilityId(abilityId: Int): Int {
    if (abilityId == 0) return 0
    return this
        ?.stack
        ?.firstOrNull { entry ->
            val ability = entry.spellAbility
            ((ability as? WrappedAbility)?.wrappedAbility ?: ability).rootAbility.id == abilityId
        }?.spellAbility
        ?.id ?: abilityId
}
