package leyline.behavior.cards

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import leyline.bridge.handoff.AutomaticAnswerRule
import leyline.bridge.handoff.ResolvedPromptRoute
import leyline.bridge.types.SeatId
import leyline.testkit.SessionTest

/**
 * Several Dredge cards in the graveyard compete to replace one draw: the player picks one card,
 * or none to draw normally, in a single choice.
 */
class DredgeChoiceTest :
    SessionTest({
        val board =
            """
            ActivePlayer=Human
            Turn=3
            ActivePhase=Upkeep
            HumanLife=20
            AILife=20
            humanbattlefield=The Necrobloom
            humangraveyard=Forest;Swamp;Plains
            humanlibrary=Island;Mountain;Wastes;Island;Island
            ailibrary=Island;Island;Island;Island;Island
            """.trimIndent()

        session("choosing one of several Dredge cards returns it and mills, asked once", board) {
            passUntil(maxPasses = 6) { allMessages.any { it.hasSelectNReq() } }.shouldBeTrue()
            val choice = allMessages.last { it.hasSelectNReq() }.selectNReq
            val swamp = human.graveyard.iid("Swamp")
            respondToSelectN(listOf(swamp))
            passUntil(maxPasses = 6) { human.getCardsIn(ZoneType.Hand).any { it.name == "Swamp" } }.shouldBeTrue()
            assertSoftly {
                allMessages.count { it.hasSelectNReq() } shouldBe 1
                allMessages.none { it.hasOptionalActionMessage() }.shouldBeTrue()
                choice.minSel shouldBe 0
                choice.idsList shouldContainExactlyInAnyOrder
                    listOf(human.graveyard.iid("Forest"), human.graveyard.iid("Plains"), swamp)
                human.getCardsIn(ZoneType.Hand).map { it.name } shouldBe listOf("Swamp")
                human.getCardsIn(ZoneType.Graveyard).map { it.name } shouldContainExactlyInAnyOrder
                    listOf("Forest", "Plains", "Island", "Mountain")
            }
        }

        session("declining every Dredge card draws normally without asking again", board) {
            passUntil(maxPasses = 6) { allMessages.any { it.hasSelectNReq() } }.shouldBeTrue()
            respondToSelectN(emptyList())
            passUntil(maxPasses = 6) { human.getCardsIn(ZoneType.Hand).isNotEmpty() }.shouldBeTrue()
            assertSoftly {
                allMessages.count { it.hasSelectNReq() } shouldBe 1
                allMessages.none { it.hasOptionalActionMessage() }.shouldBeTrue()
                human.getCardsIn(ZoneType.Hand).map { it.name } shouldBe listOf("Island")
                human.getCardsIn(ZoneType.Graveyard).map { it.name } shouldContainExactlyInAnyOrder listOf("Forest", "Swamp", "Plains")
                // Each declined card is recorded as answered No.
                bridge
                    .promptBridge(SeatId(1))
                    .history
                    .filter { (it.route as? ResolvedPromptRoute.AutoResolve)?.rule == AutomaticAnswerRule.OptionalReplacementChosen }
                    .map { it.result } shouldBe List(3) { listOf(1) }
            }
        }

        session(
            "a later draw asks again after every Dredge card was declined",
            board
                .replace("humanbattlefield=The Necrobloom", "humanbattlefield=The Necrobloom;Island;Island;Island")
                .replace("HumanLife=20", "HumanLife=20\nhumanhand=Divination"),
        ) {
            passUntil(maxPasses = 6) { allMessages.any { it.hasSelectNReq() } }.shouldBeTrue()
            respondToSelectN(emptyList())
            passUntil(maxPasses = 6) { game().phaseHandler.phase == forge.game.phase.PhaseType.MAIN1 }
            castSpellByName("Divination").shouldBeTrue()
            passUntil(maxPasses = 6) { allMessages.count { it.hasSelectNReq() } == 2 }
            allMessages.count { it.hasSelectNReq() } shouldBe 2
        }

        session(
            "a single Dredge card keeps its yes or no",
            board.replace("humangraveyard=Forest;Swamp;Plains", "humangraveyard=Forest"),
        ) {
            passUntil(maxPasses = 6) { human.getCardsIn(ZoneType.Hand).isNotEmpty() }
            assertSoftly {
                allMessages.count { it.hasOptionalActionMessage() } shouldBe 1
                allMessages.count { it.hasSelectNReq() } shouldBe 0
            }
        }
    })
