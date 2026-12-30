package leyline.game.data

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import leyline.domain.DeckCard
import leyline.domain.deck.DecklistException
import leyline.domain.deck.parseDecklist
import leyline.domain.deck.resolveCards
import leyline.domain.deck.resolveEntries

/**
 * Import lines the Web decklist route must accept: export suffixes, printing
 * hints that the catalog does not carry, and multi-face names. Resolution goes
 * through the same repository seam the Web import route supplies.
 */
class DecklistImportResolutionTest :
    FunSpec({
        tags(UnitTag)

        test("registered printings share rules, keep distinct linked faces and leave search unchanged") {
            val repo = ForgeCardRepository.open()
            val name = "Delver of Secrets"
            val original = requireNotNull(repo.findDeckGrpIdByName(name))
            val first = repo.registerPrinting(1, name, "ABC", "01a")
            val second = repo.registerPrinting(2, name, "ABC", "02")
            val imported =
                parseDecklist("1 Delver of Secrets (abc) 01a\n1 Delver of Secrets (ABC) 02").resolveEntries {
                    repo.findPrintingGrpId(it.name, requireNotNull(it.setCode), requireNotNull(it.collectorNumber))
                }
            assertSoftly {
                imported.mainDeck.map { it.grpId } shouldBe listOf(first, second)
                repo.findGrpIdByName(name) shouldBe original
                repo.findPrintingGrpId("Forest", "ABC", "01a") shouldBe null
                repo.findByGrpId(first)?.abilityIds shouldBe repo.findByGrpId(original)?.abilityIds
            }
            val backs =
                listOf(original, first, second).map { id ->
                    val back = requireNotNull(repo.findLinkedFaceByName(id, "Insectile Aberration"))
                    repo.findLinkedFaceByName(back, name) shouldBe id
                    back
                }
            assertSoftly {
                backs.distinct().size shouldBe 3
                repo.registerPrinting(1, name, "ABC", "01a") shouldBe first
                shouldThrow<IllegalArgumentException> { repo.registerPrinting(1, name, "ABC", "03") }
            }
        }

        test("exported lines with printing suffixes and multi-face names resolve to their cards") {
            val repo = ForgeCardRepository.open()
            val cards =
                repo.resolveDecklistText(
                    """
                    1 Lightning Bolt (M10) 146
                    1 The Ur-Dragon (SLD) 11 *F*
                    1 Arcane Signet (SLD) 1492★
                    1 Necron Deathmark (40K) 42★
                    1 Skullclamp (PLST) C17-222
                    1 Kaya's Ghostform (plst) WAR-94
                    1 Etali, Primal Conqueror / Etali, Primal Sickness (MOM)137
                    1 Fell the Profane / Fell Mire
                    1 Ojer Kaslem, Deepest Growth / Temple of Cultivation
                    1 Fire/Ice
                    1 Fire//Ice
                    1 Fire / Ice
                    1 Insult/Injury
                    """.trimIndent(),
                )

            assertSoftly {
                cards.mainDeck.map { it.quantity } shouldContainExactly List(13) { 1 }
                repo.namesOf(cards.mainDeck) shouldContainExactly
                    listOf(
                        "Lightning Bolt",
                        "The Ur-Dragon",
                        "Arcane Signet",
                        "Necron Deathmark",
                        "Skullclamp",
                        "Kaya's Ghostform",
                        "Etali, Primal Conqueror",
                        "Fell the Profane",
                        "Ojer Kaslem, Deepest Growth",
                        "Fire // Ice",
                        "Fire // Ice",
                        "Fire // Ice",
                        "Insult // Injury",
                    )
                cards.sideboard shouldBe emptyList()
                cards.commandZone shouldBe emptyList()
            }
        }

        test("tagged, quoted and loosely typed export lines resolve to their cards") {
            val repo = ForgeCardRepository.open()
            val cards =
                repo.resolveDecklistText(
                    """
                    1 Ashling, the Limitless [Commander]
                    1 Myrkul, Lord of Bones (CLB) 287
                    1 Abandoned Air Temple (tla) 386 [Land]
                    1 Welcome to... // Jurassic Park
                    1 Akki Lavarunner // Tok-Tok, Volcano Born"
                    1 "Ben-Ben, Akki Hermit"
                    1 “Grenzo, Dungeon Warden"
                    Fracture
                    arahbo, roar of the world
                    1,Eldrazi Monument
                    """.trimIndent(),
                )

            assertSoftly {
                repo.namesOf(cards.commandZone) shouldContainExactly listOf("Ashling, the Limitless")
                repo.namesOf(cards.mainDeck) shouldContainExactly
                    listOf(
                        "Myrkul, Lord of Bones",
                        "Abandoned Air Temple",
                        "Welcome to . . .",
                        "Akki Lavarunner",
                        "Ben-Ben, Akki Hermit",
                        "Grenzo, Dungeon Warden",
                        "Fracture",
                        "Arahbo, Roar of the World",
                        "Eldrazi Monument",
                    )
            }
        }

        test("names typed without accents, punctuation or matching dashes and spaces resolve to their cards") {
            val repo = ForgeCardRepository.open()
            val cards =
                repo.resolveDecklistText(
                    """
                    1 Lim-Dul the Necromancer
                    1 Ifh-Biff Efreet
                    1 Atraxa Praetors Voice
                    1 Kongming, "Sleeping Dragon"
                    1 Curse–Marred Demon
                    1 Freyalise`s Charm
                    1 Lightning Bolt.
                    1 Ratonhnhake${"\uA789"}ton
                    1 Gloin the Mighty // Easy Pickings
                    """.trimIndent(),
                )

            repo.namesOf(cards.mainDeck) shouldContainExactly
                listOf(
                    "Lim-Dûl the Necromancer",
                    "Ifh-Bíff Efreet",
                    "Atraxa, Praetors' Voice",
                    "Kongming, \"Sleeping Dragon\"",
                    "Curse-Marred Demon",
                    "Freyalise's Charm",
                    "Lightning Bolt",
                    "Ratonhnhaké:ton",
                    "Glóin the Mighty",
                )
        }

        test("a name that writes a comma or dash the card lacks stays unresolved") {
            val repo = ForgeCardRepository.open()
            val ex = shouldThrow<DecklistException> { repo.resolveDecklistText("1 Glimpse, the Unthinkable\n1 Lava-Axe") }

            ex.errors shouldContainExactly listOf("Card not found: Glimpse, the Unthinkable", "Card not found: Lava-Axe")
        }

        test("a near-miss name stays a named resolution error") {
            val repo = ForgeCardRepository.open()
            val ex = shouldThrow<DecklistException> { repo.resolveDecklistText("1 Wulfgar of Icewind") }

            ex.errors shouldContainExactly listOf("Card not found: Wulfgar of Icewind")
        }

        test("Forge .dck text parses metadata and pipe printing details into the same resolution") {
            val repo = ForgeCardRepository.open()
            val cards =
                repo.resolveDecklistText(
                    """
                    [metadata]
                    Name=Import Fixture
                    Format=Commander

                    [Commander]
                    1 Atraxa, Praetors' Voice|2XM|219

                    [Main]
                    1 Sol Ring|C21|263
                    1 Fire // Ice|ICE|1

                    [Sideboard]
                    1 Negate|M10|55
                    """.trimIndent(),
                )

            assertSoftly {
                repo.namesOf(cards.commandZone) shouldContainExactly listOf("Atraxa, Praetors' Voice")
                repo.namesOf(cards.mainDeck) shouldContainExactly listOf("Sol Ring", "Fire // Ice")
                repo.namesOf(cards.sideboard) shouldContainExactly listOf("Negate")
            }
        }
    })

/** The lookup the Web import route supplies to [resolveCards]. */
private fun ForgeCardRepository.resolveDecklistText(text: String) =
    parseDecklist(text).resolveCards { name, setCode ->
        setCode?.let { findDeckGrpIdByNameAndSet(name, it) } ?: findDeckGrpIdByName(name)
    }

private fun ForgeCardRepository.namesOf(cards: List<DeckCard>): List<String> = cards.map { requireNotNull(findNameByGrpId(it.grpId)) }
