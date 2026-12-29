package leyline.bridge.bootstrap

import forge.card.ColorSet
import forge.deck.Deck
import forge.deck.DeckFormat
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import leyline.domain.DeckCard
import leyline.domain.deck.DeckCards
import leyline.domain.deck.DeckSource
import forge.deck.DeckSection as ForgeDeckSection

class DeckLoaderTest :
    FunSpec({
        tags(UnitTag)

        beforeSpec {
            GameBootstrap.initializeCardDatabase(quiet = true)
        }

        val names = mapOf(1 to "Lightning Bolt", 2 to "Negate", 3 to "Atraxa, Praetors' Voice", 4 to "Lurrus of the Dream-Den")
        val nameByGrpId: (Int) -> String? = { names[it] }

        test("Cards source places main, sideboard, and commander sections") {
            val cards =
                DeckCards(
                    mainDeck = listOf(DeckCard(1, 4)),
                    sideboard = listOf(DeckCard(2, 2)),
                    commandZone = listOf(DeckCard(3, 1)),
                )

            val deck = DeckLoader.load(DeckSource.Cards(cards), nameByGrpId)

            assertSoftly {
                deck.getOrCreate(ForgeDeckSection.Main).toFlatList() shouldHaveSize 4
                deck.getOrCreate(ForgeDeckSection.Sideboard).toFlatList() shouldHaveSize 2
                deck.getOrCreate(ForgeDeckSection.Commander).toFlatList() shouldHaveSize 1
            }
        }

        test("Cards source maps companions into the Forge sideboard") {
            val cards = DeckCards(mainDeck = listOf(DeckCard(1, 4)), companions = listOf(DeckCard(4, 1)))

            val deck = DeckLoader.load(DeckSource.Cards(cards), nameByGrpId)

            deck
                .getOrCreate(ForgeDeckSection.Sideboard)
                .toFlatList()
                .single()
                .name shouldBe "Lurrus of the Dream-Den"
        }

        test("Cards source rejects the whole deck on any unknown grpId") {
            val cards = DeckCards(mainDeck = listOf(DeckCard(1, 4), DeckCard(999, 1)), sideboard = listOf(DeckCard(998, 1)))

            val ex = shouldThrow<DeckRealizationException> { DeckLoader.load(DeckSource.Cards(cards), nameByGrpId) }

            ex.errors shouldHaveSize 2
        }

        test("ForgeText source builds a deck from plain decklist text") {
            val deck = DeckLoader.load(DeckSource.ForgeText("4 Lightning Bolt\nSideboard\n2 Negate"))

            deck.getOrCreate(ForgeDeckSection.Main).toFlatList() shouldHaveSize 4
            deck.getOrCreate(ForgeDeckSection.Sideboard).toFlatList() shouldHaveSize 2
        }

        test("ForgeText source rejects the whole deck on an unrecognized card name") {
            val ex =
                shouldThrow<DeckRealizationException> {
                    DeckLoader.load(DeckSource.ForgeText("4 Lightning Bolt\n2 Not A Real Card"))
                }

            ex.errors shouldHaveSize 1
        }

        test("ForgeText source rejects the whole deck on unstructured garbage text") {
            val ex =
                shouldThrow<DeckRealizationException> {
                    DeckLoader.load(DeckSource.ForgeText("4 Lightning Bolt\nthis is not a deck line at all"))
                }

            ex.errors shouldHaveSize 1
        }

        test("a deck-construction color choice circles the deck's most prominent colors") {
            val deck = DeckLoader.load(DeckSource.ForgeText("4 Cryptic Spires\n4 Lightning Bolt\n3 Shock\n2 Negate\n1 Giant Growth"))

            val marked =
                deck
                    .getOrCreate(ForgeDeckSection.Main)
                    .toFlatList()
                    .filter { it.name == "Cryptic Spires" }
                    .map { it.markedColors }

            assertSoftly {
                marked shouldHaveSize 4
                marked.forEach { it shouldBe ColorSet.fromNames("red", "blue") }
            }
        }

        test("a deck-construction color choice in a colorless deck circles the first colors in WUBRG order") {
            val deck = DeckLoader.load(DeckSource.ForgeText("40 Cryptic Spires"))

            deck
                .getOrCreate(ForgeDeckSection.Main)
                .toFlatList()
                .map { it.markedColors }
                .toSet() shouldBe setOf(ColorSet.fromNames("white", "blue"))
        }

        fun led(
            commander: String,
            vararg cards: String,
        ) = DeckLoader.load(DeckSource.ForgeText("[Commander]\n1 $commander\n[Deck]\n${cards.joinToString("\n")}"))

        fun problem(deck: Deck) = DeckFormat.Commander.getCommanderConformanceProblem(deck)

        fun chosen(deck: Deck) = deck.commanders.map { it.markedColors }

        test("a commander's extra color is the one its deck's instants and sorceries need") {
            val deck = led("Tolabow, Loch Rascal", "95 Island", "1 Lightning Bolt", "1 Shock", "1 Unsummon", "1 Mountain")

            assertSoftly {
                chosen(deck) shouldBe listOf(ColorSet.fromNames("red"))
                problem(deck) shouldBe null
            }
        }

        test("a deck needing two extra colors keeps the color of more cards and is refused for the rest") {
            val deck = led("Tolabow, Loch Rascal", "96 Island", "1 Giant Growth", "1 Lightning Bolt", "1 Shock")

            assertSoftly {
                chosen(deck) shouldBe listOf(ColorSet.fromNames("red"))
                problem(deck)?.lines()?.drop(1) shouldBe listOf("Giant Growth")
            }
        }

        test("the main deck chooses the extra color before the sideboard, which chooses when the main deck needs none") {
            val sideboard = arrayOf("[Sideboard]", "3 Giant Growth")
            val drafted = led("Tolabow, Loch Rascal", "57 Island", "1 Lightning Bolt", "1 Shock", *sideboard)
            val sideboardOnly = led("Tolabow, Loch Rascal", "59 Island", *sideboard)

            assertSoftly {
                chosen(drafted) shouldBe listOf(ColorSet.fromNames("red"))
                DeckFormat.CommanderDraft.getCommanderConformanceProblem(drafted) shouldBe null
                chosen(sideboardOnly) shouldBe listOf(ColorSet.fromNames("green"))
            }
        }

        test("the extra color covers no other card type, and no other card type chooses it") {
            val deck = led("Tolabow, Loch Rascal", "94 Island", "3 Llanowar Elves", "1 Goblin Guide", "1 Lightning Bolt")

            assertSoftly {
                chosen(deck) shouldBe listOf(ColorSet.fromNames("red"))
                problem(deck)?.lines()?.drop(1)?.toSet() shouldBe setOf("Llanowar Elves", "Goblin Guide")
            }
        }

        test("a commander without the extra color, or a deck without a use for it, gets no choice") {
            val ordinary = led("Krenko, Mob Boss", "98 Mountain", "1 Counterspell")
            val unused = led("Tolabow, Loch Rascal", "98 Island", "1 Unsummon")

            assertSoftly {
                chosen(ordinary) shouldBe listOf(null)
                problem(ordinary)?.lines()?.drop(1) shouldBe listOf("Counterspell")
                chosen(unused) shouldBe listOf(null)
            }
        }
    })
