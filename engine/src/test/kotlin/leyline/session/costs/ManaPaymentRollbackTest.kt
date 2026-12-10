package leyline.session.costs

import com.google.common.eventbus.Subscribe
import forge.game.event.GameEventCardTapped
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import leyline.bridge.bootstrap.GameBootstrap
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.TestCardRegistry
import leyline.testkit.after
import leyline.testkit.gameStateMessages
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.ManaColor
import wotc.mtgo.gre.external.messaging.Messages.ManaInfo
import java.util.Collections

/**
 * A cast whose automatic mana payment fails puts mana sources and floating mana back as they were:
 * the Signet's floating mana it spent, and lands it tapped before it stopped.
 */
class ManaPaymentRollbackTest :
    SessionTest({
        beforeSpec {
            GameBootstrap.initializeCardDatabase(quiet = true)
            TestCardRegistry.ensureRegistered()
            TestCardRegistry.ensureCardRegistered("Orzhov Signet")
            TestCardRegistry.ensureCardRegistered("Dismember")
            TestCardRegistry.ensureCardRegistered("Swamp")
        }

        // Dismember costs {1}{B/P}{B/P}, offered because life can pay both Phyrexian symbols. Choosing black for
        // both asks for more black than the board makes, so the payment fails.
        val puzzle =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20

            humanhand=Dismember
            humanbattlefield=Orzhov Signet;Plains;Plains
            humanlibrary=Plains;Plains;Plains
            aibattlefield=Grizzly Bears
            ailibrary=Mountain;Mountain;Mountain
            """.trimIndent()

        session("a failed cast keeps both Signet mana floating from the Signet", puzzle = puzzle, fullControl = true) {
            val signetIid = instanceIdOf("Orzhov Signet")
            check(activateMana("Plains"))
            check(activateMana("Orzhov Signet"))

            castIsOffered("Dismember") shouldBe true
            castWithBlackForEveryPhyrexianSymbol()

            assertSoftly {
                human.hand.card("Dismember")
                game().stack.isEmpty shouldBe true
                human.manaPool.map { it.sourceCard.name } shouldBe listOf("Orzhov Signet", "Orzhov Signet")
                allMessages.latestHumanManaPool().map { it.srcInstanceId to it.color } shouldContainExactlyInAnyOrder
                    listOf(signetIid to ManaColor.White_afc9, signetIid to ManaColor.Black_afc9)
                tappedNames() shouldContainExactlyInAnyOrder listOf("Plains", "Orzhov Signet")
            }
        }

        // With black chosen for both symbols, two Swamps make two of the three mana: automatic payment taps both and stops.
        val swamps = puzzle.replace("humanbattlefield=Orzhov Signet;Plains;Plains", "humanbattlefield=Swamp;Swamp")
        session("a failed cast untaps the lands it tapped before it stopped", puzzle = swamps, fullControl = true) {
            castIsOffered("Dismember") shouldBe true
            val taps = TapProbe().also { game().subscribeToEvents(it) }
            castWithBlackForEveryPhyrexianSymbol()

            assertSoftly {
                taps.tapped shouldContainExactly listOf("Swamp", "Swamp")
                human.hand.card("Dismember")
                game().stack.isEmpty shouldBe true
                human.manaPool.totalMana() shouldBe 0
                tappedNames().shouldBeEmpty()
            }
        }
    })

/** Names of the cards tapped while it listens, in order. */
private class TapProbe {
    val tapped: MutableList<String> = Collections.synchronizedList(mutableListOf())

    @Subscribe
    fun receive(event: GameEventCardTapped) {
        if (event.tapped()) tapped += event.card().name
    }
}

private fun MatchFlowHarness.castWithBlackForEveryPhyrexianSymbol() {
    // The first black-black answer is refused and asked again; the same answer again goes on to payment.
    val cto = after { check(castSpellByName("Dismember")) }.expectOneCastingTimeOptionsReq()
    val again =
        after { respondToManaTypeChoices(cto.castingTimeOptionReqList.map { it.ctoId to ManaColor.Black_afc9 }) }
            .expectOneCastingTimeOptionsReq()
    respondToManaTypeChoices(again.castingTimeOptionReqList.map { it.ctoId to ManaColor.Black_afc9 })
    selectTargets(listOf(ai.battlefield.iid("Grizzly Bears")))
    drainSink()
}

/** Each fixture's premise: the cast is offered active although its payment will fail. */
private fun MatchFlowHarness.castIsOffered(name: String): Boolean =
    allMessages
        .last { it.hasActionsAvailableReq() }
        .actionsAvailableReq.actionsList
        .any { it.actionType == ActionType.Cast && it.instanceId == bridge.instanceId(human.hand.card(name)) }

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
