package leyline.copilot

import forge.game.card.CardLists
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import leyline.game.data.CardRepository
import leyline.testkit.SessionTest
import leyline.testkit.TestCardRegistry
import wotc.mtgo.gre.external.messaging.Messages.CardType
import wotc.mtgo.gre.external.messaging.Messages.GameObjectInfo
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.Int32Value
import wotc.mtgo.gre.external.messaging.Messages.PlayerInfo
import wotc.mtgo.gre.external.messaging.Messages.SubType
import wotc.mtgo.gre.external.messaging.Messages.TurnInfo
import wotc.mtgo.gre.external.messaging.Messages.ZoneInfo
import wotc.mtgo.gre.external.messaging.Messages.ZoneType
import forge.game.zone.ZoneType as ForgeZoneType

class SnapshotLibraryTest :
    SessionTest({

        val bears by lazy { TestCardRegistry.ensureCardRegistered("Grizzly Bears") }
        val shock by lazy { TestCardRegistry.ensureCardRegistered("Shock") }
        val forest by lazy { TestCardRegistry.ensureCardRegistered("Forest") }
        val deck by lazy { List(4) { bears } + List(3) { shock } + List(2) { forest } }

        fun library(
            hydrated: HydratedSnapshot,
            index: Int,
        ) = hydrated.bridge
            .getGame()
            .shouldNotBeNull()
            .players[index]
            .getZone(ForgeZoneType.Library)
            .cards

        test("deck list minus the seat's cards seen elsewhere becomes its library") {
            val gsm = boardWithSeenCards(ourLibrarySize = 6, opponentLibrarySize = 30)

            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo, deckCards = deck)
            try {
                assertSoftly {
                    library(hydrated, 0).groupingBy { it.name }.eachCount() shouldBe
                        mapOf("Grizzly Bears" to 3, "Shock" to 2, "Forest" to 1)
                    library(hydrated, 1).map { it.name }.distinct() shouldBe listOf(SnapshotLibrary.FILLER_CARD)
                    library(hydrated, 1).size shouldBe 30
                    hydrated.fidelity.features.single { it.feature == "library_contents" }.let {
                        it.status shouldBe "carried"
                        it.count shouldBe 6
                    }
                    hydrated.fidelity.features.single { it.feature == "library_order" }.let {
                        it.status shouldBe "unknown"
                        it.detail shouldBe "seat 1's library order is hidden; filler cards in seat 2's library"
                    }
                }
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("deck cards beyond the library's size are left out and reported") {
            val hydrated =
                SnapshotHydration.hydrateWithReport(
                    boardWithSeenCards(ourLibrarySize = 4, opponentLibrarySize = 30),
                    1,
                    TestCardRegistry.repo,
                    deckCards = deck,
                )
            try {
                library(hydrated, 0).size shouldBe 4
                hydrated.fidelity.features
                    .single { it.feature == "library_contents" }
                    .status shouldBe "unknown"
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("library cards the deck list does not account for are filler") {
            val hydrated =
                SnapshotHydration.hydrateWithReport(
                    boardWithSeenCards(ourLibrarySize = 8, opponentLibrarySize = 30),
                    1,
                    TestCardRegistry.repo,
                    deckCards = deck,
                )
            try {
                library(hydrated, 0).count { it.name == SnapshotLibrary.FILLER_CARD } shouldBe 2
                library(hydrated, 0).size shouldBe 8
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("without a deck list both libraries are five filler cards") {
            val gsm = boardWithSeenCards(ourLibrarySize = 6, opponentLibrarySize = 30)
            SnapshotHydration
                .toPuzzleLines(gsm, 1, TestCardRegistry.repo)
                .filter { it.contains("library=") } shouldBe
                listOf(
                    "humanlibrary=mountain;mountain;mountain;mountain;mountain",
                    "ailibrary=mountain;mountain;mountain;mountain;mountain",
                )

            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
            try {
                hydrated.fidelity.features.map { it.feature } shouldNotContain "library_contents"
                hydrated.fidelity.features
                    .single { it.feature == "library_order" }
                    .detail shouldBe "hidden libraries use filler cards"
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("a search for a creature card finds one from the deck") {
            val hydrated =
                SnapshotHydration.hydrateWithReport(
                    boardWithSeenCards(ourLibrarySize = 6, opponentLibrarySize = 30),
                    1,
                    TestCardRegistry.repo,
                    deckCards = deck,
                )
            try {
                val game = hydrated.bridge.getGame().shouldNotBeNull()
                val player = game.players[0]
                CardLists
                    .getValidCards(player.getCardsIn(ForgeZoneType.Library), "Creature.YouOwn", player, null, null)
                    .map { it.name } shouldBe List(3) { "Grizzly Bears" }
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("an opponent's Favored Enemy notes the most prevalent creature type of our rebuilt library") {
            // Placing it notes the most prevalent creature type in our library; filler holds none.
            val favoredEnemy = TestCardRegistry.ensureCardRegistered("Favored Enemy")
            val gsm =
                boardWithSeenCards(ourLibrarySize = 6, opponentLibrarySize = 30)
                    .toBuilder()
                    .addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(301)
                            .setGrpId(favoredEnemy)
                            .setType(GameObjectType.Card)
                            .setZoneId(7)
                            .setOwnerSeatId(2)
                            .setControllerSeatId(2)
                            .addCardTypes(CardType.Enchantment),
                    ).build()

            fun notedTypes(deckCards: List<Int>?): List<String> {
                val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo, deckCards = deckCards)
                try {
                    return hydrated.bridge
                        .getGame()
                        .shouldNotBeNull()
                        .getCardsIn(ForgeZoneType.Battlefield)
                        .single { it.name == "Favored Enemy" }
                        .notedTypes
                        .toList()
                } finally {
                    hydrated.bridge.teardownResources()
                }
            }

            assertSoftly {
                notedTypes(deckCards = null) shouldBe emptyList()
                notedTypes(deckCards = deck) shouldBe listOf("Bear")
            }
        }

        test("both seats get a library line when the snapshot lists one player") {
            val gsm =
                boardWithSeenCards(ourLibrarySize = 6, opponentLibrarySize = 30)
                    .toBuilder()
                    .removePlayers(1)
                    .build()
            SnapshotLibrary
                .project(gsm, 1, deck, TestCardRegistry.repo)
                .lines
                .map { it.substringBefore('=') } shouldBe listOf("p0library", "p1library")
        }

        test("a library the snapshot shows empty gets no line") {
            val gsm = boardWithSeenCards(ourLibrarySize = 6, opponentLibrarySize = 0)
            SnapshotLibrary
                .project(gsm, 1, deck, TestCardRegistry.repo)
                .lines
                .map { it.substringBefore('=') } shouldBe listOf("p0library")
        }

        test("a face-down card of the seat leaves the library contents unknown") {
            val gsm =
                boardWithSeenCards(ourLibrarySize = 6, opponentLibrarySize = 30)
                    .toBuilder()
                    .addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(206)
                            .setGrpId(3)
                            .setType(GameObjectType.Card)
                            .setZoneId(7)
                            .setOwnerSeatId(1)
                            .setControllerSeatId(1)
                            .setIsFacedown(true),
                    ).build()
            val feature =
                SnapshotLibrary
                    .project(gsm, 1, deck, TestCardRegistry.repo)
                    .features
                    .shouldNotBeNull()
                    .first()
            assertSoftly {
                feature.status shouldBe "unknown"
                feature.detail shouldBe "deck list minus cards seen in other zones; 1 face-down cards could not be subtracted"
            }
        }

        test("without the seat's library zone the library contents are unknown") {
            val gsm =
                boardWithSeenCards(ourLibrarySize = 6, opponentLibrarySize = 30)
                    .toBuilder()
                    .apply { removeZones(zonesList.indexOfFirst { it.type == ZoneType.Library && it.ownerSeatId == 1 }) }
                    .build()
            val feature =
                SnapshotLibrary
                    .project(gsm, 1, deck, TestCardRegistry.repo)
                    .features
                    .shouldNotBeNull()
                    .first()
            assertSoftly {
                feature.status shouldBe "unknown"
                feature.detail shouldBe "deck list minus cards seen in other zones; library size unknown"
            }
        }

        test("a library the snapshot shows empty stays empty though deck cards are unaccounted") {
            SnapshotLibrary
                .project(boardWithSeenCards(ourLibrarySize = 0, opponentLibrarySize = 30), 1, deck, TestCardRegistry.repo)
                .lines
                .map { it.substringBefore('=') } shouldBe listOf("p1library")
        }

        test("without the seat's library zone an empty deck list falls back to filler") {
            val gsm =
                boardWithSeenCards(ourLibrarySize = 6, opponentLibrarySize = 30)
                    .toBuilder()
                    .apply { removeZones(zonesList.indexOfFirst { it.type == ZoneType.Library && it.ownerSeatId == 1 }) }
                    .build()
            SnapshotLibrary.project(gsm, 1, emptyList(), TestCardRegistry.repo).lines.first() shouldBe
                "p0library=" + List(5) { SnapshotLibrary.FILLER_CARD }.joinToString(";")
        }

        test("a library card the snapshot shows keeps its place on top") {
            val shock = TestCardRegistry.ensureCardRegistered("Shock")
            val gsm =
                boardWithSeenCards(ourLibrarySize = 6, opponentLibrarySize = 30)
                    .toBuilder()
                    .addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(32_001)
                            .setGrpId(shock)
                            .setType(GameObjectType.Card)
                            .setZoneId(32)
                            .setOwnerSeatId(1)
                            .setControllerSeatId(1)
                            .addCardTypes(CardType.Instant),
                    ).build()
            val library =
                SnapshotLibrary
                    .project(gsm, 1, deck, TestCardRegistry.repo)
                    .lines
                    .first()
                    .substringAfter('=')
                    .split(';')
            assertSoftly {
                library.first() shouldBe "Shock"
                library.groupingBy { it }.eachCount() shouldBe mapOf("Grizzly Bears" to 3, "Shock" to 2, "Forest" to 1)
            }
        }

        test("a card merged under a mutated permanent is not in the library") {
            val gsm =
                boardWithSeenCards(ourLibrarySize = 5, opponentLibrarySize = 30)
                    .toBuilder()
                    .addZones(ZoneInfo.newBuilder().setZoneId(40).setType(ZoneType.Suppressed))
                    .addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(206)
                            .setGrpId(bears)
                            .setType(GameObjectType.Card)
                            .setZoneId(40)
                            .setOwnerSeatId(1)
                            .setControllerSeatId(1)
                            .addCardTypes(CardType.Creature),
                    ).build()
            val projection = SnapshotLibrary.project(gsm, 1, deck, TestCardRegistry.repo)
            assertSoftly {
                projection.lines
                    .first()
                    .substringAfter('=')
                    .split(';')
                    .groupingBy { it }
                    .eachCount() shouldBe mapOf("Grizzly Bears" to 2, "Shock" to 2, "Forest" to 1)
                projection.features
                    .shouldNotBeNull()
                    .first()
                    .status shouldBe "carried"
            }
        }

        test("a shown library card the deck list does not hold keeps its place and is reported") {
            val bolt = TestCardRegistry.ensureCardRegistered("Lightning Bolt")
            val gsm =
                boardWithSeenCards(ourLibrarySize = 6, opponentLibrarySize = 30)
                    .toBuilder()
                    .addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(32_001)
                            .setGrpId(bolt)
                            .setType(GameObjectType.Card)
                            .setZoneId(32)
                            .setOwnerSeatId(1)
                            .setControllerSeatId(1)
                            .addCardTypes(CardType.Instant),
                    ).build()
            val projection = SnapshotLibrary.project(gsm, 1, deck, TestCardRegistry.repo)
            val contents = projection.features.shouldNotBeNull().first()
            assertSoftly {
                projection.lines
                    .first()
                    .substringAfter('=')
                    .split(';')
                    .first() shouldBe "Lightning Bolt"
                contents.status shouldBe "unknown"
                contents.detail.shouldNotBeNull() shouldContain "1 shown library cards the deck list does not hold"
            }
        }

        test("real Mountains in an exact-size library are not reported as filler") {
            val mountain = TestCardRegistry.ensureCardRegistered("Mountain")
            val order =
                SnapshotLibrary
                    .project(
                        boardWithSeenCards(ourLibrarySize = 8, opponentLibrarySize = 30),
                        1,
                        deck + List(2) { mountain },
                        TestCardRegistry.repo,
                    ).features
                    .shouldNotBeNull()
                    .last()
            order.detail shouldBe "seat 1's library order is hidden; filler cards in seat 2's library"
        }

        test("a consult seat other than 1 or 2 ignores the deck list") {
            SnapshotLibrary
                .project(boardWithSeenCards(ourLibrarySize = 6, opponentLibrarySize = 30), 0, deck, TestCardRegistry.repo)
                .features shouldBe null
        }

        for (known in listOf(true, false)) {
            test(
                "a shown card of the opponent's hand that Forge " +
                    if (known) "knows is kept among filler" else "does not know is filler and reported",
            ) {
                val names =
                    object : CardRepository by TestCardRegistry.repo {
                        override fun findNameByGrpId(grpId: Int): String? =
                            if (grpId == shock && !known) "A Card Without Rules" else TestCardRegistry.repo.findNameByGrpId(grpId)
                    }
                val shown =
                    GameObjectInfo
                        .newBuilder()
                        .setInstanceId(302)
                        .setGrpId(shock)
                        .setType(GameObjectType.Card)
                        .setZoneId(35)
                        .setOwnerSeatId(2)
                        .setControllerSeatId(2)
                        .addCardTypes(CardType.Instant)
                val hand =
                    ZoneInfo
                        .newBuilder()
                        .setZoneId(35)
                        .setType(ZoneType.Hand)
                        .setOwnerSeatId(2)
                        .addAllObjectInstanceIds(listOf(301, 302, 303))
                val board = boardWithSeenCards(ourLibrarySize = 6, opponentLibrarySize = 30)
                val hydrated =
                    SnapshotHydration.hydrateWithReport(
                        board
                            .toBuilder()
                            .addZones(hand)
                            .addGameObjects(shown)
                            .build(),
                        1,
                        names,
                    )
                try {
                    val game = hydrated.bridge.getGame().shouldNotBeNull()
                    val filler = SnapshotLibrary.FILLER_CARD
                    assertSoftly {
                        game.players[1]
                            .getZone(ForgeZoneType.Hand)
                            .cards
                            .map { it.name } shouldBe listOf(filler, if (known) "Shock" else filler, filler)
                        hydrated.fidelity.features.single { it.feature == "opponent_hand" }.let {
                            it.status shouldBe "unknown"
                            it.count shouldBe if (known) 2 else 3
                        }
                    }
                } finally {
                    hydrated.bridge.teardownResources()
                }
            }
        }

        test("the same game state shuffles the library the same way") {
            val gsm = boardWithSeenCards(ourLibrarySize = 6, opponentLibrarySize = 30)
            SnapshotHydration.toPuzzleLines(gsm, 1, TestCardRegistry.repo, deck) shouldBe
                SnapshotHydration.toPuzzleLines(gsm, 1, TestCardRegistry.repo, deck)
        }
    })

/**
 * Seat 1 shows one Grizzly Bears in hand, one Forest on the battlefield, one Shock in
 * the graveyard, a Grizzly Bears token, and an earlier object of the Shock in Limbo.
 */
private fun boardWithSeenCards(
    ourLibrarySize: Int,
    opponentLibrarySize: Int,
): GameStateMessage {
    val bears = TestCardRegistry.ensureCardRegistered("Grizzly Bears")
    val shock = TestCardRegistry.ensureCardRegistered("Shock")
    val forest = TestCardRegistry.ensureCardRegistered("Forest")

    fun card(
        iid: Int,
        grpId: Int,
        zoneId: Int,
        type: CardType,
        objectType: GameObjectType = GameObjectType.Card,
    ) = GameObjectInfo
        .newBuilder()
        .setInstanceId(iid)
        .setGrpId(grpId)
        .setType(objectType)
        .setZoneId(zoneId)
        .setOwnerSeatId(1)
        .setControllerSeatId(1)
        .addCardTypes(type)
        .apply {
            // Grizzly Bears, the fixture's only creature, as a snapshot shows it.
            if (type == CardType.Creature) {
                addSubtypes(SubType.Bear)
                setPower(Int32Value.newBuilder().setValue(2))
                setToughness(Int32Value.newBuilder().setValue(2))
            }
        }

    fun zone(
        id: Int,
        type: ZoneType,
        owner: Int = 0,
        size: Int = 0,
    ) = ZoneInfo
        .newBuilder()
        .setZoneId(id)
        .setType(type)
        .setOwnerSeatId(owner)
        .addAllObjectInstanceIds((1..size).map { 1000 * id + it })

    return GameStateMessage
        .newBuilder()
        .setGameStateId(42)
        .setTurnInfo(TurnInfo.newBuilder().setActivePlayer(1).setTurnNumber(3))
        .addPlayers(PlayerInfo.newBuilder().setSystemSeatNumber(1).setLifeTotal(20))
        .addPlayers(PlayerInfo.newBuilder().setSystemSeatNumber(2).setLifeTotal(20))
        .addZones(zone(7, ZoneType.Battlefield))
        .addZones(zone(30, ZoneType.Limbo))
        .addZones(zone(31, ZoneType.Hand, 1))
        .addZones(zone(32, ZoneType.Library, 1, ourLibrarySize))
        .addZones(zone(33, ZoneType.Graveyard, 1))
        .addZones(zone(36, ZoneType.Library, 2, opponentLibrarySize))
        .addGameObjects(card(201, bears, 31, CardType.Creature))
        .addGameObjects(card(202, forest, 7, CardType.Land_a80b))
        .addGameObjects(card(203, shock, 33, CardType.Instant))
        .addGameObjects(card(204, shock, 30, CardType.Instant))
        .addGameObjects(card(205, bears, 7, CardType.Creature, GameObjectType.Token))
        .build()
}
