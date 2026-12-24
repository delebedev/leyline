package leyline.copilot

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import leyline.game.snapshot.GsmSnapshot
import leyline.testkit.SessionTest
import leyline.testkit.TestCardRegistry

/** The size of the opponent's hand is public, so a rebuilt board has it even though the cards are hidden. */
class OpponentHandConsultTest :
    SessionTest({
        fun board(opponentHand: String) =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanhand=Soul Search
            humanbattlefield=Plains;Swamp
            humanlibrary=Plains;Plains;Plains
            $opponentHand
            ailibrary=Forest;Forest;Forest
            """.trimIndent()

        for ((hand, size, intent) in listOf(
            Triple("aihand=Grizzly Bears;Shock;Hill Giant", 3, "cast"),
            Triple("", 0, "pass"),
        )) {
            session("Soul Search with $size cards in the opponent's hand: $intent", puzzle = board(hand)) {
                val prompt = allMessages.last { it.hasActionsAvailableReq() }
                val snapshot = GsmSnapshot.capture(game(), bridge, "consult", 0)
                val gsm = StateMapper.buildFromSnapshot(snapshot, 0, "consult", bridge, viewingSeatId = 1).gsm
                val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
                try {
                    assertSoftly {
                        consult("live", prompt).intent shouldBe intent
                        consult("snapshot", prompt).intent shouldBe intent
                        hydrated.bridge
                            .getGame()!!
                            .players[1]
                            .getZone(ZoneType.Hand)
                            .size() shouldBe size
                        hydrated.fidelity.features.single { it.feature == "opponent_hand" }.let {
                            it.status shouldBe if (size == 0) "carried" else "unknown"
                            it.count shouldBe size
                        }
                    }
                } finally {
                    hydrated.bridge.teardownResources()
                }
            }
        }
    })
