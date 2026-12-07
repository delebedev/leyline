package leyline.session.modal

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.after
import wotc.mtgo.gre.external.messaging.Messages.ModalReq

/**
 * A modal spell that may choose the same mode more than once (CR 700.2d), and a
 * Bloomburrow season, whose modes each spend part of a paw budget.
 */
class RepeatedModesTest :
    SessionTest({
        fun board(
            spell: String,
            lands: String,
        ) = """
            [state]
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=$lands
            humanhand=$spell
            humanlibrary=Plains;Plains;Plains;Plains;Plains;Plains
            ailibrary=Forest;Forest;Forest
            """.trimIndent()

        val islands = List(6) { "Island" }.joinToString(";")

        session(
            "one mode chosen three times resolves three times",
            puzzle = board("Righteous Confluence", "Plains;Plains;Plains;Plains;Plains"),
        ) {
            val modal = castSpellUntilCastingTimeOptionsReq("Righteous Confluence").getCastingTimeOptionReq(0).modalReq
            val knight = modal.modalOptionsList.first().grpId
            respondModalChoice(listOf(knight, knight, knight))
            passUntilResolved()
            human.getCardsIn(ZoneType.Battlefield).count { it.name == "Knight Token" } shouldBe 3
        }

        session("a season states each mode's paw weight and spends at most its budget", puzzle = board("Season of Weaving", islands)) {
            val modal = castSpellUntilCastingTimeOptionsReq("Season of Weaving").getCastingTimeOptionReq(0).modalReq
            // protocol: CastingTimeOptionsReq.modal-weighted
            assertSoftly {
                modal.isWeighted shouldBe true
                modal.repeatedSelectAllowed shouldBe true
                modal.maxSel shouldBe 5
                modal.modalOptionsList.map { it.weight } shouldBe listOf(1, 2, 3)
            }
            val draw = modal.modalOptionsList.first().grpId
            respondModalChoice(List(5) { draw })
            passUntilResolved()
            human.getCardsIn(ZoneType.Hand).count { it.name == "Plains" } shouldBe 5
        }

        session("a selection over the budget is refused and asked again", puzzle = board("Season of Weaving", islands)) {
            val modal = castSpellUntilCastingTimeOptionsReq("Season of Weaving").getCastingTimeOptionReq(0).modalReq
            // protocol: CastingTimeOptionsReq.resp-weight
            val asked = after { respondModalChoice(overBudget(modal)) }.expectOneCastingTimeOptionsReq()
            // Nothing is paid or put anywhere while the choice is open again.
            assertSoftly {
                asked.getCastingTimeOptionReq(0).modalReq shouldBe modal
                human.getCardsIn(ZoneType.Graveyard).size shouldBe 0
                human.getCardsIn(ZoneType.Battlefield).count { it.isTapped } shouldBe 0
            }

            val draw = modal.modalOptionsList.first().grpId
            val copy = modal.modalOptionsList[1].grpId
            respondModalChoice(listOf(draw, copy, copy))
            passUntilResolved()
            assertSoftly {
                human.getCardsIn(ZoneType.Hand).count { it.name == "Plains" } shouldBe 1
                human.getCardsIn(ZoneType.Graveyard).map { it.name } shouldBe listOf("Season of Weaving")
            }
        }

        session("cancelling after a refused selection returns the season to hand", puzzle = board("Season of Weaving", islands)) {
            val modal = castSpellUntilCastingTimeOptionsReq("Season of Weaving").getCastingTimeOptionReq(0).modalReq
            after { respondModalChoice(overBudget(modal)) }.expectOneCastingTimeOptionsReq()
            cancelAction()

            val season = human.getCardsIn(ZoneType.Hand).single { it.name == "Season of Weaving" }
            assertSoftly {
                human.getCardsIn(ZoneType.Battlefield).count { it.isTapped } shouldBe 0
                game().stack.isEmpty shouldBe true
                clientHandGrpIds() shouldContain bridge.cardGrpId(season)
            }
        }
    })

/** Return each nonland permanent twice (3 + 3 paw) and draw once: seven paw against a budget of five. */
private fun overBudget(modal: ModalReq): List<Int> {
    val draw = modal.modalOptionsList.first().grpId
    val bounce = modal.modalOptionsList.last().grpId
    return listOf(bounce, bounce, draw)
}

/** Card grpIds in the human's hand as the client sees it. */
private fun MatchFlowHarness.clientHandGrpIds(): List<Int> =
    accumulator.zones.values
        .single { it.type == wotc.mtgo.gre.external.messaging.Messages.ZoneType.Hand && it.ownerSeatId == 1 }
        .objectInstanceIdsList
        .mapNotNull { accumulator.objects[it]?.grpId }
