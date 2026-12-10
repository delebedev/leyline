package leyline.mechanics.sacrificecost

import forge.game.zone.ZoneType
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldNotBeEmpty
import leyline.bridge.getAllCastableAbilities
import leyline.game.mapping.ActionMapper
import leyline.game.snapshot.SnapshotCapture
import leyline.testkit.BoardTest
import leyline.testkit.PlayerZone
import leyline.testkit.humanPlayer
import wotc.mtgo.gre.external.messaging.Messages.ActionType

class DargoOfferTest :
    BoardTest({
        test("Dargo is offered when sacrificing artifacts for its additional cost makes it affordable") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Mountain", human, ZoneType.Battlefield)
                    repeat(3) { addCard("Mind Stone", human, ZoneType.Battlefield) }
                    addCard("Dargo, the Shipwrecker", human, ZoneType.Hand)
                }
            val human = game.humanPlayer
            val card = human.getZone(ZoneType.Hand).cards.first { it.name == "Dargo, the Shipwrecker" }
            withClue("Forge surfaces a castable ability") { getAllCastableAbilities(card, human).shouldNotBeEmpty() }

            val iid = PlayerZone(human, ZoneType.Hand).iid("Dargo, the Shipwrecker")
            val actions = ActionMapper.buildFromSnapshot(1, SnapshotCapture.run(game, b, "test", 0), b)
            withClue("ActionMapper offers Cast") { actions.actionsList.filter { it.actionType == ActionType.Cast && it.instanceId == iid }.shouldNotBeEmpty() }
        }
    })
