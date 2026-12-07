package leyline.copilot

import leyline.game.data.CardRepository
import leyline.testkit.TestCardRegistry

/** A grpId no catalog holds; [cardRepositoryFailingOn] throws when hydration asks for its name. */
internal const val UNREADABLE_GRP_ID = 990_101

/**
 * The shared test catalog, except that naming [failingGrpId] throws: a board holding that card
 * is one the consult cannot rebuild, and hydration fails while projecting it.
 */
internal fun cardRepositoryFailingOn(failingGrpId: Int = UNREADABLE_GRP_ID): CardRepository =
    object : CardRepository by TestCardRegistry.repo {
        override fun findNameByGrpId(grpId: Int): String? {
            check(grpId != failingGrpId) { "card catalog unavailable for grpId $grpId" }
            return TestCardRegistry.repo.findNameByGrpId(grpId)
        }
    }

/**
 * The shared test catalog, except that looking up [cardName] by name throws. Projection names
 * cards by grpId, so the throw comes after Forge applies the board, when the bridge registers
 * the placed cards by name.
 */
internal fun cardRepositoryFailingOnName(cardName: String): CardRepository =
    object : CardRepository by TestCardRegistry.repo {
        override fun findGrpIdByName(name: String): Int? {
            check(name != cardName) { "card catalog unavailable for $name" }
            return TestCardRegistry.repo.findGrpIdByName(name)
        }
    }
