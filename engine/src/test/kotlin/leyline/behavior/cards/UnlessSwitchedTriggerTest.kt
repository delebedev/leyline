package leyline.behavior.cards

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import leyline.game.mapping.PromptIds
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.tooling.headless.HeadlessResponseMode
import wotc.mtgo.gre.external.messaging.Messages.AllowCancel
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

/**
 * "You may pay X. If you do, Y": an optional trigger whose effect happens only if its decider pays
 * the effect's unless cost asks that payment once, never a confirm first. Declining the payment
 * leaves the effect undone.
 */
class UnlessSwitchedTriggerTest :
    SessionTest({
        fun board(
            battlefield: String,
            hand: String = "",
            ai: String = "",
        ) = """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            removesummoningsickness=true
            humanhand=$hand
            humanbattlefield=$battlefield
            humanlibrary=Island;Island;Island
            aibattlefield=$ai
            ailibrary=Island;Island;Island
            """.trimIndent()

        fun MatchFlowHarness.attackWithBears() {
            passUntil { phase() == "COMBAT_DECLARE_ATTACKERS" }.shouldBeTrue()
            holdNextOptionalAction()
            declareAttackers(listOf(human.battlefield.iid("Grizzly Bears")))
        }

        session(
            "Gix's optional draw asks Pay 1 life? once, and paying it draws",
            turns = 2,
            puzzle = board("Gix, Yawgmoth Praetor;Grizzly Bears"),
        ) {
            attackWithBears()
            passUntil(maxPasses = 20) { allMessages.any { it.hasOptionalActionMessage() } }.shouldBeTrue()
            val handBefore = human.getCardsIn(ZoneType.Hand).size
            respondToOptionalAction(true)
            passUntil(maxPasses = 20) { phase() == "COMBAT_END" || phase() == "MAIN2" }
            assertSoftly {
                allMessages.filter { it.hasOptionalActionMessage() }.map { it.prompt.promptId } shouldBe
                    listOf(PromptIds.OPTIONAL_PAY_1_LIFE)
                human.life shouldBe 19
                human.getCardsIn(ZoneType.Hand).size shouldBe handBefore + 1
            }
        }

        session(
            "Declining Gix's Pay 1 life? pays nothing and draws nothing",
            turns = 2,
            puzzle = board("Gix, Yawgmoth Praetor;Grizzly Bears"),
        ) {
            attackWithBears()
            passUntil(maxPasses = 20) { allMessages.any { it.hasOptionalActionMessage() } }.shouldBeTrue()
            val handBefore = human.getCardsIn(ZoneType.Hand).size
            respondToOptionalAction(false)
            passUntil(maxPasses = 20) { phase() == "COMBAT_END" || phase() == "MAIN2" }
            assertSoftly {
                human.life shouldBe 20
                human.getCardsIn(ZoneType.Hand).size shouldBe handBefore
            }
        }

        session(
            "Curse of Chaos's optional rummage can be declined at its discard, and then draws nothing",
            turns = 2,
            responseMode = HeadlessResponseMode.PolicyVisible,
            puzzle =
                board(
                    "Grizzly Bears",
                    hand = "Island",
                    ai = "Curse of Chaos|EnchantingPlayer:AI",
                ),
        ) {
            attackWithBears()
            passUntil(maxPasses = 20) { allMessages.any { it.hasSelectNReq() || it.hasPayCostsReq() } }.shouldBeTrue()
            allMessages.none { it.hasOptionalActionMessage() } shouldBe true
            respondToSelectN(emptyList())
            passUntil(maxPasses = 20) { phase() == "COMBAT_END" || phase() == "MAIN2" }
            assertSoftly {
                human.getCardsIn(ZoneType.Hand).size shouldBe 1
                human.hand.card("Island").name shouldBe "Island"
                human.getCardsIn(ZoneType.Library).size shouldBe 3
            }
        }

        session(
            "Curse of Chaos with an empty hand sends nothing, draws nothing, and combat continues",
            turns = 2,
            responseMode = HeadlessResponseMode.PolicyVisible,
            puzzle = board("Grizzly Bears", ai = "Curse of Chaos|EnchantingPlayer:AI"),
        ) {
            passUntil { phase() == "COMBAT_DECLARE_ATTACKERS" }.shouldBeTrue()
            val sentBefore = allMessages.size
            declareAttackers(listOf(human.battlefield.iid("Grizzly Bears")))
            passUntil(maxPasses = 20) { phase() == "COMBAT_END" || phase() == "MAIN2" }.shouldBeTrue()
            val requests =
                allMessages.drop(sentBefore).filter {
                    it.hasOptionalActionMessage() || it.hasSelectNReq() || it.hasPayCostsReq() || it.hasSelectTargetsReq()
                }
            assertSoftly {
                // The trigger still goes on the stack and resolves; only its payment is skipped.
                allMessages.drop(sentBefore).any { message ->
                    message.gameStateMessage.annotationsList.any { AnnotationType.AbilityInstanceCreated in it.typeList }
                } shouldBe true
                requests shouldBe emptyList()
                human.getCardsIn(ZoneType.Library).size shouldBe 3
                ai.life shouldBe 18
            }
        }

        session(
            "Priest of the Wakening Sun's optional reveal can be cancelled, and then gains no life",
            turns = 3,
            responseMode = HeadlessResponseMode.PolicyVisible,
            puzzle =
                """
                ActivePlayer=AI
                ActivePhase=Main2
                HumanLife=20
                AILife=20
                humanhand=Ancient Brontodon
                humanbattlefield=Priest of the Wakening Sun
                humanlibrary=Island;Island;Island
                ailibrary=Island;Island;Island
                """.trimIndent(),
        ) {
            passUntil(maxPasses = 20) { allMessages.any { it.hasSelectTargetsReq() } }.shouldBeTrue()
            assertSoftly {
                allMessages.last { it.hasSelectTargetsReq() }.allowCancel shouldBe AllowCancel.Abort
                allMessages.none { it.hasOptionalActionMessage() } shouldBe true
            }
            cancelAction()
            passUntil(maxPasses = 20) { phase() == "MAIN1" }
            human.life shouldBe 20
        }
    })
