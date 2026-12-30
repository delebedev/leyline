package leyline.match

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import leyline.IntegrationTag
import leyline.bridge.bootstrap.GameBootstrap
import leyline.bridge.types.SeatId
import leyline.config.EngineSettings
import leyline.domain.DeckCard
import leyline.domain.deck.DeckCards
import leyline.domain.deck.DeckSource
import leyline.game.InMemoryCardRepository
import leyline.game.bundle.LifecycleMessageMaterializer
import leyline.game.state.GameBridge

// Forge must have prepared and dealt both decks on the match loop before we inspect either seat.
@Suppress("TierPlacementCheck")
class DeckPrintingStartupTest :
    FunSpec({
        tags(IntegrationTag)
        beforeSpec { GameBootstrap.initializeCardDatabase(quiet = true) }

        // protocol: Card.printing
        test("each seat keeps its own submitted Forest printing in the deck and private deal") {
            val repo = InMemoryCardRepository()
            val ids = listOf(71001, 71002)
            ids.forEach { repo.register(it, "Forest") }
            val bridge = GameBridge(cardRepository = repo, engineSettings = EngineSettings(mulliganWaitMs = 10_000L))

            fun deck(id: Int) = DeckSource.Cards(DeckCards(listOf(DeckCard(id, 60))))
            val match = Match("mirror", bridge)
            try {
                match.start(seed = 1L, deck1 = deck(ids.first()), deck2 = deck(ids.last()))
                ids.forEachIndexed { index, id ->
                    val seat = SeatId(index + 1)
                    bridge.getDeckGrpIds(seat) shouldBe List(60) { id }
                    val (messages, _) = LifecycleMessageMaterializer.dealHand(6, 2, bridge, seat)
                    val objects = messages.single().gameStateMessage.gameObjectsList
                    objects.map { it.grpId } shouldBe List(7) { id }
                    objects.map { it.overlayGrpId } shouldBe List(7) { id }
                }
            } finally {
                match.close()
            }
        }
    })
