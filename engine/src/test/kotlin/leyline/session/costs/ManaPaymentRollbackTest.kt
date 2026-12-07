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
 * the Signet's floating mana it spent, and a land it tapped before it stopped.
 */
class ManaPaymentRollbackTest :
    SessionTest({
        beforeSpec {
            GameBootstrap.initializeCardDatabase(quiet = true)
            TestCardRegistry.ensureRegistered()
            TestCardRegistry.ensureCardRegistered("Orzhov Signet")
            TestCardRegistry.ensureCardRegistered("Gilded Lotus")
            TestCardRegistry.ensureCardRegistered("Thought-Knot Seer")
            TestCardRegistry.ensureCardRegistered("Necropotence")
            TestCardRegistry.ensureCardRegistered("Swamp")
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

            castIsOffered("Thought-Knot Seer") shouldBe true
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

        // Necropotence costs {B}{B}{B}; the offer counts both Signet mana toward black, but the Signet makes one
        // (#1231). Automatic payment taps the Swamp for the first {B}, finds no source for the next, and stops.
        val necropotence =
            puzzle
                .replace("humanhand=Thought-Knot Seer", "humanhand=Necropotence")
                .replace("humanbattlefield=Orzhov Signet;Plains;Plains;Gilded Lotus", "humanbattlefield=Orzhov Signet;Swamp;Plains")
        session("a failed cast untaps the land it tapped before it stopped", puzzle = necropotence, fullControl = true) {
            castIsOffered("Necropotence") shouldBe true
            val taps = TapProbe().also { game().subscribeToEvents(it) }
            check(castSpellByName("Necropotence"))

            assertSoftly {
                taps.tapped shouldContainExactly listOf("Swamp")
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
