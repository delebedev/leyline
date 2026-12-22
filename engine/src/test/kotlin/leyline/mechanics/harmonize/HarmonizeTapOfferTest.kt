package leyline.mechanics.harmonize

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.game.data.KeywordAbilityIds
import leyline.game.data.soleSpellEffectRow
import leyline.testkit.SessionTest
import leyline.testkit.beInExileOf
import leyline.tooling.headless.MatchFlowHarness
import wotc.mtgo.gre.external.messaging.Messages.ActionType

/**
 * Channeled Dragonfire's harmonize cost is {5}{R}{R}. Two Mountains pay it only when a power 5
 * creature is tapped for the reduction (CR 702.180a).
 */
class HarmonizeTapOfferTest :
    SessionTest({
        fun puzzle(creature: String) =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humangraveyard=Channeled Dragonfire
            humanbattlefield=Mountain;Mountain;$creature
            humanlibrary=Mountain;Mountain;Mountain
            ailibrary=Forest;Forest;Forest
            """

        fun MatchFlowHarness.harmonizeOffers() =
            run {
                val grpId = bridge.cardRepository.findGrpIdByName("Channeled Dragonfire")!!
                val harmonize = bridge.cardRepository.findKeywordAbilityGrpId(grpId, KeywordAbilityIds.HARMONIZE)!!
                allMessages
                    .last { it.hasActionsAvailableReq() }
                    .actionsAvailableReq.actionsList
                    .filter { it.actionType == ActionType.Cast && it.alternativeGrpId == harmonize }
            }

        fun MatchFlowHarness.targetPromptRow() =
            allMessages
                .last { it.hasSelectTargetsReq() }
                .selectTargetsReq.targetsList
                .single()
                .targetingAbilityGrpId

        session(
            "the harmonize cast is offered when tapping Shivan Dragon pays it, and resolves with the Dragon tapped",
            fullControl = true,
            puzzle = puzzle("Shivan Dragon"),
        ) {
            harmonizeOffers() shouldHaveSize 1
            val dragon = human.battlefield.card("Shivan Dragon")
            nextNumericInput(5)
            submitAction(harmonizeOffers().single())
            respondToSelectN(listOf(1)) // "Tap creature?": yes
            val damageRow = targetPromptRow()
            selectTargets(listOf(OPPONENT_SEAT)) // 2 damage to the opponent
            val tapRow = targetPromptRow()
            selectTargets(listOf(human.battlefield.iid("Shivan Dragon"))) // the creature tapped for the reduction
            passUntil(maxPasses = 4) { game().stack.isEmpty } shouldBe true
            val repo = bridge.cardRepository
            val spellRow = repo.findByGrpId(repo.findGrpIdByName("Channeled Dragonfire")!!)!!.soleSpellEffectRow()
            assertSoftly {
                damageRow shouldBe spellRow
                tapRow shouldBe spellRow
                dragon.isTapped shouldBe true
                ai.life shouldBe 18
                "Channeled Dragonfire" should beInExileOf(human)
            }
        }

        session(
            "with two creatures of equal power, the one the player chooses is tapped",
            fullControl = true,
            puzzle = puzzle("Shivan Dragon;Shivan Dragon"),
        ) {
            val (first, second) = human.creaturesInPlay.toList()
            nextNumericInput(5)
            submitAction(harmonizeOffers().single())
            respondToSelectN(listOf(1))
            selectTargets(listOf(OPPONENT_SEAT))
            selectTargets(listOf(bridge.instanceId(second)))
            passUntil(maxPasses = 4) { game().stack.isEmpty } shouldBe true
            assertSoftly {
                second.isTapped shouldBe true
                first.isTapped shouldBe false
            }
        }

        session(
            "the player may decline the reduction and pay the full harmonize cost",
            fullControl = true,
            puzzle = puzzle("Shivan Dragon;Mountain;Mountain;Mountain;Mountain;Mountain"),
        ) {
            val dragon = human.battlefield.card("Shivan Dragon")
            nextNumericInput(5)
            submitAction(harmonizeOffers().single())
            respondToSelectN(listOf(2)) // "Tap creature?": no
            selectTargets(listOf(OPPONENT_SEAT))
            passUntil(maxPasses = 4) { game().stack.isEmpty } shouldBe true
            assertSoftly {
                dragon.isTapped shouldBe false
                ai.life shouldBe 18
            }
        }

        session("control: not offered when the only creature has power 3", fullControl = true, puzzle = puzzle("Hill Giant")) {
            harmonizeOffers() shouldHaveSize 0
        }

        session(
            "control: a mana creature is not counted as both the tapped creature and a mana source",
            fullControl = true,
            puzzle = puzzle("Mountain;Mountain;Mountain;Llanowar Elves"),
        ) {
            harmonizeOffers() shouldHaveSize 0
        }
    })
