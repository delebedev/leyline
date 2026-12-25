package leyline.bridge.types

import forge.ImageKeys
import forge.game.card.Card
import forge.util.ImageUtil

/**
 * The cards [this] copies: the origin of its latest copy effect, then the card that one copies in turn, stopping
 * at a card already seen. Empty for a card that copies nothing.
 */
fun Card.copyChain(): Sequence<Card> {
    val visited = mutableSetOf(id)
    return generateSequence(latestCopyOrigin()) { it.latestCopyOrigin() }.takeWhile { visited.add(it.id) }
}

private fun Card.latestCopyOrigin(): Card? =
    cloneStates
        .maxByOrNull { it.key }
        ?.value
        ?.origin

/**
 * Name of the printed face whose values [this] shows. Forge copies a face's picture with its other values and
 * leaves it when an effect gives the copy a new name, so it holds for a copy of a copy, for a token copy, and
 * after the copied card has changed. Null for a picture that is not a card's front face.
 */
fun Card.copiedFaceName(): String? =
    currentState.imageKey
        ?.takeIf { it.startsWith(ImageKeys.CARD_PREFIX) && !it.endsWith(ImageKeys.BACKFACE_POSTFIX) }
        ?.let(ImageUtil::getPaperCardFromImageKey)
        ?.name
