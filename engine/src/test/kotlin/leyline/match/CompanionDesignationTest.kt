package leyline.match

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import leyline.IntegrationTag
import leyline.bridge.bootstrap.GameBootstrap
import leyline.config.EngineSettings
import leyline.domain.DeckCard
import leyline.domain.deck.DeckCards
import leyline.domain.deck.DeckSource
import leyline.game.state.GameBridge
import leyline.testkit.TestCardRegistry

/** A deck that names its companion gets that one, on the player's seat and the AI's. */
class CompanionDesignationTest :
    FunSpec({
        tags(IntegrationTag)

        beforeSpec { GameBootstrap.initializeCardDatabase(quiet = true) }

        // Both companions are eligible for an all-Plains deck; each seat gets the one its deck names.
        val companions = listOf("Lurrus of the Dream-Den", "Jegantha, the Wellspring")
        companions.forEach { designated ->
            test("each seat's companion is the one its deck designates: $designated") {
                val deck =
                    DeckSource.Cards(
                        DeckCards(
                            mainDeck = listOf(DeckCard(TestCardRegistry.ensureCardRegistered("Plains"), 60)),
                            sideboard = companions.map { DeckCard(TestCardRegistry.ensureCardRegistered(it), 1) },
                            companions = listOf(DeckCard(TestCardRegistry.ensureCardRegistered(designated), 1)),
                        ),
                    )
                val bridge = GameBridge(cardRepository = TestCardRegistry.repo, engineSettings = EngineSettings(mulliganWaitMs = 2_000L))
                val match = Match("companion-designated", bridge)
                try {
                    match.start(seed = 42L, deck1 = deck, deck2 = deck)
                    val game = bridge.getGame().shouldNotBeNull()
                    assertSoftly {
                        game.players.forEach { player ->
                            player.getCardsIn(ZoneType.Command).filter { it.isCreature }.map { it.name } shouldBe listOf(designated)
                            player.getCardsIn(ZoneType.Sideboard).map { it.name } shouldBe companions - designated
                        }
                    }
                } finally {
                    match.close()
                }
            }
        }
    })
