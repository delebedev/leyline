package leyline.bridge.types

import forge.game.card.Card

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
