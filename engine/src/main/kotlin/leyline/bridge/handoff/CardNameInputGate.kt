package leyline.bridge.handoff

import forge.StaticData
import forge.card.ICardFace
import forge.game.card.Card
import forge.game.card.CardUtil
import forge.game.player.Player
import forge.game.spellability.SpellAbility
import leyline.bridge.types.ForgeCardId
import java.util.function.Predicate

/**
 * The engine thread resolves only the submitted face, preserving Forge's name predicate.
 * A name has no neutral default, so the prompt waits for the player until the match closes.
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
     * Forge's card-name validity loop: asks through [await] until the named face's
     * printing is [valid] for [sa], and a re-ask tells the player why. The printing
     * comes from `StaticData`, not Forge's desktop model, which a core catalog load
     * never initializes.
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
            val host = sa.hostCard
            generateSequence { await(sa, instruction, predicate) }
                .first { face ->
                    val candidate = Card.fromPaperCard(StaticData.instance().commonCards.getCard(face.name), player)
                    CardUtil.turnToRightFace(face.name, candidate)
                    candidate.isValid(valid.split(",").toTypedArray(), host.controller, host, sa)
                }.name
        } finally {
            choice = prior
        }
    }

    fun await(
        sa: SpellAbility,
        instruction: String,
        predicate: Predicate<ICardFace>,
    ): ICardFace {
        var feedback: String? = REJECTED.takeIf { choice?.answered == true }
        while (true) {
            val interaction = BlockingInteraction.CardName(ForgeCardId(sa.hostCard.id), instruction, feedback)
            val name = runtime.awaitCardName(interaction).trim()
            val face = if (name.isEmpty() || name.length > MAX_INPUT_LENGTH) null else resolveFace(name)
            if (face != null && predicate.test(face)) {
                choice?.answered = true
                return face
            }
            feedback = REJECTED
        }
    }

    private fun resolveFace(name: String): ICardFace? {
        val data = StaticData.instance()
        data.attemptToLoadCard(name)
        return data.commonCards.getFaceByName(name)
    }

    companion object {
        const val MAX_INPUT_LENGTH = 512
        private const val REJECTED = "Enter a valid card name allowed by this effect."
    }
}
