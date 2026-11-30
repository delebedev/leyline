package leyline.behavior.cards

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.delay
import leyline.bridge.types.SeatId
import leyline.testkit.SessionTest

class CranialExtractionTest :
    SessionTest({
        val puzzle =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanhand=Cranial Extraction
            humanbattlefield=Swamp;Swamp;Swamp;Swamp
            humanlibrary=Swamp;Swamp;Swamp
            aihand=Grizzly Bears
            ailibrary=Forest;Grizzly Bears;Forest
            """.trimIndent()

        session("A name answered after the action timeout names the card and the game continues", puzzle = puzzle, fullControl = true) {
            val actions = bridge.actionBridge(SeatId(1))
            val configuredTimeout = actions.getTimeoutMs()
            actions.setTimeoutMs(ACTION_TIMEOUT_MS)
            castSpellUntilSelectTargetsReq("Cranial Extraction")
            selectTargets(listOf(SeatId(2).value))
            passUntil(maxPasses = 4) { pendingPrompt()?.hasStringInputReq() == true } shouldBe true
            delay(3 * ACTION_TIMEOUT_MS)
            respondToCardName("Grizzly Bears")
            // Only the name wait outlives the short timeout; later priority windows keep the configured one.
            actions.setTimeoutMs(configuredTimeout)
            val hand = checkNotNull(pendingPrompt()?.takeIf { it.hasSelectNReq() }) { "Expected the hand selection" }.selectNReq
            respondToSelectN(hand.idsList.take(hand.maxSel))
            val library = checkNotNull(pendingPrompt()?.takeIf { it.hasSearchReq() }) { "Expected the library search" }.searchReq
            respondToSearch(library.itemsSoughtList.toList())
            passUntilResolved()
            assertSoftly {
                isGameOver() shouldBe false
                ai.getZone(ZoneType.Hand).cards.map { it.name } shouldBe emptyList()
                ai.getZone(ZoneType.Library).cards.map { it.name } shouldBe listOf("Forest", "Forest")
                ai.getZone(ZoneType.Exile).cards.map { it.name } shouldBe listOf("Grizzly Bears", "Grizzly Bears")
            }
        }

        session("Conceding while the name is pending ends the game", puzzle = puzzle, fullControl = true) {
            castSpellUntilSelectTargetsReq("Cranial Extraction")
            selectTargets(listOf(SeatId(2).value))
            passUntil(maxPasses = 4) { pendingPrompt()?.hasStringInputReq() == true } shouldBe true
            concede()
            assertSoftly {
                allMessages.any { it.hasIntermissionReq() } shouldBe true
                ai.getZone(ZoneType.Hand).cards.map { it.name } shouldBe listOf("Grizzly Bears")
            }
        }
    })

private const val ACTION_TIMEOUT_MS = 500L
