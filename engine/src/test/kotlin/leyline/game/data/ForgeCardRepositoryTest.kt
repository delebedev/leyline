package leyline.game.data

import forge.game.keyword.Keyword
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldStartWith
import leyline.UnitTag
import leyline.game.codes.SlotKind
import java.nio.file.Files

class ForgeCardRepositoryTest :
    FunSpec({
        tags(UnitTag)

        test("a spell with one effect row can name its land grant even when the row labels another clause") {
            val repo = ForgeCardRepository.open()
            assertSoftly {
                for (name in listOf("Scale the Heights", "Enter the Unknown")) {
                    val card = requireNotNull(repo.findByGrpId(requireNotNull(repo.findGrpIdByName(name))))
                    val row = requireNotNull(card.soleSpellEffectRow())
                    withClue(name) { repo.additionalLandSpellEffectRow(card) shouldBe row }
                }
            }
        }

        test("mana ability IDs keep printed source costs separate from the effect and the mana fee") {
            val repo = ForgeCardRepository.open()

            fun manaRows(id: Int): List<AbilityLocalization> {
                val data = requireNotNull(repo.findByGrpId(id))
                return data.abilityIds
                    .zip(data.abilityKinds)
                    .filter { it.second == SlotKind.Mana }
                    .map { requireNotNull(repo.findAbilityLocalization(it.first.first)) }
            }

            fun manaRows(name: String) = manaRows(requireNotNull(repo.findGrpIdByName(name)))

            val heart = manaRows("Heart of Ramos")
            val treasure = manaRows(requireNotNull(repo.findTokenGrpIdByScript("c_a_treasure_sac"))).single()
            val signet = manaRows("Azorius Signet").single()
            val rain = requireNotNull(repo.findByGrpId(requireNotNull(repo.findGrpIdByName("Rain of Filth"))))
            assertSoftly {
                heart.map { it.text } shouldBe listOf("Add {R}.", "Add {R}.")
                heart.map { it.tapsSource } shouldBe listOf(true, false)
                heart.map { it.otherActivationCost } shouldBe listOf(null, "Sacrifice CARDNAME")
                treasure.tapsSource shouldBe true
                treasure.otherActivationCost shouldBe "Sacrifice this token"
                signet.tapsSource shouldBe true
                signet.otherActivationCost shouldBe null
                signet.manaCost.size shouldBe 1
                manaRows("Ashnod's Altar").single().otherActivationCost shouldBe null
                manaRows("Lion's Eye Diamond").single().otherActivationCost shouldBe "Discard your hand, Sacrifice CARDNAME"
                repo.findAbilityLocalization(rain.hiddenAbilityIds.single().first)?.otherActivationCost shouldBe "Sacrifice CARDNAME"
            }
        }

        test("loyalty labels follow the ability IDs and printed order of each face") {
            val repo = ForgeCardRepository.open()

            fun card(name: String): CardData = requireNotNull(repo.findByGrpId(requireNotNull(repo.findGrpIdByNameAnyFace(name))))

            fun labels(card: CardData): List<String> =
                card.abilityIds.mapNotNull { (id, _) -> repo.findAbilityLocalization(id)?.loyaltyCost }

            assertSoftly {
                labels(card("Jace Beleren")) shouldBe listOf("+2", "−1", "−10")
                labels(card("Wrenn and Seven")) shouldBe listOf("+1", "0", "−3", "−8")
                labels(card("Worzel, the Protector")).firstOrNull() shouldBe "0"
                labels(card("Ugin, the Spirit Dragon")) shouldBe listOf("+2", "−X", "−10")
                labels(card("Rowan, Scholar of Sparks")) shouldBe listOf("+1", "−4")
                labels(card("Will, Scholar of Frost")) shouldBe listOf("+1", "−3", "−7")
                labels(card("Heart of Ramos")) shouldBe emptyList()
                val way = card("Way of the Pyromancer")
                labels(way) shouldBe emptyList()
                repo.findAbilityLocalization(way.hiddenAbilityIds.single().first)?.loyaltyCost shouldBe "+1"
            }
        }

        test("dungeon room IDs carry the room name separately from the ability text") {
            val repo = ForgeCardRepository.open()
            val dungeon = requireNotNull(repo.findTokenGrpIdByScript("lost_mine_of_phandelver"))
            val rooms =
                requireNotNull(repo.findByGrpId(dungeon)).abilityIds.map { (id, _) ->
                    requireNotNull(repo.findAbilityLocalization(id))
                }

            assertSoftly {
                rooms.map { it.roomName } shouldBe
                    listOf("Cave Entrance", "Goblin Lair", "Mine Tunnels", "Storeroom", "Dark Pool", "Fungi Cavern", "Temple of Dumathoin")
                rooms.first().text shouldBe "Cave Entrance — Scry 1."
            }
        }

        test("modal child IDs carry a tier title and a separate effect") {
            val repo = ForgeCardRepository.open()

            fun modes(card: String): List<AbilityLocalization> {
                val id = requireNotNull(repo.findGrpIdByName(card))
                requireNotNull(repo.findByGrpId(id))
                return requireNotNull(repo.lookupModalOptions(id)).childGrpIds.map { child ->
                    requireNotNull(repo.findAbilityLocalization(child))
                }
            }

            val tiered = modes("Tifa's Limit Break")
            val spree = modes("Explosive Derailment")
            assertSoftly {
                tiered.map { it.modeTitle } shouldBe listOf("Somersault", "Meteor Strikes", "Final Heaven")
                tiered[1].text shouldBe "Double target creature's power and toughness until end of turn."
                spree.map { it.modeTitle } shouldBe listOf(null, null)
                spree[1].text shouldBe "Destroy target artifact."
            }
        }

        test("keyword identity comes from each keyword declaration without changing printed text or other rows") {
            val repo = ForgeCardRepository.open()
            val data = requireNotNull(repo.findByGrpId(requireNotNull(repo.findGrpIdByName("Atraxa, Praetors' Voice"))))
            val rows = data.abilityIds.map { requireNotNull(repo.findAbilityLocalization(it.first)) }
            assertSoftly {
                rows.take(4).map { it.keyword } shouldBe listOf("Flying", "Vigilance", "Deathtouch", "Lifelink")
                rows.first().text shouldBe "Flying"
                data.abilityKinds.take(4).all { it == SlotKind.Keyword } shouldBe true
                rows.drop(4).all { it.keyword == null } shouldBe true
                data.keywordNames.containsAll(listOf("Flying", "Vigilance", "Deathtouch", "Lifelink")) shouldBe true
            }
        }

        test("an opening-hand action row reads as its effect's description, not its keyword declaration") {
            val repo = ForgeCardRepository.open()
            val data = requireNotNull(repo.findByGrpId(requireNotNull(repo.findGrpIdByName("Leyline Axe"))))
            val row = data.abilityIds.map { requireNotNull(repo.findAbilityLocalization(it.first)) }.first()
            row.text shouldBe "If this card is in your opening hand, you may begin the game with it on the battlefield."
            row.declaration shouldBe "MayEffectFromOpeningHand:FromHand"
        }

        test("an opening-hand keyword with a condition after its effect reads as that effect's description") {
            val repo = ForgeCardRepository.open()
            val data = requireNotNull(repo.findByGrpId(requireNotNull(repo.findGrpIdByName("Gemstone Caverns"))))
            val row =
                data.abilityIds
                    .map { requireNotNull(repo.findAbilityLocalization(it.first)) }
                    .single { it.declaration == "MayEffectFromOpeningHand:FromOpeningHand:!PlayFirst" }
            row.text shouldStartWith "If CARDNAME is in your opening hand and you're not the starting player"
        }

        test("a token identity names the script that defines it, and a card names none") {
            val repo = ForgeCardRepository.open()
            val cadet = requireNotNull(repo.findTokenGrpIdByScript("cadet"))
            val maker = requireNotNull(repo.findByGrpId(requireNotNull(repo.findGrpIdByName("Germinate Recruits"))))
            assertSoftly {
                repo.findTokenScript(cadet) shouldBe "cadet"
                maker.tokenGrpIds.values.map(repo::findTokenScript) shouldBe listOf("cadet")
                repo.findTokenScript(maker.grpId) shouldBe null
            }
        }

        test("every catalog name other than a face name resolves back to its card for deck entry") {
            // A face name may also be another card's own name; that card keeps it.
            val repo = ForgeCardRepository.open()
            val unresolved =
                repo.findAllGrpIds().flatMap { grpId ->
                    val faceNames = requireNotNull(repo.findByGrpId(grpId)).linkedFaceGrpIds.mapNotNull(repo::findNameByGrpId)
                    (repo.findNamesByGrpId(grpId) - faceNames.toSet())
                        .filter { repo.findDeckGrpIdByName(it) != grpId }
                        .map { "$it ($grpId)" }
                }

            unresolved shouldBe emptyList()
        }

        test("flavor names list with their card and resolve like the names they replace") {
            val repo = ForgeCardRepository.open()
            val rick = requireNotNull(repo.findGrpIdByName("Rick, Steadfast Leader"))
            val hauken = requireNotNull(repo.findGrpIdByName("Jacob Hauken, Inspector"))
            val haukenBack = requireNotNull(repo.findGrpIdByNameAnyFace("Hauken's Insight"))

            assertSoftly {
                repo.findNamesByGrpId(rick) shouldBe listOf("Rick, Steadfast Leader", "Greymond, Avacyn's Stalwart")
                repo.findGrpIdByName("Greymond, Avacyn's Stalwart") shouldBe rick
                repo.findDeckGrpIdByName("greymond, avacyn\u2019s stalwart") shouldBe rick
                repo.findNamesByGrpId(hauken) shouldContain "Jonathan Harker // Harker's Obsessive Inquiry"
                repo.findGrpIdByName("Harker's Obsessive Inquiry") shouldBe repo.findGrpIdByName("Hauken's Insight")
                repo.findGrpIdByNameAnyFace("Harker's Obsessive Inquiry") shouldBe haukenBack
                repo.findDeckGrpIdByName("Harker's Obsessive Inquiry") shouldBe hauken
            }
        }

        test("an index-opened catalog restores names and typed ability display facts") {
            val path = Files.createTempFile("catalog-index-", ".json")
            try {
                val archiveHash = "c".repeat(64)
                ForgeCardRepository.writeCatalogIndex(path, archiveHash)
                val repo = ForgeCardRepository.open(path, archiveHash)
                val rick = requireNotNull(ForgeCardRepository.open().findGrpIdByName("Rick, Steadfast Leader"))

                val ugin = requireNotNull(repo.findByGrpId(requireNotNull(repo.findGrpIdByName("Ugin, the Spirit Dragon"))))
                val loyalty = ugin.abilityIds.mapNotNull { (id, _) -> repo.findAbilityLocalization(id)?.loyaltyCost }
                val tiered = requireNotNull(repo.findGrpIdByName("Tifa's Limit Break"))
                requireNotNull(repo.findByGrpId(tiered))
                val titles =
                    requireNotNull(repo.lookupModalOptions(tiered)).childGrpIds.map { id ->
                        repo.findAbilityLocalization(id)?.modeTitle
                    }

                assertSoftly {
                    repo.findNamesByGrpId(rick) shouldBe listOf("Rick, Steadfast Leader", "Greymond, Avacyn's Stalwart")
                    repo.findDeckGrpIdByName("Greymond, Avacyn's Stalwart") shouldBe rick
                    loyalty shouldBe listOf("+2", "−X", "−10")
                    titles shouldBe listOf("Somersault", "Meteor Strikes", "Final Heaven")
                }
            } finally {
                Files.deleteIfExists(path)
            }
        }

        test("keyword rows read as their keyword title and keep the script declaration") {
            val repo = ForgeCardRepository.open()

            fun keywordRows(grpId: Int): List<AbilityLocalization> {
                val data = requireNotNull(repo.findByGrpId(grpId))
                return data.abilityIds
                    .zip(data.abilityKinds)
                    .filter { it.second == SlotKind.Keyword }
                    .map { requireNotNull(repo.findAbilityLocalization(it.first.first)) }
            }

            fun keywordRows(name: String): List<AbilityLocalization> = keywordRows(requireNotNull(repo.findGrpIdByName(name)))

            fun keywordTexts(name: String): List<String> = keywordRows(name).map { it.text }
            val cultist = requireNotNull(repo.findGrpIdByName("Cultist of the Absolute"))
            val grantedWard = requireNotNull(repo.findGrantedKeywordAbilityGrpId(cultist, "Ward:PayLife<3>"))
            assertSoftly {
                keywordRows("Wizard's Staff").map { it.declaration } shouldBe listOf("Equip:1:Wizard.YouCtrl:Wizard", "Equip:3")
                keywordRows("Smuggler's Copter").map { it.declaration } shouldBe listOf("Flying", "Crew:1")
                keywordRows(requireNotNull(repo.findTokenGrpIdByScript("w_1_1_human_ward"))).map { it.declaration } shouldBe
                    listOf("Ward:2")
                repo.findAbilityLocalization(grantedWard)?.declaration shouldBe "Ward:PayLife<3>"
                keywordTexts("Wizard's Staff") shouldBe listOf("Equip Wizard {1}", "Equip {3}")
                keywordTexts("Hulkbuster Armor") shouldBe listOf("Equip Hero {3}", "Equip {6}")
                keywordTexts("Bilbo's Ring") shouldBe listOf("Equip {4}", "Equip Halfling {1}")
                keywordTexts("Mjölnir, Hammer of Thor") shouldBe listOf("Equip worthy {1}")
                keywordTexts("Bonesplitter") shouldBe listOf("Equip {1}")
                keywordTexts("Darksteel Garrison") shouldBe listOf("Fortify {3}")
                keywordTexts("Lion Sash") shouldBe listOf("Reconfigure {2}")
                keywordTexts("Smuggler's Copter") shouldBe listOf("Flying", "Crew 1")
                keywordTexts("Reaper's Scythe").last() shouldBe "Death Sickle — Equip {2}"
                keywordRows("Wizard's Staff").map { it.keywordTitle } shouldBe listOf("Equip Wizard", "Equip")
                keywordRows("Reaper's Scythe").last().keywordTitle shouldBe "Death Sickle — Equip"
                keywordRows("Mental Journey").single().keywordTitle shouldBe "Basic landcycling"
                keywordRows("Mosquito Guard").last().keywordTitle shouldBe "Reinforce 1"
                keywordRows("Smuggler's Copter").map { it.keywordTitle } shouldBe listOf(null, null)
                repo.findAbilityLocalization(grantedWard)?.keywordTitle shouldBe null
            }
        }

        test("spell and activated ability rows without a script description read as rules text, never as script") {
            // Opened from an index, as browser hosts open it: Forge's own descriptions come with the index.
            val path = Files.createTempFile("catalog-index-", ".json")
            val archiveHash = "d".repeat(64)
            val repo =
                try {
                    ForgeCardRepository.writeCatalogIndex(path, archiveHash)
                    ForgeCardRepository.open(path, archiveHash)
                } finally {
                    Files.deleteIfExists(path)
                }

            fun rowTexts(name: String): List<String> =
                requireNotNull(repo.findByGrpId(requireNotNull(repo.findGrpIdByName(name)))).abilityIds.map {
                    requireNotNull(repo.findAbilityLocalization(it.first)).text
                }
            // Card ability lines with no description: identity key to the script line.
            val undescribed =
                repo.catalogIdentityIds.keys
                    .associateWith { it.substringAfter(":face:", "").substringAfter(":ability:", "").substringAfter(':') }
                    .filterValues { raw ->
                        val params = raw.split('|').map { it.substringBefore('$').trim() }
                        params.first() in listOf("AB", "SP") &&
                            listOf("SpellDescription", "TriggerDescription", "Description").none(params::contains)
                    }
            // A card's rows exist once the card is looked up.
            undescribed.keys
                .map {
                    it.substringBefore(
                        ":face:",
                    )
                }.distinct()
                .forEach { repo.findByGrpId(requireNotNull(repo.findGrpIdByName(it))) }
            val scriptRows =
                undescribed
                    .filter { (key, raw) ->
                        repo.findAbilityLocalization(repo.catalogIdentityIds.getValue(key))?.text in
                            listOf(null, raw)
                    }.keys
            assertSoftly {
                undescribed.size shouldBeGreaterThan 100
                scriptRows shouldBe emptySet()
                rowTexts("Zegana, Utopian Speaker") shouldContain "Adapt 4"
                rowTexts("Stormbreath Dragon") shouldContain
                    "Monstrosity 3 (If this creature isn\u2019t monstrous, put three +1/+1 counters on it and it becomes monstrous.)"
                rowTexts("Polukranos, World Eater") shouldContain
                    "Monstrosity X (If this creature isn\u2019t monstrous, put X +1/+1 counters on it and it becomes monstrous.)"
                rowTexts("Press into Service").first().let {
                    it shouldStartWith "Support 2"
                    it shouldEndWith
                        "Gain control of target creature until end of turn. Untap that creature. It gains haste until end of turn."
                }
                rowTexts("Arachnus Spinner") shouldContain
                    "Search your graveyard and/or library for a card named Arachnus Web and put it onto the battlefield " +
                    "attached to target creature. If you search your library this way, shuffle."
                rowTexts("Cobbled Lancer").first() shouldBe
                    "As an additional cost to cast this spell, exile a creature card from your graveyard."
            }
        }

        test("declared keywords with host-derived costs or calculated amounts stay symbolic") {
            fun text(declaration: String) = declaredKeywordText(declaration, requireNotNull(keywordDefinition(declaration)))
            assertSoftly {
                text("Blitz:CardManaCost") shouldBe "Blitz"
                text("Madness:ManaCost") shouldBe "Madness"
                text("Cycling") shouldBe "Cycling"
                text("Crew:N") shouldBe "Crew X"
                text("Soulshift:N") shouldBe "Soulshift X"
            }
        }

        test("deck entry resolves typographic or missing apostrophes") {
            val repo = ForgeCardRepository.open()
            assertSoftly {
                listOf("Commander's Plate", "Arcum's Astrolabe", "Urza's Saga").forEach { name ->
                    val canonical = requireNotNull(repo.findGrpIdByName(name))
                    repo.findDeckGrpIdByName(name.replace('\'', '\u2019')) shouldBe canonical
                    repo.findDeckGrpIdByNameAndSet(name.lowercase().replace('\'', '\u2019'), "") shouldBe canonical
                    repo.findDeckGrpIdByName(name.replace("'", "")) shouldBe canonical
                }
                val galleon = requireNotNull(repo.findGrpIdByName("Conqueror's Galleon"))
                repo.findDeckGrpIdByName("Conqueror\u2019s Foothold") shouldBe galleon
                repo.findDeckGrpIdByName("Conqueror\u2019s Galleon // Conqueror\u2019s Foothold") shouldBe galleon
                repo.findDeckGrpIdByName("Conqueror\u2019s Galleon // Urza\u2019s Saga") shouldBe null
                repo.findDeckGrpIdByName("Unknown\u2019s Unprinted Card") shouldBe null
            }
        }

        test("mana-producing loyalty rows stay activated while ordinary mana rows stay mana") {
            val repo = ForgeCardRepository.open()
            val ugin = requireNotNull(repo.findByGrpId(requireNotNull(repo.findGrpIdByName("Ugin, Eye of the Storms"))))
            val ring = requireNotNull(repo.findByGrpId(requireNotNull(repo.findGrpIdByName("Sol Ring"))))
            assertSoftly {
                ugin.abilityKinds.take(3) shouldBe List(3) { SlotKind.Activated }
                ring.abilityKinds.single() shouldBe SlotKind.Mana
            }
        }

        test("recipient-dependent granted costs resolve from cold catalogs in either lookup order") {
            val grants =
                mapOf(
                    "Falkenrath Gorger" to "Madness:ManaCost",
                    "Aminatou, Veil Piercer" to "Miracle:ManaCost:4",
                )
            val first = ForgeCardRepository.open()
            val second = ForgeCardRepository.open()
            grants.keys.forEach(first::findDeckGrpIdByName)
            grants.keys.reversed().forEach(second::findDeckGrpIdByName)

            grants.forEach { (name, keyword) ->
                val cardId = requireNotNull(first.findDeckGrpIdByName(name))
                val card = requireNotNull(first.findByGrpId(cardId))
                val abilityId = card.grantedKeywordAbilityIds.getValue(keyword)
                val localization = requireNotNull(first.findAbilityLocalization(abilityId))
                val definition = Keyword.getInstance(keyword)
                val costDescription =
                    if (keyword.startsWith("Miracle:")) {
                        "Its miracle cost is equal to its mana cost reduced by {4}."
                    } else {
                        "Its madness cost is equal to its mana cost."
                    }
                assertSoftly {
                    localization.keyword shouldBe definition.keyword.toString()
                    localization.text shouldBe "${definition.keyword.reminderText} $costDescription"
                    localization.manaCost shouldBe emptyList()
                    requireNotNull(first.findAbilityInfo(abilityId)).manaCost shouldBe emptyList()
                    second.findDeckGrpIdByName(name) shouldBe cardId
                    second.findByGrpId(cardId) shouldBe card
                    second.findAbilityLocalization(abilityId) shouldBe localization
                    first.findGrantedKeywordAbilityGrpId(cardId, keyword) shouldBe abilityId
                    first.findAbilityLocalization(abilityId) shouldBe localization
                }
            }
        }

        test("fixed and nonmana granted costs retain Forge titles and reminder text") {
            val repo = ForgeCardRepository.open()
            val grants =
                listOf(
                    Triple("Ashling, the Limitless", "Evoke:4", "Evoke"),
                    Triple("Tectonic Reformation", "Cycling:R", "Cycling"),
                    Triple("Astor, Bearer of Blades", "Equip:1", "Equip"),
                    Triple("Cultist of the Absolute", "Ward:PayLife<3>", null),
                )
            grants.forEach { (name, keyword, title) ->
                val cardId = requireNotNull(repo.findDeckGrpIdByName(name))
                val abilityId = requireNotNull(repo.findGrantedKeywordAbilityGrpId(cardId, keyword))
                requireNotNull(repo.findByGrpId(cardId)).grantedKeywordAbilityIds.getValue(keyword) shouldBe abilityId
                val definition = Keyword.getInstance(keyword)
                val localization = requireNotNull(repo.findAbilityLocalization(abilityId))
                assertSoftly {
                    localization.keyword shouldBe definition.title
                    localization.text shouldBe definition.reminderText
                    localization.keywordTitle shouldBe title
                    localization.manaCost shouldBe requireNotNull(repo.findAbilityInfo(abilityId)).manaCost
                }
            }
        }

        test("symbolic localization formats cost placeholders without binding or evaluating a recipient") {
            val keyword = "Cycling:ManaCost"
            val localization = requireNotNull(localizeGrantedKeyword(keyword))
            assertSoftly {
                localization.keyword shouldBe "Cycling"
                localization.keywordTitle shouldBe null
                localization.text shouldBe
                    "its mana cost, Discard this card: Draw a card. " +
                    "Its cycling cost is equal to its mana cost."
                localization.manaCost shouldBe emptyList()
                requireNotNull(localizeGrantedKeyword("Blitz:CardManaCost:Spell.Creature+cmcGE4")).keyword shouldBe "Blitz"
                localizeGrantedKeyword("Not a Forge keyword") shouldBe null
            }
        }

        test("activated keywords granted by Animate are available to card metadata") {
            val repository = ForgeCardRepository.open()
            val grants =
                mapOf(
                    "The Irencrag" to "Equip:3",
                    "Domesticated Watercourse" to "Equip:2",
                    "Captain Rex Nebula" to "Crew:2",
                )
            grants.forEach { (name, keyword) ->
                val cardId = requireNotNull(repository.findGrpIdByName(name)) { name }
                val card = requireNotNull(repository.findByGrpId(cardId))
                val abilityId = card.grantedKeywordAbilityIds.getValue(keyword)
                val localization = requireNotNull(repository.findAbilityLocalization(abilityId))
                assertSoftly {
                    repository.findGrantedKeywordAbilityGrpId(cardId, keyword) shouldBe abilityId
                    localization.keyword shouldBe Keyword.getInstance(keyword).title
                    (repository.findAbilityLocalization(abilityId) === localization) shouldBe true
                }
            }
        }

        test("deck entry resolves multi-face names written with any separator") {
            val repo = ForgeCardRepository.open()
            val split = requireNotNull(repo.findGrpIdByName("Fire // Ice"))
            val fellTheProfane = requireNotNull(repo.findGrpIdByName("Fell the Profane"))
            val etali = requireNotNull(repo.findGrpIdByName("Etali, Primal Conqueror"))
            val ojerKaslem = requireNotNull(repo.findGrpIdByName("Ojer Kaslem, Deepest Growth"))
            assertSoftly {
                listOf("Fire/Ice", "Fire//Ice", "Fire / Ice").forEach { name ->
                    repo.findDeckGrpIdByName(name) shouldBe split
                }
                repo.findDeckGrpIdByName("Insult//Injury") shouldBe
                    requireNotNull(repo.findGrpIdByName("Insult // Injury"))
                repo.findDeckGrpIdByName("Fell the Profane / Fell Mire") shouldBe fellTheProfane
                repo.findDeckGrpIdByName("Etali, Primal Conqueror / Etali, Primal Sickness") shouldBe etali
                repo.findDeckGrpIdByName("Ojer Kaslem, Deepest Growth / Temple of Cultivation") shouldBe ojerKaslem
                repo.findDeckGrpIdByName("Fell the Profane / Made Up Back Face") shouldBe null
            }
        }

        test("deck entry resolves names of one card joined by a separator, and not names of different cards") {
            val repo = ForgeCardRepository.open()
            val expected =
                mapOf(
                    "African Swallow / European Swallow" to "Birds of Paradise",
                    "Birds of Paradise / Birds of Paradise" to "Birds of Paradise",
                    "Sol Ring // Sol Ring" to "Sol Ring",
                    "Megatron / Megatron" to "Blightsteel Colossus",
                    "Chucky / Kardur, Doomscourge" to "Kardur, Doomscourge",
                    "Sir Didymus, Rider of Ambrosius / Sir Didymus, Faithful Companion" to "Lu Xun, Scholar General",
                    "Bloomvine Regent // Claim Territory // Bloomvine Regent" to "Bloomvine Regent",
                )
            assertSoftly {
                expected.forEach { (line, card) ->
                    val grpId = requireNotNull(repo.findGrpIdByName(card))
                    withClue(line) { repo.findDeckGrpIdByName(line) shouldBe grpId }
                }
                listOf("Sol Ring // Birds of Paradise", "Sol Ring // Sol Ring // Birds of Paradise", "Sol Ring // Made Up Card")
                    .forEach { line -> withClue(line) { repo.findDeckGrpIdByName(line) shouldBe null } }
            }
        }

        test("unknown printing set codes resolve by name") {
            val repo = ForgeCardRepository.open()
            val skullclamp = requireNotNull(repo.findDeckGrpIdByName("Skullclamp"))
            assertSoftly {
                listOf("PLST", "SPG", "40K", "MOM", "sld").forEach { setCode ->
                    repo.findDeckGrpIdByNameAndSet("Skullclamp", setCode) shouldBe skullclamp
                }
            }
        }

        test("granted keyword without its own cost stays symbolic instead of reading a host card") {
            // "Beam me up" is granted with the host spell's mana cost, so the
            // catalog entry has no cost detail of its own.
            val localization = requireNotNull(localizeGrantedKeyword("Beam me up"))
            assertSoftly {
                localization.keyword shouldBe "Beam me up"
                localization.text shouldBe
                    "You may cast this card from your graveyard for its mana cost " +
                    "if you also return a creature you control to its owner's hand. Then exile this spell. " +
                    "Its beam me up cost is equal to its mana cost."
                localization.manaCost shouldBe emptyList()
            }
        }

        test("a card that grants a host-cost keyword registers without a live host card") {
            val repo = ForgeCardRepository.open()
            val cardId = requireNotNull(repo.findDeckGrpIdByName("Scotty, Miracle Worker"))
            val card = requireNotNull(repo.findByGrpId(cardId))
            val abilityId = requireNotNull(card.grantedKeywordAbilityIds["Beam me up"])
            val localization = requireNotNull(repo.findAbilityLocalization(abilityId))
            localization.keyword shouldBe "Beam me up"
            localization.text.shouldContain("its mana cost")
        }

        test("calculated granted amounts remain symbolic in cold catalog lookup") {
            val repo = ForgeCardRepository.open()
            val cardId = requireNotNull(repo.findDeckGrpIdByName("Kodama of the Center Tree"))
            val card = requireNotNull(repo.findByGrpId(cardId))
            val abilityId = card.grantedKeywordAbilityIds.getValue("Soulshift:N")
            val expected = Keyword.getInstance("Soulshift:X")
            val localization = requireNotNull(repo.findAbilityLocalization(abilityId))
            assertSoftly {
                localization.keyword shouldBe expected.title
                localization.text shouldBe expected.reminderText
                localization.manaCost shouldBe emptyList()
                repo.findGrantedKeywordAbilityGrpId(cardId, "Soulshift:N") shouldBe abilityId
                localizeGrantedKeyword("Soulshift:X")?.keyword shouldBe localization.keyword
                localizeGrantedKeyword("Soulshift:X")?.text shouldBe localization.text
                localizeGrantedKeyword("Soulshift:3")?.keyword shouldBe "Soulshift 3"
                localizeGrantedKeyword("Soulshift:3")?.text shouldBe Keyword.getInstance("Soulshift:3").reminderText
            }
        }
    })
