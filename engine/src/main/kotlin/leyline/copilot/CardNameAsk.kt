package leyline.copilot

import forge.ai.PlayerControllerAi
import forge.card.ICardFace
import forge.game.ability.ApiType
import forge.game.player.Player
import forge.game.spellability.SpellAbility
import leyline.bridge.handoff.CardNameInputGate
import java.util.function.Predicate

/**
 * The question a card-naming step asks [player]: which faces and printings it accepts. The
 * request names neither, so they are read from the effect with [of].
 */
internal class CardNameAsk private constructor(
    private val player: Player,
    private val ability: SpellAbility,
    private val predicate: Predicate<ICardFace>,
    private val valid: String,
    private val message: String,
) {
    /** [name] as the card spells it, or null when the effect would ask again. */
    fun accepted(name: String): String? = CardNameInputGate.acceptedFace(name, ability, predicate, valid, player)?.name

    /** Forge AI's name, unchecked. */
    fun askForgeAi(ai: PlayerControllerAi): String = ai.chooseCardName(ability, predicate, valid, message)

    companion object {
        /**
         * Resolves a copy of the `NameCard` [step] up to its question. The effect works out what it
         * accepts while it resolves (a mana value it counts, names already chosen), and it changes
         * nothing before it asks, so stopping it there leaves the game as it was. Null when the
         * step asks for no typed name.
         */
        fun of(
            step: SpellAbility,
            player: Player,
        ): CardNameAsk? {
            if (step.api != ApiType.NameCard || step.hasParam("AtRandom")) return null
            val copy = step.copy(step.hostCard, player, false, true)
            // The prompt's own seat is the one asked, whoever the step names.
            copy.putParam("Defined", "You")
            copy.setTargetRestrictions(null)
            val listener = Listener(player)
            player.addController(Long.MAX_VALUE, player, listener, false)
            return try {
                ApiType.NameCard.spellEffect.resolve(copy)
                null
            } catch (asked: Asked) {
                asked.ask
            } finally {
                player.removeController(Long.MAX_VALUE, false)
            }
        }
    }

    /** Carries the question out of the effect. */
    private class Asked(
        val ask: CardNameAsk?,
    ) : RuntimeException(null, null, false, false)

    private class Listener(
        private val seat: Player,
    ) : PlayerControllerAi(seat.game, seat, seat.lobbyPlayer) {
        override fun chooseCardName(
            sa: SpellAbility,
            cpp: Predicate<ICardFace>,
            valid: String,
            message: String?,
        ): String = throw Asked(CardNameAsk(seat, sa, cpp, valid, message.orEmpty()))

        /** A choice from a list of faces is another request. */
        override fun chooseCardName(
            sa: SpellAbility,
            faces: List<ICardFace>,
            message: String?,
        ): String = throw Asked(null)
    }
}
