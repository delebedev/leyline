package leyline.mechanics.altcost

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.bridge.getAllCastableAbilities
import leyline.copilot.choosePromptCastOfferForAbility
import leyline.testkit.SessionTest
import leyline.testkit.annotationsOfType
import leyline.testkit.beInGraveyardOf
import leyline.testkit.detailInt
import leyline.testkit.persistentAnnotationsOfType
import leyline.tooling.headless.MatchFlowHarness
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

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

        session("the free cast takes no mana and records Zaffai's row", fullControl = true, puzzle = zaffai) {
            val row = zaffaiRow()
            val beforeCast = messageSnapshot()
            submitAction(fireballCasts().single { it.alternativeGrpId == row })
            selectTargets(listOf(OPPONENT_SEAT))
            passUntil(maxPasses = 6) { game().stack.isEmpty } shouldBe true
            val messages = messagesSince(beforeCast)
            val cast =
                messages.annotationsOfType(AnnotationType.UserActionTaken).single {
                    it.detailInt("actionType") == ActionType.Cast.number
                }
            assertSoftly {
                cast.detailInt("alternativeGrpId") shouldBe row
                messages.persistentAnnotationsOfType(AnnotationType.CastingTimeOption).single().detailInt("alternateCostGrpId") shouldBe row
                human.battlefield.card("Mountain").isTapped shouldBe false
                "Fireball" should beInGraveyardOf(human)
            }
        }

        session(
            "a free cast of an Adventure face is not offered as the card's Cast",
            fullControl = true,
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Upkeep
                HumanLife=20
                AILife=20
                humanhand=Bonecrusher Giant
                humanbattlefield=Fires of Invention;Mountain;Mountain;Mountain
                humanlibrary=Mountain;Mountain;Mountain
                ailibrary=Forest;Forest;Forest
                """,
        ) {
            val giant = human.hand.iid("Bonecrusher Giant")
            val casts =
                allMessages
                    .last { it.hasActionsAvailableReq() }
                    .actionsAvailableReq.actionsList
                    .filter { it.actionType == ActionType.Cast && it.instanceId == giant }
            casts.filter { it.alternativeGrpId != 0 } shouldBe emptyList()
            // The free Stomp copy still matches the Adventure's own action.
            val card = human.hand.card("Bonecrusher Giant")
            val freeStomp = getAllCastableAbilities(card, human, checkTiming = false).single { it.isAdventure && it.mayPlayOption != null }
            val adventure =
                allMessages
                    .last { it.hasActionsAvailableReq() }
                    .actionsAvailableReq.actionsList
                    .single { it.actionType == ActionType.CastAdventure && it.instanceId == giant }
            choosePromptCastOfferForAbility(listOf(adventure), freeStomp, human, bridge.cardRepository, giant, adventure.grpId) shouldBe
                adventure
        }

        session("control: without Zaffai, Fireball is offered only paid", fullControl = true, puzzle = puzzle("Mountain;Mountain")) {
            fireballCasts().map { it.alternativeGrpId } shouldBe listOf(0)
        }
    })
