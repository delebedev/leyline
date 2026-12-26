package leyline.bridge.interaction

import forge.game.Game
import forge.game.spellability.SpellAbility

/**
 * True when Forge reads an unanswered mandatory entity choice as "back out": a part of a cost is
 * being paid, or a spell or activated ability is still being put on the stack. Forge has no such
 * answer for a choice made while something resolves (a mana ability resolves without the stack,
 * also in the middle of another cost's payment), for a trigger or for a state-based action.
 */
internal fun Game.canAbandonChoice(ability: SpellAbility?): Boolean {
    val root = ability?.rootAbility
    val paying = costPaymentStack.peek()?.payment()?.ability
    if (paying != null) return root?.isManaAbility != true || paying.rootAbility === root
    return !stack.isResolving && root != null && (root.isSpell || (root.isActivatedAbility && !root.isManaAbility))
}
