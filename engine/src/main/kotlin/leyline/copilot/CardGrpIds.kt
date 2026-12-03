package leyline.copilot

import forge.game.card.Card
import leyline.game.data.CardRepository

/**
 * The catalog grpId of a Forge card, by name. Forge names a generated token with a " Token" suffix
 * (scripted tokens, and snapshot tokens named like a real card face), and the catalog names the
 * token without it.
 */
internal fun CardRepository.grpIdOf(card: Card): Int? =
    findGrpIdByName(card.name)
        ?: card.name
            .takeIf { card.isToken && it.endsWith(TOKEN_SUFFIX) }
            ?.let { findGrpIdByName(it.removeSuffix(TOKEN_SUFFIX)) }

private const val TOKEN_SUFFIX = " Token"
