package leyline.session.costs

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import leyline.bridge.bootstrap.GameBootstrap
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.TestCardRegistry
import leyline.testkit.gameStateMessages
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.ManaColor
import wotc.mtgo.gre.external.messaging.Messages.ManaInfo

/**
 * A cast whose automatic mana payment fails puts mana sources and floating mana back as they were,
 * including a mana ability that costs mana (a Signet) and the land that paid for it.
 */
class ManaPaymentRollbackTest :
    SessionTest({
        beforeSpec {
            GameBootstrap.initializeCardDatabase(quiet = true)
            TestCardRegistry.ensureRegistered()
            TestCardRegistry.ensureCardRegistered("Orzhov Signet")
            TestCardRegistry.ensureCardRegistered("Gilded Lotus")
            TestCardRegistry.ensureCardRegistered("Thought-Knot Seer")
        }

        // Thought-Knot Seer costs {3}{C} and nothing here makes colourless mana, but the offer stays open: the
        // affordability bound counts Gilded Lotus toward {C} (#1154). When that is fixed, this fixture needs another
        // cast that is offered and whose automatic payment fails.
        val puzzle =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20

            humanhand=Thought-Knot Seer
            humanbattlefield=Orzhov Signet;Plains;Plains;Gilded Lotus
            humanlibrary=Plains;Plains;Plains
            ailibrary=Mountain;Mountain;Mountain
            """.trimIndent()

        session("a failed cast keeps both Signet mana floating from the Signet", puzzle = puzzle, fullControl = true) {
            val signetIid = instanceIdOf("Orzhov Signet")
            check(activateMana("Plains"))
            check(activateMana("Orzhov Signet"))

            seerCastIsOffered() shouldBe true
            check(castSpellByName("Thought-Knot Seer"))

            assertSoftly {
                human.hand.card("Thought-Knot Seer")
                game().stack.isEmpty shouldBe true
                human.manaPool.map { it.sourceCard.name } shouldBe listOf("Orzhov Signet", "Orzhov Signet")
                allMessages.latestHumanManaPool().map { it.srcInstanceId to it.color } shouldContainExactlyInAnyOrder
                    listOf(signetIid to ManaColor.White_afc9, signetIid to ManaColor.Black_afc9)
                tappedNames() shouldContainExactlyInAnyOrder listOf("Plains", "Orzhov Signet")
            }
        }

        session("a failed cast untaps the Signet and the land that paid for it", puzzle = puzzle, fullControl = true) {
            seerCastIsOffered() shouldBe true
            check(castSpellByName("Thought-Knot Seer"))

            assertSoftly {
                human.hand.card("Thought-Knot Seer")
                game().stack.isEmpty shouldBe true
                human.manaPool.totalMana() shouldBe 0
                tappedNames().shouldBeEmpty()
            }
        }
    })

/** The fixture's premise: the cast is offered active although its payment will fail. */
private fun MatchFlowHarness.seerCastIsOffered(): Boolean =
    allMessages
        .last { it.hasActionsAvailableReq() }
        .actionsAvailableReq.actionsList
        .any { it.actionType == ActionType.Cast && it.instanceId == bridge.instanceId(human.hand.card("Thought-Knot Seer")) }

private fun MatchFlowHarness.tappedNames(): List<String> =
    human
        .getZone(ZoneType.Battlefield)
        .cards
        .filter { it.isTapped }
        .map { it.name }

private fun List<GREToClientMessage>.latestHumanManaPool(): List<ManaInfo> =
    gameStateMessages()
        .flatMap { it.playersList }
        .last { it.systemSeatNumber == SessionTest.HUMAN_SEAT }
        .manaPoolList
