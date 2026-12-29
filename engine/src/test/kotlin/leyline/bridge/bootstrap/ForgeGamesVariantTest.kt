package leyline.bridge.bootstrap

import forge.card.ColorSet
import forge.deck.Deck
import forge.deck.DeckSection
import forge.game.GameType
import forge.player.PlayerControllerHuman
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import leyline.bridge.types.SeatId
import leyline.domain.deck.DeckSource
import leyline.testkit.BoardTest

class ForgeGamesVariantTest :
    BoardTest({
        test("draft uses Forge Limited rules for two human decks with sideboards and drafted duplicates") {
            val first = DeckLoader.load(DeckSource.ForgeText("34 Mountain\n6 Shock\nSideboard\n3 Negate"))
            val second = DeckLoader.load(DeckSource.ForgeText("35 Forest\n5 Giant Growth\nSideboard\n2 Naturalize"))
            val game = ForgeGames.createDeckGame(listOf(first, second), "draft", setOf(SeatId(1), SeatId(2)))
            val registeredDecks = game.match.players.map { it.deck }
            val format = game.rules.gameType.deckFormat

            assertSoftly {
                game.rules.gameType shouldBe GameType.Draft
                game.players.map { it.controller is PlayerControllerHuman } shouldBe listOf(true, true)
                registeredDecks.map { it.main.countAll() } shouldBe listOf(40, 40)
                registeredDecks.map { it.get(DeckSection.Sideboard).countAll() } shouldBe listOf(3, 2)
                registeredDecks.map { it.main.countByName("Shock") } shouldBe listOf(6, 0)
                registeredDecks.map { format.getDeckConformanceProblem(it) } shouldBe listOf(null, null)
            }
        }

        test("ordinary deck games still use Constructed rules") {
            val defaultGame = ForgeGames.createDeckGame(listOf(Deck(), Deck()))
            val standardGame = ForgeGames.createDeckGame(listOf(Deck(), Deck()), "standard")

            assertSoftly {
                defaultGame.rules.gameType shouldBe GameType.Constructed
                standardGame.rules.gameType shouldBe GameType.Constructed
            }
        }

        test("a commander's extra deck color is on the deck each player starts with") {
            val list = DeckSource.ForgeText("[Commander]\n1 Tolabow, Loch Rascal\n[Deck]\n98 Island\n1 Lightning Bolt")
            val game = ForgeGames.createDeckGame(List(2) { DeckLoader.load(list) }, "commander")

            game.players.map { player -> player.registeredPlayer.commanders.map { it.markedColors } } shouldBe
                List(2) { listOf(ColorSet.fromNames("red")) }
        }
    })
