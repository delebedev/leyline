package leyline.mechanics.altcost

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import leyline.testkit.beInGraveyardOf
import leyline.tooling.headless.MatchFlowHarness
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType

/**
 * Zaffai and the Tempests: "Once during each of your turns, you may cast an instant or sorcery
 * spell from your hand without paying its mana cost." The free cast is optional (CR 118.9): the
 * player may still cast the spell normally, which matters for an X spell such as Fireball, where
 * a cast without paying its mana cost has X = 0 (CR 107.3b).
 */
class OptionalFreeHandCastTest :
    SessionTest({
        fun puzzle(battlefield: String) =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanhand=Fireball
            humanbattlefield=$battlefield
            humanlibrary=Mountain;Mountain;Mountain
            ailibrary=Forest;Forest;Forest
            """

        val zaffai = puzzle("Zaffai and the Tempests;Mountain;Mountain;Mountain;Mountain")

        fun MatchFlowHarness.fireballCasts(): List<Action> {
            val fireball = human.hand.iid("Fireball")
            return allMessages
                .last { it.hasActionsAvailableReq() }
                .actionsAvailableReq.actionsList
                .filter { it.actionType == ActionType.Cast && it.instanceId == fireball }
        }

        fun MatchFlowHarness.zaffaiRow() =
            bridge.cardRepository
                .findByGrpId(bridge.cardRepository.findGrpIdByName("Zaffai and the Tempests")!!)!!
                .abilityIds
                .single()
                .first

        session("Fireball under Zaffai and the Tempests is offered paid as well as free", fullControl = true, puzzle = zaffai) {
            val casts = fireballCasts()
            assertSoftly {
                casts shouldHaveSize 2
                casts.single { it.alternativeGrpId == 0 }.manaCostCount shouldBe 2
                casts.single { it.alternativeGrpId != 0 }.alternativeGrpId shouldBe zaffaiRow()
            }
        }

        session("the paid cast lets the player pay for X", fullControl = true, puzzle = zaffai) {
            nextNumericInput(3)
            submitAction(fireballCasts().single { it.alternativeGrpId == 0 })
            selectTargets(listOf(OPPONENT_SEAT))
            passUntil(maxPasses = 6) { game().stack.isEmpty } shouldBe true
            assertSoftly {
                ai.life shouldBe 17
                "Fireball" should beInGraveyardOf(human)
            }
        }

        session("the free cast takes no mana", fullControl = true, puzzle = zaffai) {
            submitAction(fireballCasts().single { it.alternativeGrpId == zaffaiRow() })
            selectTargets(listOf(OPPONENT_SEAT))
            passUntil(maxPasses = 6) { game().stack.isEmpty } shouldBe true
            assertSoftly {
                human.battlefield.card("Mountain").isTapped shouldBe false
                "Fireball" should beInGraveyardOf(human)
            }
        }

        session("control: without Zaffai, Fireball is offered only paid", fullControl = true, puzzle = puzzle("Mountain;Mountain")) {
            fireballCasts().map { it.alternativeGrpId } shouldBe listOf(0)
        }
    })
