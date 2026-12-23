package leyline.bridge.handoff

import forge.StaticData
import forge.card.ICardFace
import forge.game.card.Card
import forge.game.card.CardUtil
import forge.game.player.Player
import forge.game.spellability.SpellAbility
import leyline.bridge.types.ForgeCardId
import java.util.concurrent.TimeoutException
import java.util.function.Predicate

/**
 * The engine thread resolves only the submitted face, preserving Forge's name predicate.
 * A name has no neutral default, so the prompt waits for the player until the match closes; for a
 * player who leaves the game it takes the first card the effect accepts.
 */
class CardNameInputGate(
    private val runtime: BlockingInteractionRuntime,
) {
    /** A later ask in a choice that already returned a face means Forge rejected that face. */
    private class Choice {
        var answered = false
    }

    private var choice: Choice? = null

    /**
     * Forge's card-name validity loop: asks the player until the named face's
     * printing is [valid] for [sa], and a re-ask tells the player why. The printing
     * comes from `StaticData`, not Forge's desktop model, which a core catalog load
     * never initializes. For a player who left it returns the first printing that is [valid].
     */
    fun chooseValidName(
        sa: SpellAbility,
        predicate: Predicate<ICardFace>,
        valid: String,
        instruction: String,
        player: Player,
    ): String {
        val prior = choice
        choice = Choice()
        return try {
            generateSequence { ask(sa, instruction, predicate) }.first { fits(it, sa, valid, player) }.name
        } catch (_: TimeoutException) {
            anyFace(sa, predicate) { fits(it, sa, valid, player) }.name
        } finally {
            choice = prior
        }
    }

    fun await(
        sa: SpellAbility,
        instruction: String,
        predicate: Predicate<ICardFace>,
    ): ICardFace =
        try {
            ask(sa, instruction, predicate)
        } catch (_: TimeoutException) {
            anyFace(sa, predicate) { true }
        }

    private fun anyFace(
        sa: SpellAbility,
        predicate: Predicate<ICardFace>,
        accepts: (ICardFace) -> Boolean,
    ): ICardFace =
        StaticData
            .instance()
            .commonCards.allFaces
            .firstOrNull { predicate.test(it) && accepts(it) } ?: sa.hostCard.rules.mainPart

    private fun ask(
        sa: SpellAbility,
        instruction: String,
        predicate: Predicate<ICardFace>,
    ): ICardFace {
        var feedback: String? = REJECTED.takeIf { choice?.answered == true }
        while (true) {
            val interaction = BlockingInteraction.CardName(ForgeCardId(sa.hostCard.id), instruction, feedback)
            val face = offeredFace(runtime.awaitCardName(interaction), predicate)
            if (face != null) {
                choice?.answered = true
                return face
            }
            feedback = REJECTED
        }
    }

    companion object {
        const val MAX_INPUT_LENGTH = 512
        private const val REJECTED = "Enter a valid card name allowed by this effect."

        /** The face [name] names when [sa]'s effect accepts it, by the same checks as [chooseValidName]. */
        fun acceptedFace(
            name: String,
            sa: SpellAbility,
            predicate: Predicate<ICardFace>,
            valid: String,
            player: Player,
        ): ICardFace? = offeredFace(name, predicate)?.takeIf { fits(it, sa, valid, player) }

        private fun offeredFace(
            input: String,
            predicate: Predicate<ICardFace>,
        ): ICardFace? {
            val name = input.trim()
            if (name.isEmpty() || name.length > MAX_INPUT_LENGTH) return null
            val data = StaticData.instance()
            data.attemptToLoadCard(name)
            return data.commonCards.getFaceByName(name)?.takeIf(predicate::test)
        }

        private fun fits(
            face: ICardFace,
            sa: SpellAbility,
            valid: String,
            player: Player,
        ): Boolean {
            val candidate = Card.fromPaperCard(StaticData.instance().commonCards.getCard(face.name), player)
            CardUtil.turnToRightFace(face.name, candidate)
            return candidate.isValid(valid.split(",").toTypedArray(), sa.hostCard.controller, sa.hostCard, sa)
        }
    }
}
