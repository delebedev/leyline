package leyline.board.zones

import forge.game.ability.AbilityKey
import forge.game.zone.ZoneType
import io.kotest.matchers.shouldBe
import leyline.bridge.bootstrap.ForgeGames
import leyline.domain.DeckCard
import leyline.domain.deck.DeckCards
import leyline.domain.deck.DeckSource
import leyline.game.bundle.LogicalSequencePlanner
import leyline.game.data.ForgeCardRepository
import leyline.game.data.registerPrinting
import leyline.game.seedDiffBaseline
import leyline.game.state.GameBridge
import leyline.testkit.Board
import leyline.testkit.BoardTest

class DeckPrintingTest :
    BoardTest({
        // protocol: Card.printing
        test("the submitted printing survives a shuffle, draw and play without marking later copies") {
            val cards = ForgeCardRepository.open()
            val selected = cards.registerPrinting(5, "Forest", "ABC", "015")
            val source = DeckSource.Cards(DeckCards(listOf(DeckCard(selected, 1))))
            val counter = LogicalSequencePlanner(initialGsId = 20, initialMsgId = 0)
            val bridge = GameBridge(initialSequence = counter.snapshot(), cardRepository = cards)
            useBridge(bridge)
            val game = ForgeGames.createGame()
            bridge.wrapGame(game)
            val board = Board(bridge, game, counter)
            val land = board.addCard("Forest", board.human, ZoneType.Library)
            bridge.deckPrintings.load(listOf(source), cards)
            bridge.bindDeckPrintings()
            bridge.seedDiffBaseline(game, counter.currentGsId())
            board.snapshotDiff { board.human.shuffle(null) }
            val (draw, inHand) = board.transferCard("Forest") { card, g -> g.action.moveToHand(card, null) }
            draw.gameObjectsList.single { it.instanceId == inHand }.grpId shouldBe selected
            val (play, inPlay) =
                board.transferCard("Forest") { card, g ->
                    g.action.moveToPlay(card, null, AbilityKey.newMap())
                }
            play.gameObjectsList.single { it.instanceId == inPlay }.grpId shouldBe selected
            board.instanceId(land.id) shouldBe inPlay
            val extra = board.addCard("Forest", board.human, ZoneType.Hand)
            bridge.resolveGrpId(extra) shouldBe cards.findGrpIdByName("Forest")
        }
    })
