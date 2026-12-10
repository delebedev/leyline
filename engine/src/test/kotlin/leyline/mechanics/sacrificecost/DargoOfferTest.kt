package leyline.mechanics.sacrificecost

import forge.game.zone.ZoneType
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import leyline.bridge.getAllCastableAbilities
import leyline.game.mapping.ActionMapper
import leyline.game.snapshot.SnapshotCapture
import leyline.game.state.GameBridge
import leyline.testkit.BoardTest
import leyline.testkit.PlayerZone
import leyline.testkit.humanPlayer
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import forge.game.Game as ForgeGame

/**
 * A spell whose "sacrifice any number" additional cost reduces its mana cost is offered when some
 * number of sacrifices it can make leaves it affordable.
 */
class DargoOfferTest :
    BoardTest({
        fun castOffers(
            b: GameBridge,
            game: ForgeGame,
            cardName: String,
        ): List<Action> {
            val iid = PlayerZone(game.humanPlayer, ZoneType.Hand).iid(cardName)
            val actions = ActionMapper.buildFromSnapshot(1, SnapshotCapture.run(game, b, "test", 0), b)
            return actions.actionsList.filter { it.actionType == ActionType.Cast && it.instanceId == iid }
        }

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
            withClue("ActionMapper offers Cast") { castOffers(b, game, "Dargo, the Shipwrecker").shouldHaveSize(1) }
        }

        test("Dargo is not offered when sacrificing everything it can still leaves it unaffordable") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Mountain", human, ZoneType.Battlefield)
                    addCard("Mind Stone", human, ZoneType.Battlefield)
                    addCard("Dargo, the Shipwrecker", human, ZoneType.Hand)
                }
            castOffers(b, game, "Dargo, the Shipwrecker").shouldBeEmpty()
        }

        test("Dargo is not offered when the Treasures it would sacrifice are also the mana it needs") {
            val (b, game, _) =
                startPuzzleAtMain1(
                    """
                    [metadata]
                    Name:Dargo Treasure sacrifice
                    Goal:Win
                    Turns:3

                    [state]
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanhand=Dargo, the Shipwrecker
                    humanbattlefield=Mountain;T:c_a_treasure_sac;T:c_a_treasure_sac
                    humanlibrary=Island;Island;Island
                    ailibrary=Mountain;Mountain;Mountain
                    """.trimIndent(),
                )
            castOffers(b, game, "Dargo, the Shipwrecker").shouldBeEmpty()
        }

        test("Dargo is offered when a smaller sacrifice leaves a Treasure free to pay") {
            val (b, game, _) =
                startPuzzleAtMain1(
                    """
                    [metadata]
                    Name:Dargo Treasure spare
                    Goal:Win
                    Turns:3

                    [state]
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanhand=Dargo, the Shipwrecker
                    humanbattlefield=Island;Island;T:c_a_treasure_sac;T:c_a_treasure_sac;T:c_a_treasure_sac;T:c_a_treasure_sac
                    humanlibrary=Island;Island;Island
                    ailibrary=Mountain;Mountain;Mountain
                    """.trimIndent(),
                )
            castOffers(b, game, "Dargo, the Shipwrecker").shouldHaveSize(1)
        }

        test("Dargo is not offered when an Altar could sacrifice the permanents its cost needs") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Mountain", human, ZoneType.Battlefield)
                    addCard("Ashnod's Altar", human, ZoneType.Battlefield)
                    addCard("Grizzly Bears", human, ZoneType.Battlefield)
                    addCard("Dargo, the Shipwrecker", human, ZoneType.Hand)
                }
            castOffers(b, game, "Dargo, the Shipwrecker").shouldBeEmpty()
        }

        test("Dargo is offered when a Mind Stone is sacrificed and a Treasure pays its red") {
            val (b, game, _) =
                startPuzzleAtMain1(
                    """
                    [metadata]
                    Name:Dargo Mind Stone and Treasure
                    Goal:Win
                    Turns:3

                    [state]
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanhand=Dargo, the Shipwrecker
                    humanbattlefield=Island;Island;Island;Mind Stone;T:c_a_treasure_sac
                    humanlibrary=Island;Island;Island
                    ailibrary=Mountain;Mountain;Mountain
                    """.trimIndent(),
                )
            castOffers(b, game, "Dargo, the Shipwrecker").shouldHaveSize(1)
        }

        test("Dargo is offered when an Eldrazi Scion is sacrificed and a Treasure pays its red") {
            val (b, game, _) =
                startPuzzleAtMain1(
                    """
                    [metadata]
                    Name:Dargo Scion before Treasure
                    Goal:Win
                    Turns:3

                    [state]
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanhand=Dargo, the Shipwrecker
                    humanbattlefield=Island;Island;Island;Island;T:c_a_treasure_sac;T:c_1_1_eldrazi_scion_sac
                    humanlibrary=Island;Island;Island
                    ailibrary=Mountain;Mountain;Mountain
                    """.trimIndent(),
                )
            castOffers(b, game, "Dargo, the Shipwrecker").shouldHaveSize(1)
        }

        test("Torgaar is offered when sacrificing creatures for its additional cost makes it affordable") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    repeat(2) { addCard("Swamp", human, ZoneType.Battlefield) }
                    repeat(3) { addCard("Grizzly Bears", human, ZoneType.Battlefield) }
                    addCard("Torgaar, Famine Incarnate", human, ZoneType.Hand)
                }
            castOffers(b, game, "Torgaar, Famine Incarnate").shouldHaveSize(1)
        }
    })
