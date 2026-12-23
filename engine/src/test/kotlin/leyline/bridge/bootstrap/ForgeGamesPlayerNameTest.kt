package leyline.bridge.bootstrap

import forge.deck.Deck
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.shouldBe
import leyline.game.state.GameBridge
import leyline.testkit.BoardTest
import leyline.testkit.TestCardRegistry

class ForgeGamesPlayerNameTest :
    BoardTest({

        test("the human player keeps a name, so protection from a chosen player parses") {
            val bridge = GameBridge(cardRepository = TestCardRegistry.repo)
            useBridge(bridge)
            val game = ForgeGames.createDeckGame(listOf(Deck(), Deck()))
            bridge.wrapGame(game)
            val (human, ai) = game.players

            // True-Name Nemesis: "protection from the chosen player" builds its keyword from the player's name.
            val nemesis = addCard("True-Name Nemesis", ai, ZoneType.Battlefield)
            val shock = addCard("Shock", human, ZoneType.Hand)
            nemesis.setChosenPlayer(human)
            game.action.checkStaticAbilities()

            assertSoftly {
                human.name shouldBe "Human"
                nemesis.canBeTargetedBy(shock.firstSpellAbility).shouldBeFalse()
            }
        }
    })
