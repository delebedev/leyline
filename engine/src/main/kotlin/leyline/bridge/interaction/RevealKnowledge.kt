package leyline.bridge.interaction

import forge.game.ability.ApiType
import forge.game.card.Card
import forge.game.card.CardView
import forge.game.player.Player
import forge.game.spellability.SpellAbility
import forge.game.zone.ZoneType

/**
 * The player who already knows a revealed card, which is the seat its reveal is filed under.
 * That is the card's owner, except for a look at permanents: one can be face down under
 * another player's control, and then its controller is the one who knows it. A reveal that
 * an effect makes mandatory is filed by owner, because Forge shows it to everyone else.
 */
object RevealKnowledge {
    /** Whether the resolving [sa] looks at cards anywhere in its chain of abilities. */
    fun isLook(sa: SpellAbility?): Boolean {
        val ability = (sa as? forge.game.trigger.WrappedAbility)?.wrappedAbility ?: sa ?: return false
        return ability.api == ApiType.LookAt ||
            isLook(ability.subAbility) ||
            ability.additionalAbilities.values.any(::isLook)
    }

    fun knower(
        card: Card,
        zone: ZoneType,
        look: Boolean,
    ): Player = if (look && zone == ZoneType.Battlefield) card.controller else card.owner

    /** As above for a card view; null when the view names no player. */
    fun knowerId(
        card: CardView,
        zone: ZoneType,
        look: Boolean,
    ): Int? = (if (look && zone == ZoneType.Battlefield) card.controller else card.owner)?.id
}
