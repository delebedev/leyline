package leyline.bridge.types

import forge.game.card.Card
import forge.game.spellability.SpellAbility
import forge.game.trigger.WrappedAbility

/**
 * What asks the player a question, as Forge's stack has it at that moment. Only [of] decides it,
 * so a caller states the ability that asks and never picks an ID.
 */
sealed interface AskingAbility {
    /** An activated or triggered ability on the stack asks, usually while it resolves. */
    sealed interface OnStack : AskingAbility {
        val key: StackAbilityKey.FromAbility
    }

    /**
     * A trigger asks while Forge is putting it on the stack, before Forge's stack lists it.
     * [key] is the identity its stack entry will have.
     */
    sealed interface BeingPutOnStack : AskingAbility {
        val key: StackAbilityKey.FromAbility

        /** Catalog row of the trigger; 0 when it has none. */
        val abilityGrpId: Int
        val sourceCardGrpId: Int
    }

    /** No ability on the stack asks: a spell, a cost, an activation not yet made, a static or replacement effect. */
    data object NoAbility : AskingAbility

    companion object {
        /**
         * Reads what [sa] asks as from its game's stack. A resolving trigger asks through the ability its
         * stack entry wraps, or a sub-ability of that one; a trigger being placed asks through the wrapper
         * Forge then puts on the stack. A static or mana trigger never uses the stack.
         */
        fun of(
            sa: SpellAbility,
            abilityGrpId: (SpellAbility) -> Int,
            cardGrpId: (Card) -> Int,
        ): AskingAbility {
            val root = sa.rootAbility
            val entry =
                root.hostCard.game.stack
                    .firstOrNull {
                        it.spellAbility.let { listed ->
                            listed === root || (listed as? WrappedAbility)?.wrappedAbility === root
                        }
                    }
            return when {
                entry != null && entry.isAbility -> Stacked(StackAbilityKey.FromAbility(entry.spellAbility.id))
                entry == null && root.isTrigger && !root.trigger.isStatic && !root.isManaAbility() ->
                    Placing(StackAbilityKey.FromAbility(root.id), abilityGrpId(root), cardGrpId(root.hostCard))
                else -> NoAbility
            }
        }
    }
}

private data class Stacked(
    override val key: StackAbilityKey.FromAbility,
) : AskingAbility.OnStack

private data class Placing(
    override val key: StackAbilityKey.FromAbility,
    override val abilityGrpId: Int,
    override val sourceCardGrpId: Int,
) : AskingAbility.BeingPutOnStack
