package leyline.copilot

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import leyline.game.data.CardRepository
import leyline.testkit.SessionTest
import leyline.testkit.TestCardRegistry
import wotc.mtgo.gre.external.messaging.Messages.GameObjectInfo
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.Visibility
import wotc.mtgo.gre.external.messaging.Messages.ZoneType as WireZoneType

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
                val hydrated = SnapshotHydration.hydrateWithReport(state(), 1, TestCardRegistry.repo)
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

        // Mox Diamond discards a land as it enters, and a rebuild places permanents after hands.
        for (shown in listOf(false, true)) {
            val card = if (shown) "a shown card Forge does not know" else "a hidden card"
            session("an opponent's Mox Diamond takes no card from the rebuilt hand: $card", puzzle = board("aihand=Hill Giant")) {
                val hillGiant = TestCardRegistry.ensureCardRegistered("Hill Giant")
                val names =
                    object : CardRepository by TestCardRegistry.repo {
                        override fun findNameByGrpId(grpId: Int): String? =
                            if (grpId == hillGiant) "A Card Without Rules" else TestCardRegistry.repo.findNameByGrpId(grpId)
                    }
                val hidden = state()
                val hand = hidden.zonesList.single { it.type == WireZoneType.Hand && it.ownerSeatId == 2 }
                val board =
                    if (shown) withOpponentCard(hidden, "Hill Giant", hand.objectInstanceIdsList.single(), WireZoneType.Hand) else hidden
                val gsm = withOpponentCard(board, "Mox Diamond", 900, WireZoneType.Battlefield)
                val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, names)
                try {
                    val opponent = hydrated.bridge.getGame()!!.players[1]
                    assertSoftly {
                        opponent.getZone(ZoneType.Hand).size() shouldBe 1
                        opponent.getZone(ZoneType.Graveyard).size() shouldBe 0
                        opponent.getZone(ZoneType.Battlefield).cards.map { it.name } shouldContain "Mox Diamond"
                        SnapshotConsult
                            .consult(gsm, allMessages.last { it.hasActionsAvailableReq() }, 1, names)
                            .proposal.intent shouldBe "cast"
                    }
                } finally {
                    hydrated.bridge.teardownResources()
                }
            }
        }
    })

/** [gsm] with the opponent's card [name] shown in [zoneType] as [id]. */
private fun withOpponentCard(
    gsm: GameStateMessage,
    name: String,
    id: Int,
    zoneType: WireZoneType,
): GameStateMessage {
    val index = gsm.zonesList.indexOfFirst { it.type == zoneType && (zoneType != WireZoneType.Hand || it.ownerSeatId == 2) }
    val zone = gsm.getZones(index).toBuilder()
    if (id !in zone.objectInstanceIdsList) zone.addObjectInstanceIds(id)
    return gsm
        .toBuilder()
        .setZones(index, zone)
        .addGameObjects(
            GameObjectInfo
                .newBuilder()
                .setInstanceId(id)
                .setGrpId(TestCardRegistry.ensureCardRegistered(name))
                .setType(GameObjectType.Card)
                .setZoneId(zone.zoneId)
                .setVisibility(Visibility.Public)
                .setOwnerSeatId(2)
                .setControllerSeatId(2),
        ).build()
}
