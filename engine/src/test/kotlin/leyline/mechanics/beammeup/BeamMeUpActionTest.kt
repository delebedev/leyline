package leyline.mechanics.beammeup

import forge.game.Game
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNot
import leyline.game.data.KeywordAbilityIds
import leyline.game.mapping.ActionMapper
import leyline.game.snapshot.SnapshotCapture
import leyline.game.state.GameBridge
import leyline.testkit.BoardTest
import leyline.testkit.beAltCostOffer
import leyline.testkit.humanPlayer
import leyline.testkit.offerAltCost
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.ActionsAvailableReq

class BeamMeUpActionTest :
    BoardTest({
        test("a beam me up card in the graveyard is offered as a cast for its beam me up cost") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    repeat(3) { addCard("Island", human, ZoneType.Battlefield) }
                    addCard("Grizzly Bears", human, ZoneType.Battlefield)
                    addCard("Open Communications", human, ZoneType.Graveyard)
                }
            val iid = game.humanPlayer.graveyard.iid("Open Communications")
            val beamGrpId = beamMeUpAbilityGrpId(b, "Open Communications")

            val offer =
                actions(b, game).actionsList.singleOrNull {
                    it.actionType == ActionType.Cast && it.instanceId == iid
                }

            offer should beAltCostOffer(beamGrpId)
            assertSoftly(checkNotNull(offer)) {
                alternativeGrpId shouldBe beamGrpId
                alternativeSourceZcid shouldBe iid
                manaCostList.sumOf { it.count } shouldBe 3
            }
        }

        test("a beam me up card is not offered without a creature to return") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    repeat(3) { addCard("Island", human, ZoneType.Battlefield) }
                    addCard("Open Communications", human, ZoneType.Graveyard)
                }
            val iid = game.humanPlayer.graveyard.iid("Open Communications")

            val actions = actions(b, game)

            actions.actionsList.filter { it.instanceId == iid }.shouldBeEmpty()
            actions shouldNot offerAltCost(beamMeUpAbilityGrpId(b, "Open Communications"))
        }

        test("a beam me up cost the player cannot pay in mana is not offered as an active cast") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    repeat(2) { addCard("Island", human, ZoneType.Battlefield) }
                    addCard("Grizzly Bears", human, ZoneType.Battlefield)
                    addCard("Open Communications", human, ZoneType.Graveyard)
                }
            val iid = game.humanPlayer.graveyard.iid("Open Communications")

            actions(b, game).actionsList.filter { it.instanceId == iid }.shouldBeEmpty()
        }
    })

private fun actions(
    bridge: GameBridge,
    game: Game,
): ActionsAvailableReq =
    ActionMapper.buildFromSnapshot(
        seatId = 1,
        snap = SnapshotCapture.run(game, bridge, "test", 0),
        bridge = bridge,
    )

private fun beamMeUpAbilityGrpId(
    bridge: GameBridge,
    cardName: String,
): Int {
    val repo = bridge.cardRepository
    return checkNotNull(repo.findKeywordAbilityGrpId(checkNotNull(repo.findGrpIdByName(cardName)), KeywordAbilityIds.BEAM_ME_UP))
}
