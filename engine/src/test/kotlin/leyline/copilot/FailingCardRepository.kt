package leyline.copilot

import leyline.game.data.CardRepository
import leyline.testkit.TestCardRegistry

/** A grpId no catalog holds; [cardRepositoryFailingOn] throws when hydration asks for its name. */
internal const val UNREADABLE_GRP_ID = 990_101

/**
 * The shared test catalog, except that naming [failingGrpId] throws: a board holding that card
 * is one the consult cannot rebuild.
 */
internal fun cardRepositoryFailingOn(failingGrpId: Int = UNREADABLE_GRP_ID): CardRepository =
    object : CardRepository by TestCardRegistry.repo {
        override fun findNameByGrpId(grpId: Int): String? {
            check(grpId != failingGrpId) { "card catalog unavailable for grpId $grpId" }
            return TestCardRegistry.repo.findNameByGrpId(grpId)
        }
    }
