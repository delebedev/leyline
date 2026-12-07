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
            TestCardRegistry.ensureCardRegistered("Flooded Grove")
            TestCardRegistry.ensureCardRegistered("Divination")
            TestCardRegistry.ensureCardRegistered("Necropotence")
            TestCardRegistry.ensureCardRegistered("Swamp")
        }

        // Divination costs {2}{U}. Only Flooded Grove makes blue, and its {G/U} activation has no source here, but
        // the affordability bound counts an activation's mana without its colour, so the cast stays offered.
        val puzzle =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20

            humanhand=Divination
            humanbattlefield=Orzhov Signet;Plains;Plains;Flooded Grove
            humanlibrary=Plains;Plains;Plains
            ailibrary=Mountain;Mountain;Mountain
            """.trimIndent()

        session("a failed cast keeps both Signet mana floating from the Signet", puzzle = puzzle, fullControl = true) {
            val signetIid = instanceIdOf("Orzhov Signet")
            check(activateMana("Plains"))
            check(activateMana("Orzhov Signet"))

            castIsOffered("Divination") shouldBe true
            check(castSpellByName("Divination"))

            assertSoftly {
                human.hand.card("Divination")
                game().stack.isEmpty shouldBe true
                human.manaPool.map { it.sourceCard.name } shouldBe listOf("Orzhov Signet", "Orzhov Signet")
                allMessages.latestHumanManaPool().map { it.srcInstanceId to it.color } shouldContainExactlyInAnyOrder
                    listOf(signetIid to ManaColor.White_afc9, signetIid to ManaColor.Black_afc9)
                tappedNames() shouldContainExactlyInAnyOrder listOf("Plains", "Orzhov Signet")
            }
        }

        // Necropotence costs {B}{B}{B}. The bound counts both Swamps and the Signet's black, but the Signet's {1}
        // needs one of the Swamps, so at most two black can be made. Automatic payment taps both Swamps and stops.
        val necropotence =
            puzzle
                .replace("humanhand=Divination", "humanhand=Necropotence")
                .replace("humanbattlefield=Orzhov Signet;Plains;Plains;Flooded Grove", "humanbattlefield=Orzhov Signet;Swamp;Swamp")
        session("a failed cast untaps the lands it tapped before it stopped", puzzle = necropotence, fullControl = true) {
            castIsOffered("Necropotence") shouldBe true
            val taps = TapProbe().also { game().subscribeToEvents(it) }
            check(castSpellByName("Necropotence"))

            assertSoftly {
                taps.tapped shouldContainExactly listOf("Swamp", "Swamp")
                human.hand.card("Necropotence")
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
