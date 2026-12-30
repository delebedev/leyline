package leyline.board.zones

import forge.card.CardStateName
import forge.game.ability.AbilityKey
import forge.game.card.CardFactory
import forge.game.event.GameEventSpellAbilityCast
import forge.game.zone.ZoneType
import io.kotest.matchers.shouldBe
import leyline.bridge.bootstrap.ForgeGames
import leyline.bridge.types.ForgeCardId
import leyline.domain.DeckCard
import leyline.domain.deck.DeckCards
import leyline.domain.deck.DeckSource
import leyline.game.bundle.LogicalSequencePlanner
import leyline.game.data.ForgeCardRepository
import leyline.game.data.registerPrinting
import leyline.game.seedDiffBaseline
import leyline.game.snapshot.SnapshotCapture
import leyline.game.state.GameBridge
import leyline.testkit.Board
import leyline.testkit.BoardTest

class DeckPrintingTest :
    BoardTest({
        fun printedBoard(vararg names: String): Pair<Board, List<Int>> {
            val cards = ForgeCardRepository.open()
            val ids = names.mapIndexed { index, name -> cards.registerPrinting(index, name, "ABC", "01$index") }
            val source = DeckSource.Cards(DeckCards(ids.map { DeckCard(it, 1) }))
            val counter = LogicalSequencePlanner(initialGsId = 20, initialMsgId = 0)
            val bridge = GameBridge(initialSequence = counter.snapshot(), cardRepository = cards)
            useBridge(bridge)
            val game = ForgeGames.createGame()
            bridge.wrapGame(game)
            val board = Board(bridge, game, counter)
            names.forEach { board.addCard(it, board.human, ZoneType.Library) }
            bridge.deckPrintings.load(listOf(source), cards)
            bridge.bindDeckPrintings()
            bridge.seedDiffBaseline(game, counter.currentGsId())
            return board to ids
        }

        // protocol: Card.printing
        test("the submitted printing survives a shuffle, draw and play without marking later copies") {
            val (board, ids) = printedBoard("Forest")
            val selected = ids.single()
            val bridge = board.bridge
            val cards = bridge.cardRepository
            val land = board.human.getCardsIn(ZoneType.Library).single()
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

        test("a cast keeps the submitted printing in hand, on the stack and in play") {
            val (board, ids) = printedBoard("Grizzly Bears")
            val (draw, hand) = board.transferCard("Grizzly Bears") { card, g -> g.action.moveToHand(card, null) }
            draw.gameObjectsList.single { it.instanceId == hand }.grpId shouldBe ids.single()
            val (cast, stack) =
                board.transferCard("Grizzly Bears") { card, g ->
                    val ability = card.firstSpellAbility
                    ability.activatingPlayer = board.human
                    ability.hostCard = g.action.moveToStack(card, ability)
                    g.fireEvent(GameEventSpellAbilityCast(ability, null, 0))
                }
            val spell = cast.gameObjectsList.single { it.instanceId == stack }
            (spell.grpId to spell.overlayGrpId) shouldBe (ids.single() to ids.single())
            val creature = board.game.getCardsIn(ZoneType.Stack).single()
            val play = board.snapshotDiff { board.game.action.moveToPlay(creature, null, AbilityKey.newMap()) }
            play.gameObjectsList.single { it.instanceId == board.instanceId(creature.id) }.grpId shouldBe ids.single()
        }

        test("a foretold card keeps the owner's printing in exile") {
            val (board, ids) = printedBoard("Behold the Multiverse")
            val (draw, hand) = board.transferCard("Behold the Multiverse") { c, g -> g.action.moveToHand(c, null) }
            draw.gameObjectsList.single { it.instanceId == hand }.grpId shouldBe ids.single()
            val (exile, hidden) =
                board.transferCard("Behold the Multiverse") { c, g ->
                    val exiled = g.action.exile(c, null, AbilityKey.newMap())
                    exiled.turnFaceDown(true)
                    exiled.setForetold(true)
                    exiled.addMayLookFaceDownExile(exiled.owner)
                }
            val row = exile.gameObjectsList.single { it.instanceId == hidden }
            (row.grpId to row.overlayGrpId) shouldBe (ids.single() to 3)
        }

        test("Delver transforms into its own printing's back face") {
            val (board, ids) = printedBoard("Delver of Secrets")
            val card = board.game.action.moveToPlay(board.human.getCardsIn(ZoneType.Library).single(), null, AbilityKey.newMap())
            val front = ids.single()
            val back =
                board.bridge.cardRepository
                    .findLinkedFaces(front)
                    .single()

            fun faces(): Pair<Int, Int> {
                val row = SnapshotCapture.run(board.game, board.bridge, "faces", 0).objects.getValue(ForgeCardId(card.id))
                return row.grpId to row.othersideGrpId
            }
            faces() shouldBe (front to back)
            card.setState(CardStateName.Backside, true)
            faces() shouldBe (back to front)
        }

        for (onTop in listOf(true, false)) {
            test("a merged permanent shows the top printing when Gemrazer is on top = $onTop") {
                val (board, ids) = printedBoard("Paradise Druid", "Gemrazer")
                val library = board.human.getCardsIn(ZoneType.Library)
                val host = library.single { it.name == "Gemrazer" }
                val target = board.game.action.moveToPlay(library.single { it.name == "Paradise Druid" }, null, AbilityKey.newMap())
                target.addMergedCard(target)
                if (onTop) target.addMergedCardToTop(host) else target.addMergedCard(host)
                target.mutatedTimestamp = board.game.nextTimestamp
                target.addCloneState(CardFactory.getMutatedCloneStates(target, host.firstSpellAbility), target.mutatedTimestamp)
                val row = SnapshotCapture.run(board.game, board.bridge, "merged", 0).objects.getValue(ForgeCardId(target.id))
                row.grpId shouldBe if (onTop) ids.last() else ids.first()
            }
        }
    })
