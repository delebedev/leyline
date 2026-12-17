package leyline.mechanics.kicker

import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import leyline.testkit.beInExileOf

/**
 * Tear Asunder offered only for its kicked target ([KickerTargetOfferTest]) is cast kicked:
 * the kicker is chosen first, then the creature is targeted and exiled.
 */
class KickerTargetCastTest :
    SessionTest({
        session(
            "Tear Asunder cast kicked exiles a creature when no artifact or enchantment exists",
            puzzle = """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanhand=Tear Asunder
            humanbattlefield=Forest;Forest;Swamp;Swamp
            humanlibrary=Forest;Forest;Forest
            aibattlefield=Grizzly Bears
            ailibrary=Mountain;Mountain;Mountain
            """,
        ) {
            val options = castSpellUntilCastingTimeOptionsReq("Tear Asunder")
            respondToOptionalCost(options.castingTimeOptionReqList.first { it.ctoId != 0 }.ctoId)
            selectTargets(listOf(ai.battlefield.iid("Grizzly Bears")))
            passUntil(maxPasses = 6) { game().stack.isEmpty } shouldBe true
            "Grizzly Bears" should beInExileOf(ai)
        }
    })
