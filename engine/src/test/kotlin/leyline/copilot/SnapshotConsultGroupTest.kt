package leyline.copilot

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import leyline.game.mapping.PromptIds
import leyline.game.mapping.ZoneIds
import leyline.testkit.SessionTest
import leyline.testkit.TestCardRegistry
import leyline.testkit.londonMulligan
import leyline.testkit.piles
import wotc.mtgo.gre.external.messaging.Messages.ClientToGREMessage
import wotc.mtgo.gre.external.messaging.Messages.GameObjectInfo
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.GroupType
import wotc.mtgo.gre.external.messaging.Messages.Phase
import wotc.mtgo.gre.external.messaging.Messages.PlayerInfo
import wotc.mtgo.gre.external.messaging.Messages.SubZoneType
import wotc.mtgo.gre.external.messaging.Messages.TurnInfo
import wotc.mtgo.gre.external.messaging.Messages.Visibility
import wotc.mtgo.gre.external.messaging.Messages.ZoneInfo
import wotc.mtgo.gre.external.messaging.Messages.ZoneType

/** GroupReq consults that ask Forge AI: the London mulligan's bottom cards and a piles split. */
class SnapshotConsultGroupTest :
    SessionTest({

        test("a piles split names Forge AI's first pile") {
            // Liliana of the Veil separates the opponent's permanents.
            // Forge AI's first pile holds the highest and lowest mana values (Serra Angel, Forest);
            // the unweighed default puts every permanent in the first pile.
            val permanents =
                listOf(
                    GroupCard(301, "Grizzly Bears", ZoneIds.BATTLEFIELD, seat = 2),
                    GroupCard(302, "Serra Angel", ZoneIds.BATTLEFIELD, seat = 2),
                    GroupCard(303, "Llanowar Elves", ZoneIds.BATTLEFIELD, seat = 2),
                    GroupCard(304, "Hill Giant", ZoneIds.BATTLEFIELD, seat = 2),
                    GroupCard(305, "Forest", ZoneIds.BATTLEFIELD, seat = 2),
                )
            val gsm = groupGsm(permanents + GroupCard(LILIANA_ID, "Liliana of the Veil", ZoneIds.BATTLEFIELD))
            val prompt =
                piles(
                    permanents.map { it.instanceId },
                    cardId = LILIANA_ID,
                    promptId = PromptIds.GROUP_PILES_PERMANENTS,
                    faceDownFirst = false,
                )
            val result = SnapshotConsult.consult(gsm, prompt, 1, TestCardRegistry.repo)

            val resp = decodeGroup(result.proposal.responses.single()).groupResp
            assertSoftly {
                result.proposal.intent shouldBe "group"
                result.proposal.reason shouldBe null
                result.proposal.responseIds.toSet() shouldBe setOf(302, 305)
                resp.groupType shouldBe GroupType.Arbitrary
                resp.groupsList.map { it.idsList.toSet() } shouldBe listOf(setOf(302, 305), setOf(301, 303, 304))
                resp.groupsList.map { it.zoneType } shouldBe listOf(ZoneType.None_a5ce, ZoneType.None_a5ce)
            }
        }

        test("a piles split for an opponent's card takes the marked default") {
            // Rebuilding the opponent's ability would make this seat its activator, so Forge AI is not asked.
            val permanents =
                listOf(
                    GroupCard(301, "Grizzly Bears", ZoneIds.BATTLEFIELD),
                    GroupCard(302, "Serra Angel", ZoneIds.BATTLEFIELD),
                    GroupCard(303, "Llanowar Elves", ZoneIds.BATTLEFIELD),
                )
            val gsm = groupGsm(permanents + GroupCard(LILIANA_ID, "Liliana of the Veil", ZoneIds.BATTLEFIELD, seat = 2))
            val prompt =
                piles(
                    permanents.map { it.instanceId },
                    cardId = LILIANA_ID,
                    promptId = PromptIds.GROUP_PILES_PERMANENTS,
                    faceDownFirst = false,
                )
            val result = SnapshotConsult.consult(gsm, prompt, 1, TestCardRegistry.repo)

            result.proposal.reason shouldBe "unconsidered: every card in the first pile; no choice was weighed"
        }

        test("a London mulligan puts Forge AI's bottom card on the bottom") {
            // Forge AI bottoms one of the four Forests; the unweighed default bottoms the last card,
            // Llanowar Elves.
            val hand =
                listOf(
                    GroupCard(281, "Forest", ZoneIds.P1_HAND),
                    GroupCard(282, "Forest", ZoneIds.P1_HAND),
                    GroupCard(283, "Forest", ZoneIds.P1_HAND),
                    GroupCard(284, "Craterhoof Behemoth", ZoneIds.P1_HAND),
                    GroupCard(285, "Grizzly Bears", ZoneIds.P1_HAND),
                    GroupCard(286, "Forest", ZoneIds.P1_HAND),
                    GroupCard(287, "Llanowar Elves", ZoneIds.P1_HAND),
                )
            val ids = hand.map { it.instanceId }
            val result = SnapshotConsult.consult(groupGsm(hand), londonMulligan(ids, bottom = 1), 1, TestCardRegistry.repo)

            val resp = decodeGroup(result.proposal.responses.single()).groupResp
            val bottom = resp.groupsList[1].idsList
            assertSoftly {
                result.proposal.reason shouldBe null
                resp.groupType shouldBe GroupType.Ordered
                resp.groupsList.map { it.zoneType to it.subZoneType } shouldBe
                    listOf(ZoneType.Hand to SubZoneType.Top, ZoneType.Library to SubZoneType.Bottom)
                bottom.size shouldBe 1
                listOf(281, 282, 283, 286) shouldContain bottom.first()
                result.proposal.responseIds shouldBe bottom
                resp.groupsList[0].idsList shouldBe ids - bottom.toSet()
            }
        }
    })

