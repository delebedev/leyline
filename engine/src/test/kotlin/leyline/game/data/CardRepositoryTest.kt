package leyline.game.data

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import leyline.bridge.bootstrap.GameBootstrap
import leyline.bridge.types.manaTokensToPairs
import leyline.game.InMemoryCardRepository
import wotc.mtgo.gre.external.messaging.Messages.CardType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

class CardRepositoryTest :
    FunSpec({

        tags(UnitTag)

        lateinit var repo: InMemoryCardRepository

        beforeSpec {
            GameBootstrap.initializeCardDatabase(quiet = true)
        }

        beforeEach {
            repo = InMemoryCardRepository()
        }

        test("the additional land clause is selected even when the draw row comes first") {
            val data =
                CardData(
                    grpId = 3000,
                    titleId = 0,
                    power = "",
                    toughness = "",
                    colors = emptyList(),
                    types = listOf(CardType.Sorcery.number),
                    subtypes = emptyList(),
                    supertypes = emptyList(),
                    abilityIds = listOf(4100 to 0, 4101 to 0),
                    abilityCategories = List(2) { SPELL_EFFECT_ABILITY_CATEGORY },
                    manaCost = emptyList(),
                )
            repo.registerAbilityLocalization(4100, AbilityLocalization("Draw a card."))
            repo.registerAbilityLocalization(4101, AbilityLocalization("You may play an additional land this turn."))
            repo.additionalLandSpellEffectRow(data) shouldBe 4101
        }

        test("granted keyword uses the source hidden row with matching keyword and cost") {
            repo.registerData(
                CardData(
                    grpId = 3000,
                    titleId = 0,
                    power = "",
                    toughness = "",
                    colors = emptyList(),
                    types = emptyList(),
                    subtypes = emptyList(),
                    supertypes = emptyList(),
                    abilityIds = emptyList(),
                    manaCost = emptyList(),
                    hiddenAbilityIds =
                        listOf(
                            4100 to 0,
                            4101 to 0,
                        ),
                ),
                "Grant source",
            )
            repo.registerAbilityInfo(
                4100,
                AbilityInfo(
                    KeywordAbilityIds.EVOKE,
                    listOf(
                        wotc.mtgo.gre.external.messaging.Messages.ManaColor.Generic to 4,
                    ),
                    8,
                    0,
                ),
            )
            repo.registerAbilityInfo(
                4101,
                AbilityInfo(
                    KeywordAbilityIds.EVOKE,
                    listOf(
                        wotc.mtgo.gre.external.messaging.Messages.ManaColor.Generic to 3,
                    ),
                    8,
                    0,
                ),
            )
            assertSoftly {
                repo.findGrantedKeywordAbilityGrpId(3000, "Evoke:4") shouldBe 4100
                repo.findGrantedKeywordAbilityGrpId(3000, "Evoke:3") shouldBe 4101
                repo.findGrantedKeywordAbilityGrpId(3000, "Evoke:5").shouldBeNull()
                repo.findGrantedKeywordAbilityGrpId(3000, "Blitz:4").shouldBeNull()
            }
        }

        test("granted keyword distinguishes repeated colored symbols from a single symbol") {
            repo.registerData(
                CardData(
                    grpId = 3000,
                    titleId = 0,
                    power = "",
                    toughness = "",
                    colors = emptyList(),
                    types = emptyList(),
                    subtypes = emptyList(),
                    supertypes = emptyList(),
                    abilityIds = emptyList(),
                    manaCost = emptyList(),
                    hiddenAbilityIds = listOf(4100 to 0, 4101 to 0),
                ),
                "Grant source",
            )
            repo.registerAbilityInfo(4100, AbilityInfo(KeywordAbilityIds.EVOKE, listOf(ManaColor.Blue_afc9 to 2), 8, 0))
            repo.registerAbilityInfo(4101, AbilityInfo(KeywordAbilityIds.EVOKE, listOf(ManaColor.Blue_afc9 to 1), 8, 0))
            assertSoftly {
                repo.findGrantedKeywordAbilityGrpId(3000, "Evoke:U U") shouldBe 4100
                repo.findGrantedKeywordAbilityGrpId(3000, "Evoke:U") shouldBe 4101
                repo.findGrantedKeywordAbilityGrpId(3000, "Evoke:U U U").shouldBeNull()
            }

            repo.registerAbilityInfo(
                4100,
                AbilityInfo(KeywordAbilityIds.EVOKE, listOf(ManaColor.Blue_afc9 to 1, ManaColor.Blue_afc9 to 1), 8, 0),
            )
            repo.findGrantedKeywordAbilityGrpId(3000, "Evoke:U U") shouldBe 4100
        }

        test("granted keyword with hybrid or Phyrexian symbols resolves the row registered for the same cost") {
            repo.registerData(
                CardData(
                    grpId = 3000,
                    titleId = 0,
                    power = "",
                    toughness = "",
                    colors = emptyList(),
                    types = emptyList(),
                    subtypes = emptyList(),
                    supertypes = emptyList(),
                    abilityIds = emptyList(),
                    manaCost = emptyList(),
                    hiddenAbilityIds = listOf(4100 to 0, 4101 to 0),
                ),
                "Grant source",
            )
            // Rows read their cost the way the catalog registers it: hybrid and Phyrexian symbols carry no colour count.
            repo.registerAbilityInfo(4100, AbilityInfo(KeywordAbilityIds.EVOKE, manaTokensToPairs(listOf("1", "BP")), 8, 0))
            repo.registerAbilityInfo(4101, AbilityInfo(KeywordAbilityIds.EVOKE, manaTokensToPairs(listOf("GU", "GU")), 8, 0))
            assertSoftly {
                repo.findGrantedKeywordAbilityGrpId(3000, "Evoke:1 BP") shouldBe 4100
                repo.findGrantedKeywordAbilityGrpId(3000, "Evoke:1 B/P") shouldBe 4100
                repo.findGrantedKeywordAbilityGrpId(3000, "Evoke:GU GU") shouldBe 4101
                repo.findGrantedKeywordAbilityGrpId(3000, "Evoke:2 BP").shouldBeNull()
                repo.findGrantedKeywordAbilityGrpId(3000, "Evoke:Sac<1/Creature>").shouldBeNull()
            }
        }

        test("granted ward resolves the source's hidden ward row with the same cost") {
            repo.registerData(
                CardData(
                    grpId = 3000,
                    titleId = 0,
                    power = "",
                    toughness = "",
                    colors = emptyList(),
                    types = emptyList(),
                    subtypes = emptyList(),
                    supertypes = emptyList(),
                    abilityIds = emptyList(),
                    manaCost = emptyList(),
                    hiddenAbilityIds = listOf(4200 to 0),
                ),
                "Grant source",
            )
            repo.registerAbilityInfo(4200, AbilityInfo(KeywordAbilityIds.WARD, listOf(ManaColor.Generic to 1), 8, 0))
            assertSoftly {
                repo.findGrantedKeywordAbilityGrpId(3000, "Ward:1") shouldBe 4200
                repo.findGrantedKeywordAbilityGrpId(3000, "Ward:2").shouldBeNull()
            }
        }

        test("granted ward resolves the source's only ward row when ward rows carry no cost; other keywords do not") {
            fun wardSource(
                grpId: Int,
                hidden: List<Int>,
            ) = repo.registerData(
                CardData(
                    grpId = grpId,
                    titleId = 0,
                    power = "",
                    toughness = "",
                    colors = emptyList(),
                    types = emptyList(),
                    subtypes = emptyList(),
                    supertypes = emptyList(),
                    abilityIds = emptyList(),
                    manaCost = emptyList(),
                    hiddenAbilityIds = hidden.map { it to 0 },
                ),
                "Ward source $grpId",
            )
            repo.registerAbilityInfo(4300, AbilityInfo(KeywordAbilityIds.WARD, emptyList(), 2, 0))
            repo.registerAbilityInfo(4301, AbilityInfo(KeywordAbilityIds.WARD, emptyList(), 2, 0))
            repo.registerAbilityInfo(4302, AbilityInfo(KeywordAbilityIds.EVOKE, emptyList(), 8, 0))
            wardSource(3100, listOf(4300))
            wardSource(3101, listOf(4300, 4301))
            wardSource(3102, listOf(4302))
            assertSoftly {
                repo.findGrantedKeywordAbilityGrpId(3100, "Ward:1") shouldBe 4300
                repo.findGrantedKeywordAbilityGrpId(3100, "Ward:PayLife<2>") shouldBe 4300
                repo.findGrantedKeywordAbilityGrpId(3101, "Ward:1").shouldBeNull()
                repo.findGrantedKeywordAbilityGrpId(3102, "Evoke:5").shouldBeNull()
            }
        }

        // --- parseTokenGrpIds ---

        test("parse token grp ids single entry") {
            val result = parseTokenGrpIds("99866:94161")
            result shouldBe mapOf(99866 to 94161)
        }

        test("parse token grp ids multiple entries") {
            val result = parseTokenGrpIds("99866:94161,175756:94156")
            result shouldBe mapOf(99866 to 94161, 175756 to 94156)
        }

        test("parse token grp ids empty") {
            assertSoftly {
                parseTokenGrpIds(null) shouldBe emptyMap<Int, Int>()
                parseTokenGrpIds("") shouldBe emptyMap<Int, Int>()
                parseTokenGrpIds("  ") shouldBe emptyMap<Int, Int>()
            }
        }

        test("parse token grp ids malformed") {
            val result = parseTokenGrpIds("abc:def,99866:94161")
            result shouldBe mapOf(99866 to 94161)
        }

        // --- tokenGrpIdForCard ---

        test("token grp id for card single token") {
            repo.registerData(
                CardData(
                    grpId = 1000,
                    titleId = 1,
                    power = "",
                    toughness = "",
                    colors = emptyList(),
                    types = emptyList(),
                    subtypes = emptyList(),
                    supertypes = emptyList(),
                    abilityIds = emptyList(),
                    manaCost = emptyList(),
                    tokenGrpIds = mapOf(5000 to 94161),
                ),
                "Resolute Reinforcements",
            )
            val result = repo.tokenGrpIdForCard(1000)
            result shouldBe 94161
            repo.register(94161, "Soldier")
            assertSoftly {
                repo.tokenGrpIdForCard(1000, "Soldier") shouldBe 94161
                repo.tokenGrpIdForCard(1000, "Soldier Token") shouldBe 94161
                repo.tokenGrpIdForCard(1000, "Treasure Token").shouldBeNull()
            }
        }

        test("token grp id for card multiple tokens match by name") {
            repo.registerData(
                CardData(
                    grpId = 2000,
                    titleId = 1,
                    power = "",
                    toughness = "",
                    colors = emptyList(),
                    types = emptyList(),
                    subtypes = emptyList(),
                    supertypes = emptyList(),
                    abilityIds = emptyList(),
                    manaCost = emptyList(),
                    tokenGrpIds = mapOf(5000 to 94161, 5001 to 94156),
                ),
                "Some Card",
            )
            // Register token names so lookup works
            repo.register(94161, "Soldier")
            repo.register(94156, "Cat")

            repo.tokenGrpIdForCard(2000, "Soldier") shouldBe 94161
            repo.tokenGrpIdForCard(2000, "Cat") shouldBe 94156
        }

        test("token grp id for card unknown source") {
            repo.tokenGrpIdForCard(9999).shouldBeNull()
        }

        // --- registerData grpId=0 guard ---

        test("registerData rejects grpId 0") {
            val data =
                CardData(
                    grpId = 0,
                    titleId = 1,
                    power = "",
                    toughness = "",
                    colors = emptyList(),
                    types = emptyList(),
                    subtypes = emptyList(),
                    supertypes = emptyList(),
                    abilityIds = emptyList(),
                    manaCost = emptyList(),
                )
            shouldThrow<IllegalArgumentException> {
                repo.registerData(data, "Broken Card")
            }
        }

        test("token grp id for card no tokens") {
            repo.registerData(
                CardData(
                    grpId = 3000,
                    titleId = 1,
                    power = "",
                    toughness = "",
                    colors = emptyList(),
                    types = emptyList(),
                    subtypes = emptyList(),
                    supertypes = emptyList(),
                    abilityIds = emptyList(),
                    manaCost = emptyList(),
                    tokenGrpIds = emptyMap(),
                ),
                "Plain Card",
            )
            repo.tokenGrpIdForCard(3000).shouldBeNull()
        }

        // --- linkedFaceGrpIds ---

        test("CardData isMultiFace true when linkedFaceGrpIds non-empty") {
            val data =
                CardData(
                    grpId = 78895,
                    titleId = 1,
                    power = "0",
                    toughness = "4",
                    colors = listOf(3),
                    types = listOf(2),
                    subtypes = emptyList(),
                    supertypes = emptyList(),
                    abilityIds = emptyList(),
                    manaCost = emptyList(),
                    linkedFaceGrpIds = listOf(78896),
                )
            data.isMultiFace shouldBe true
        }

        test("CardData isMultiFace false when linkedFaceGrpIds empty") {
            val data =
                CardData(
                    grpId = 75515,
                    titleId = 1,
                    power = "2",
                    toughness = "2",
                    colors = emptyList(),
                    types = listOf(2),
                    subtypes = emptyList(),
                    supertypes = emptyList(),
                    abilityIds = emptyList(),
                    manaCost = emptyList(),
                )
            data.isMultiFace shouldBe false
        }

        test("findLinkedFaces returns linkedFaceGrpIds from registered CardData") {
            repo.registerData(
                CardData(
                    grpId = 78895,
                    titleId = 1,
                    power = "0",
                    toughness = "4",
                    colors = emptyList(),
                    types = emptyList(),
                    subtypes = emptyList(),
                    supertypes = emptyList(),
                    abilityIds = emptyList(),
                    manaCost = emptyList(),
                    linkedFaceGrpIds = listOf(78896),
                ),
                "Concealing Curtains",
            )
            repo.findLinkedFaces(78895) shouldBe listOf(78896)
        }

        test("findLinkedFaces returns empty for unknown grpId") {
            repo.findLinkedFaces(99999) shouldBe emptyList()
        }

        test("findLinkedFaces returns empty for single-face card") {
            repo.registerData(
                CardData(
                    grpId = 75515,
                    titleId = 1,
                    power = "2",
                    toughness = "2",
                    colors = emptyList(),
                    types = emptyList(),
                    subtypes = emptyList(),
                    supertypes = emptyList(),
                    abilityIds = emptyList(),
                    manaCost = emptyList(),
                ),
                "Grizzly Bears",
            )
            repo.findLinkedFaces(75515) shouldBe emptyList()
        }
    })
