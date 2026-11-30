package leyline.bridge.handoff

import forge.StaticData
import forge.card.ICardFace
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
    fun await(
        sa: SpellAbility,
        instruction: String,
        predicate: Predicate<ICardFace>,
    ): ICardFace {
        var feedback: String? = null
        while (true) {
            val interaction = BlockingInteraction.CardName(ForgeCardId(sa.hostCard.id), instruction, feedback)
            val name = runtime.awaitCardName(interaction).trim()
            val face = if (name.isEmpty() || name.length > MAX_INPUT_LENGTH) null else resolveFace(name)
            if (face != null && predicate.test(face)) return face
            feedback = "Enter a valid card name allowed by this effect."
        }
    }

    private fun resolveFace(name: String): ICardFace? {
        val data = StaticData.instance()
        data.attemptToLoadCard(name)
        return data.commonCards.getFaceByName(name)
    }

    companion object {
        const val MAX_INPUT_LENGTH = 512
    }
}