private const val LILIANA_ID = 372

private data class GroupCard(
    val instanceId: Int,
    val name: String,
    val zone: Int,
    val seat: Int = 1,
)

private fun decodeGroup(hex: String): ClientToGREMessage {
    val bytes = ByteArray(hex.length / 2) { index -> hex.substring(index * 2, index * 2 + 2).toInt(16).toByte() }
    return ClientToGREMessage.parseFrom(bytes)
}

/** Seat 1's main phase with [cards] in place: battlefield, seat 1's hand and seat 1's library. */
private fun groupGsm(cards: List<GroupCard>): GameStateMessage {
    val objects =
        cards.map { card ->
            GameObjectInfo
                .newBuilder()
                .setInstanceId(card.instanceId)
                .setGrpId(TestCardRegistry.ensureCardRegistered(card.name))
                .setType(GameObjectType.Card)
                .setZoneId(card.zone)
                .setVisibility(if (card.zone == ZoneIds.BATTLEFIELD) Visibility.Public else Visibility.Private)
                .setOwnerSeatId(card.seat)
                .setControllerSeatId(card.seat)
                .addViewers(card.seat)
                .build()
        }

    fun zone(
        id: Int,
        type: ZoneType,
        visibility: Visibility,
    ) = ZoneInfo
        .newBuilder()
        .setZoneId(id)
        .setType(type)
        .setVisibility(visibility)
        .apply { if (id != ZoneIds.BATTLEFIELD) setOwnerSeatId(1).addViewers(1) }
        .addAllObjectInstanceIds(objects.filter { it.zoneId == id }.map { it.instanceId })
        .build()

    return GameStateMessage
        .newBuilder()
        .setGameStateId(308)
        .setTurnInfo(
            TurnInfo
                .newBuilder()
                .setPhase(Phase.Main1_a549)
                .setTurnNumber(5)
                .setActivePlayer(1)
                .setPriorityPlayer(1)
                .setDecisionPlayer(1),
        ).addPlayers(PlayerInfo.newBuilder().setSystemSeatNumber(1).setLifeTotal(20))
        .addPlayers(PlayerInfo.newBuilder().setSystemSeatNumber(2).setLifeTotal(20))
        .addZones(zone(ZoneIds.BATTLEFIELD, ZoneType.Battlefield, Visibility.Public))
        .addZones(zone(ZoneIds.P1_HAND, ZoneType.Hand, Visibility.Private))
        .addZones(zone(ZoneIds.P1_LIBRARY, ZoneType.Library, Visibility.Hidden))
        .addAllGameObjects(objects)
        .build()
}
