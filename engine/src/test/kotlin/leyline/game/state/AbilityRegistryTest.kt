package leyline.game.state

import forge.card.CardRarity
import forge.card.CardRules
import forge.game.Game
import forge.game.ability.ApiType
import forge.game.card.Card
import forge.game.card.CardTraitChanges
import forge.game.cost.Cost
import forge.game.keyword.Keyword
import forge.game.player.Player
import forge.game.spellability.AbilityActivated
import forge.game.staticability.StaticAbilityMode
import forge.game.zone.ZoneType
import forge.item.PaperCard
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldNotBeSameInstanceAs
import leyline.bridge.types.AbilityDefinitionRef
import leyline.bridge.types.AbilityKeywordFamily
import leyline.bridge.types.ForgeCardId
import leyline.game.codes.SlotKind
import leyline.game.data.BasicLandAbilities
import leyline.game.data.CardData
import leyline.game.data.ForgeCardRepository
import leyline.game.data.KeywordAbilityIds
import leyline.game.event.GameEvent
import leyline.game.event.Zone
import leyline.testkit.BoardTest
import leyline.testkit.CardDataDeriver
import leyline.testkit.TestCardInjector
import leyline.tooling.simclient.chooseActivatedAction
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType

class AbilityRegistryTest :
    BoardTest({

        test("type-derived dual-land mana definitions retain their shared color identities") {
            val (bridge, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Bayou", human, ZoneType.Battlefield)
                }
            val bayou =
                game.players[0]
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .single { it.name == "Bayou" }
            val cardData = checkNotNull(bridge.cardRepository.findByGrpId(checkNotNull(bridge.cardRepository.findGrpIdByName("Bayou"))))
            val registry = AbilityRegistry.build(bayou, cardData)
            val generated =
                bayou.manaAbilities
                    .filter { BasicLandAbilities.byTypeDerivedManaAbility(bayou, it) != null }
                    .associateBy { it.manaPart.origProduced }

            assertSoftly {
                generated.keys shouldBe setOf("B", "G")
                registry.forSpellAbility(generated.getValue("B").definitionId) shouldBe 1003
                registry.forSpellAbility(generated.getValue("G")) shouldBe 1005
            }
        }

        test("normalized frame events invalidate affected ability registries") {
            val (bridge, _, _) =
                startWithBoard { _, human, _ ->
                    addCard("Pacifism", human, ZoneType.Battlefield)
                }
            val card =
                bridge
                    .getPlayer(leyline.bridge.types.SeatId(1))!!
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .single()
            val cardData = bridge.cardRepository.findByGrpId(bridge.cardRepository.findGrpIdByName(card.name)!!)
            val before = bridge.abilityRegistryFor(card, cardData)!!

            bridge.invalidateAbilityRegistries(
                listOf(GameEvent.ZoneChanged(ForgeCardId(card.id), Zone.Battlefield, Zone.Hand)),
            )

            val after = bridge.abilityRegistryFor(card, cardData)!!

            after.slotLayout shouldBe before.slotLayout
            after shouldNotBeSameInstanceAs before
        }

        test("Station activated ability maps to shared abilityGrpId 373") {
            val (b, _, _) = startWithBoard { _, _, _ -> }
            val injected = TestCardInjector.inject(b, 1, "Lumen-Class Frigate", ZoneType.Battlefield)
            val stationAbility =
                injected.card.spellAbilities.first { ability ->
                    ability.isActivatedAbility && ability.isIntrinsic && !ability.isManaAbility()
                }

            val registry = AbilityRegistry.build(injected.card, CardDataDeriver.fromForgeCard(injected.card, "Lumen-Class Frigate"))

            registry.forSpellAbility(stationAbility.id) shouldBe 373
        }

        test("a static granting two abilities resolves each catalog row") {
            val (_, game, _) =
                startWithBoard { _, human, _ ->
                    val land = addCard("Mountain", human, ZoneType.Battlefield)
                    addCard("Lithoform Blight", human, ZoneType.Battlefield).attachToEntity(land, null, true)
                    human.game.action.checkStaticAbilities(false)
                }
            val source =
                game.players[0]
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .single { it.name == "Lithoform Blight" }
            val land =
                game.players[0]
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .single { it.name == "Mountain" }
            val repository = ForgeCardRepository.open()
            val data = checkNotNull(repository.findByGrpId(checkNotNull(repository.findGrpIdByName(source.name))))
            val registry = AbilityRegistry.build(source, data)
            val grants = land.manaAbilities.filter { it.grantorStatic != null }
            assertSoftly {
                grants.shouldHaveSize(2)
                data.hiddenAbilityIds.shouldHaveSize(2)
                grants.map { registry.forSpellAbility(it) } shouldBe data.hiddenAbilityIds.map { it.first }
                grants.map { registry.forSpellAbility(it.copy()) } shouldBe data.hiddenAbilityIds.map { it.first }
            }
        }

        test("single continuously granted activated ability maps to its hidden slot") {
            val (_, game, _) =
                startWithBoard { _, human, _ ->
                    human.setSpeed(4)
                    addCard("Gas Guzzler", human, ZoneType.Battlefield)
                    human.game.action.checkStaticAbilities(false)
                }
            val card =
                game.players[0]
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .single { it.name == "Gas Guzzler" }
            val granted =
                card.changedCardTraits
                    .cellSet()
                    .flatMap { (it.value as? CardTraitChanges)?.getAbilities().orEmpty() }
                    .filter { it.isActivatedAbility && !it.isManaAbility() }
            granted.shouldHaveSize(1)
            val ability = granted.single()
            val data = CardDataDeriver.fromForgeCard(card, card.name)
            val registry = AbilityRegistry.build(card, data)

            assertSoftly {
                ability.grantorStatic.hostCard shouldBe card
                registry.grantedAbilityGrpId(ability) shouldBe 179264
                AbilityRegistry.resolveActivated(card, ability, { data }, { _, _ -> registry }).uniqueAbilityId shouldBe
                    GrantedAbilityIds.FIRST_GRANTED_ID
            }
        }

        test("multiple continuously granted abilities retain their source slot") {
            val (_, game, _) =
                startWithBoard { _, human, _ ->
                    human.setSpeed(4)
                    addCard("Gas Guzzler", human, ZoneType.Battlefield)
                    human.game.action.checkStaticAbilities(false)
                }
            val card =
                game.players[0]
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .single { it.name == "Gas Guzzler" }
            val first =
                card.changedCardTraits
                    .cellSet()
                    .flatMap { (it.value as? CardTraitChanges)?.getAbilities().orEmpty() }
                    .single { it.isActivatedAbility && !it.isManaAbility() }
            val data = CardDataDeriver.fromForgeCard(card, card.name)
            val registry = AbilityRegistry.build(card, data)

            registry.forSpellAbility(first) shouldBe 179264

            val second = first.copy(card, false).also { it.setGrantorStatic(first.grantorStatic) }
            card.addChangedCardTraits(
                listOf(second),
                emptyList(),
                emptyList(),
                emptyList(),
                { true },
                99L,
                99L,
                false,
            )

            assertSoftly {
                registry.forSpellAbility(first) shouldBe 179264
                registry.forSpellAbility(second) shouldBe 179264
                second.definitionId shouldBe first.definitionId
                AbilityRegistry.resolveActivated(card, first, { data }, { _, _ -> registry }).uniqueAbilityId shouldBe
                    GrantedAbilityIds.FIRST_GRANTED_ID
                AbilityRegistry.resolveActivated(card, second, { data }, { _, _ -> registry }).uniqueAbilityId shouldBe
                    GrantedAbilityIds.FIRST_GRANTED_ID + 1
            }
        }

        test("keyword-backed activated ability dispatches by activated index") {
            val cardName = "Ninja of the Deep Hours"
            val (b, _, _) = startWithBoard { _, _, _ -> }
            val injected = TestCardInjector.inject(b, 1, cardName, ZoneType.Hand)
            val ninjutsuAbility =
                injected.card.spellAbilities.single { ability ->
                    ability.isActivatedAbility && ability.isIntrinsic && !ability.isManaAbility()
                }

            val registry = AbilityRegistry.build(injected.card, CardDataDeriver.fromForgeCard(injected.card, cardName))

            registry.forSpellAbility(ninjutsuAbility.id) shouldBe 5341
            registry.slotLayout.forgeIndexFor(5341) shouldBe 0
        }

        test("Reconfigure attach and unattach share the card ability row and offer distinct mode ids") {
            val cardName = "Rabbit Battery"
            val (b, _, _) = startWithBoard { _, _, _ -> }
            val injected = TestCardInjector.inject(b, 1, cardName, ZoneType.Battlefield)
            val activated =
                injected.card.spellAbilities
                    .filter { it.isActivatedAbility && it.isIntrinsic && !it.isManaAbility() }
            activated.shouldHaveSize(2)

            val attach = activated.single { it.api == ApiType.Attach }
            val unattach = activated.single { it.api == ApiType.Unattach }
            val registry = AbilityRegistry.build(injected.card, CardDataDeriver.fromForgeCard(injected.card, cardName))

            assertSoftly {
                registry.forSpellAbility(attach.id) shouldBe 147974
                registry.forSpellAbility(unattach.id) shouldBe 147974
                AbilityRegistry.activationOfferGrpId(attach, 147974) shouldBe KeywordAbilityIds.RECONFIGURE_ATTACH
                AbilityRegistry.activationOfferGrpId(unattach, 147974) shouldBe KeywordAbilityIds.RECONFIGURE_UNATTACH
                val offers =
                    listOf(KeywordAbilityIds.RECONFIGURE_ATTACH, KeywordAbilityIds.RECONFIGURE_UNATTACH).map {
                        Action
                            .newBuilder()
                            .setActionType(ActionType.Activate_add3)
                            .setInstanceId(injected.instanceId)
                            .setAbilityGrpId(it)
                            .build()
                    }
                chooseActivatedAction(attach, registry, injected.instanceId, offers, emptySet()) shouldBe offers[0]
                chooseActivatedAction(unattach, registry, injected.instanceId, offers, emptySet()) shouldBe offers[1]
                registry.slotLayout.forgeIndexFor(147974) shouldBe 0
                registry.slotLayout.forgeIndexFor(244) shouldBe 1
            }

            injected.card.name = "Mishra's Warform"
            val renamedRegistry = AbilityRegistry.build(injected.card, CardDataDeriver.fromForgeCard(injected.card, cardName))
            assertSoftly {
                renamedRegistry.forSpellAbility(attach.id) shouldBe 147974
                renamedRegistry.forSpellAbility(unattach.id) shouldBe 147974
            }
        }

        test("unclaimed intrinsic static maps to matching intrinsic ability slot") {
            val (_, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Pacifism", human, ZoneType.Battlefield)
                }
            val pacifism =
                game.players[0]
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .first { it.name == "Pacifism" }
            val restriction =
                pacifism.staticAbilities.single {
                    it.checkMode(StaticAbilityMode.CantAttack) && it.checkMode(StaticAbilityMode.CantBlock)
                }

            val registry = AbilityRegistry.build(pacifism, CardDataDeriver.fromForgeCard(pacifism, "Pacifism"))

            registry.forStaticAbility(restriction.id) shouldBe 1083
        }

        test("unclaimed printed static maps with legacy slot data") {
            val (_, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Pacifism", human, ZoneType.Battlefield)
                }
            val pacifism =
                game.players[0]
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .first { it.name == "Pacifism" }
            val restriction =
                pacifism.staticAbilities.single {
                    it.checkMode(StaticAbilityMode.CantAttack) && it.checkMode(StaticAbilityMode.CantBlock)
                }
            restriction.setIntrinsic(false)
            val cardData =
                CardDataDeriver.fromForgeCard(pacifism, "Pacifism").copy(
                    abilityIds = listOf(1027 to 605, 1083 to 62428),
                    abilityKinds = emptyList(),
                )

            val registry = AbilityRegistry.build(pacifism, cardData)

            registry.forStaticAbility(restriction.id) shouldBe 1083
        }

        test("planeswalker loyalty abilities map to distinct abilityGrpId slots") {
            val cardName = "Chandra, Torch of Defiance"
            val (b, game, _) = startWithBoard { _, _, _ -> }

            // Inject planeswalker onto battlefield
            val injected =
                TestCardInjector.inject(
                    b,
                    1,
                    cardName,
                    ZoneType.Battlefield,
                )
            val card = injected.card

            // Derive CardData from the live card (has game context → full abilities),
            // stamped with client identity from the fixture.
            val cardData = CardDataDeriver.fromForgeCard(card, cardName)

            // Chandra has 4 loyalty abilities (all activated, non-mana)
            val loyaltyAbilities =
                card.spellAbilities
                    .filter { it.isActivatedAbility && !it.isManaAbility() }
            loyaltyAbilities.shouldHaveSize(4)

            // Chandra's fixture has ability ids for all 4 loyalty abilities.
            cardData.abilityIds.shouldHaveSize(4)

            // Build registry
            val registry = AbilityRegistry.build(card, cardData)

            // Each loyalty ability should map to a distinct abilityGrpId
            val mappedGrpIds =
                loyaltyAbilities.map { sa ->
                    val mapped = registry.forSpellAbility(sa.id)
                    mapped.shouldNotBeNull()
                    mapped
                }
            mappedGrpIds.distinct().shouldHaveSize(4)

            // The mapped grpIds should match the slots from cardData.abilityIds
            val expectedSlots = cardData.abilityIds.map { it.first }
            mappedGrpIds shouldBe expectedSlots
        }

        // When CardData carries Arena-style
        // abilityKinds with a non-activated slot (trigger/static) interleaved
        // before the activated abilities, the registry must skip those slots
        // when assigning Forge activated SAs to abilityGrpIds.
        test("trigger slot interleaved before activated abilities does not shift mapping") {
            val cardName = "Kaito, Cunning Infiltrator"
            val (b, _, _) = startWithBoard { _, _, _ -> }

            val injected =
                TestCardInjector.inject(
                    b,
                    1,
                    cardName,
                    ZoneType.Battlefield,
                )
            val card = injected.card

            val activated =
                card.spellAbilities
                    .filter { it.isActivatedAbility && !it.isManaAbility() && it.isIntrinsic }
            activated.shouldHaveSize(3) // [+1], [-2], [-9]

            // Simulate Arena's actual slot layout: trigger first, then activated.
            // The grpIds match Arena DB for Kaito (grpId 93757):
            //   slot 0 = 175794 (trigger)
            //   slot 1 = 175795 ([+1])
            //   slot 2 = 175796 ([-2])
            //   slot 3 = 175798 ([-9])
            val arenaShapedCardData =
                CardData(
                    grpId = 93757,
                    titleId = 0,
                    power = "",
                    toughness = "3",
                    colors = emptyList(),
                    types = emptyList(),
                    subtypes = emptyList(),
                    supertypes = emptyList(),
                    abilityIds =
                        listOf(
                            175794 to 0,
                            175795 to 0,
                            175796 to 0,
                            175798 to 0,
                        ),
                    abilityKinds =
                        listOf(
                            SlotKind.Intrinsic,
                            SlotKind.Activated,
                            SlotKind.Activated,
                            SlotKind.Activated,
                        ),
                    manaCost = emptyList(),
                )

            val registry = AbilityRegistry.build(card, arenaShapedCardData)

            // Forward direction (forSpellAbility): each Forge activated SA
            // should map to an Arena Activated slot, skipping the trigger at
            // slot 0. Order in card.spellAbilities is [+1], [-2], [-9] per
            // the Forge card definition.
            val mapped =
                activated.map { sa ->
                    val grp = registry.forSpellAbility(sa.id)
                    grp.shouldNotBeNull()
                    grp
                }
            mapped shouldBe listOf(175795, 175796, 175798)

            // Reverse direction (slotLayout.forgeIndexFor): the dispatch
            // path used by ActionPerformer.resolveAbilityIndex. Indices are
            // into the Forge-order non-mana activated list (which excludes
            // triggers/statics), so the trigger at slot 0 must return null
            // and each Activated slot must produce its position among the
            // Activated slots — not its raw slot index.
            assertSoftly(registry.slotLayout) {
                forgeIndexFor(175794).shouldBeNull() // trigger — not activatable
                forgeIndexFor(175795) shouldBe 0 // [+1]
                forgeIndexFor(175796) shouldBe 1 // [-2]
                forgeIndexFor(175798) shouldBe 2 // [-9]
            }
        }

        test("raw intrinsic categories separate mixed static and trigger slots") {
            val cardName = "Heliod, Sun-Crowned"
            val (bridge, _, _) = startWithBoard { _, _, _ -> }
            val card = TestCardInjector.inject(bridge, 1, cardName, ZoneType.Battlefield).card
            val cardData = CardDataDeriver.fromForgeCard(card, cardName)
            val devotionStatic = card.staticAbilities.single { it.getParam("CheckSVar") == "X" }
            val lifeGainTrigger = card.triggers.single { it.mode == forge.game.trigger.TriggerType.LifeGained }

            val registry = AbilityRegistry.build(card, cardData)

            assertSoftly {
                cardData.abilityCategories shouldBe listOf(3, 3, 2, 1)
                registry.forStaticAbility(devotionStatic.id) shouldBe 100654
                registry.forTrigger(lifeGainTrigger.id) shouldBe 136666
            }
        }

        test("both events of a two-event trigger map to its one row when an activated row leads") {
            val (bridge, _, _) = startWithBoard { _, _, _ -> }
            val card = TestCardInjector.inject(bridge, 1, "Inferno Titan", ZoneType.Battlefield).card
            val cardData =
                catalogCard(
                    INFERNO_TITAN_GRP_ID,
                    listOf(INFERNO_TITAN_PUMP to ACTIVATED_CATEGORY, INFERNO_TITAN_ENTERS_OR_ATTACKS to AbilityRegistry.TRIGGER_CATEGORY),
                )
            val pump = card.spellAbilities.single { it.isActivatedAbility && it.isIntrinsic }

            val registry = AbilityRegistry.build(card, cardData)

            assertSoftly {
                card.triggers.map { it.isSecondary } shouldBe listOf(false, true)
                card.triggers.map { registry.forTrigger(it.definitionId) } shouldBe
                    listOf(INFERNO_TITAN_ENTERS_OR_ATTACKS, INFERNO_TITAN_ENTERS_OR_ATTACKS)
                registry.forSpellAbility(pump) shouldBe INFERNO_TITAN_PUMP
            }
        }

        test("a Secondary trigger without a description pairs with no other trigger") {
            val human = startWithBoard { _, _, _ -> }.human
            val card =
                scriptedCard(
                    human,
                    "A:AB$ GainLife | Cost$ 1 | LifeAmount$ 1 | SpellDescription$ You gain 1 life.",
                    "T:Mode$ ChangesZone | Origin$ Any | Destination$ Battlefield | ValidCard$ Card.Self | Execute$ TrigGain",
                    "T:Mode$ Attacks | ValidCard$ Card.Self | Execute$ TrigDraw | Secondary$ True",
                )
            val cardData =
                catalogCard(
                    SCRIPTED_GRP_ID,
                    listOf(
                        ACTIVATED_ROW to ACTIVATED_CATEGORY,
                        FIRST_TRIGGER_ROW to AbilityRegistry.TRIGGER_CATEGORY,
                    ),
                )

            val registry = AbilityRegistry.build(card, cardData)

            // Two unpaired triggers do not line up with one trigger row, and neither takes the activated row.
            card.triggers.map { registry.forTrigger(it.definitionId) } shouldBe listOf(null, null)
        }

        test("a two-event trigger maps to one row per trigger on the Forge catalog") {
            val (bridge, _, _) = startWithBoard { _, _, _ -> }
            val card = TestCardInjector.inject(bridge, 1, "Carrot Cake", ZoneType.Battlefield).card
            val repository = ForgeCardRepository.open()
            val cardData = checkNotNull(repository.findByGrpId(checkNotNull(repository.findGrpIdByName(card.name))))
            val triggerRows =
                cardData.abilityIds
                    .zip(cardData.abilityCategories)
                    .filter { it.second == AbilityRegistry.TRIGGER_CATEGORY }
                    .map { it.first.first }
            val sacrifice = card.spellAbilities.single { it.isActivatedAbility && it.isIntrinsic }

            val registry = AbilityRegistry.build(card, cardData)

            assertSoftly {
                triggerRows.size shouldBe 2
                card.triggers.map { registry.forTrigger(it.definitionId) } shouldBe triggerRows
                registry.forSpellAbility(sacrifice) shouldNotBe null
                registry.forSpellAbility(sacrifice) shouldNotBe triggerRows.first()
            }
        }

        test("a Saga's other printed trigger keeps its own row beside the chapter rows on the Forge catalog") {
            val (bridge, _, _) = startWithBoard { _, _, _ -> }
            val card = TestCardInjector.inject(bridge, 1, "The Best of Both Worlds", ZoneType.Battlefield).card
            val repository = ForgeCardRepository.open()
            val cardData = checkNotNull(repository.findByGrpId(checkNotNull(repository.findGrpIdByName(card.name))))
            // Rows: the Chapter keyword, chapters I to III, then the printed cleanup trigger.
            val triggerRows =
                cardData.abilityIds
                    .zip(cardData.abilityCategories)
                    .filter { it.second == AbilityRegistry.TRIGGER_CATEGORY }
                    .map { it.first.first }
            val chapters = card.triggers.filter { (it.chapter ?: 0) >= 1 }.sortedBy { it.chapter }
            val cleanup = card.triggers.single { (it.chapter ?: 0) == 0 }

            val registry =
                AbilityRegistry.build(card, cardData, rowBaseId = { row -> repository.findAbilityInfo(row)?.baseId ?: 0 })

            assertSoftly {
                triggerRows.size shouldBe 4
                chapters.map { registry.forTrigger(it.definitionId) } shouldBe triggerRows.take(3)
                registry.forTrigger(cleanup.definitionId) shouldBe triggerRows.last()
            }
        }

        test("a two-event trigger maps both events to its one row on a one-row-per-ability catalog") {
            val (bridge, _, _) = startWithBoard { _, _, _ -> }
            val card = TestCardInjector.inject(bridge, 1, "Carrot Cake", ZoneType.Battlefield).card
            val cardData =
                catalogCard(
                    CARROT_CAKE_GRP_ID,
                    listOf(CARROT_CAKE_ENTERS_OR_SACRIFICED to AbilityRegistry.TRIGGER_CATEGORY, FOOD_SACRIFICE to ACTIVATED_CATEGORY),
                )
            val sacrifice = card.spellAbilities.single { it.isActivatedAbility && it.isIntrinsic }

            val registry = AbilityRegistry.build(card, cardData)

            assertSoftly {
                card.triggers.map { registry.forTrigger(it.definitionId) } shouldBe
                    listOf(CARROT_CAKE_ENTERS_OR_SACRIFICED, CARROT_CAKE_ENTERS_OR_SACRIFICED)
                registry.forSpellAbility(sacrifice) shouldBe FOOD_SACRIFICE
            }
        }

        test("Saga chapters that share one printed ability map to their own chapter rows") {
            val (bridge, _, _) = startWithBoard { _, _, _ -> }
            val card = TestCardInjector.inject(bridge, 1, "Rite of Belzenlok", ZoneType.Battlefield).card
            val chapterRows = listOf(BELZENLOK_CHAPTER_I, BELZENLOK_CHAPTER_II, BELZENLOK_CHAPTER_III)
            // A non-chapter trigger row ahead of the chapters must not shift them.
            val cardData =
                catalogCard(
                    BELZENLOK_GRP_ID,
                    (listOf(FIRST_TRIGGER_ROW) + chapterRows).map { it to AbilityRegistry.TRIGGER_CATEGORY },
                )

            val registry = AbilityRegistry.build(card, cardData, rowBaseId = { if (it in chapterRows) CHAPTER_BASE_ID else 0 })

            card.triggers.sortedBy { it.chapter }.map { registry.forTrigger(it.definitionId) } shouldBe chapterRows
        }

        test("Saga chapters keep the keyword's row when chapter rows do not match the chapters one to one") {
            val (bridge, _, _) = startWithBoard { _, _, _ -> }
            val card = TestCardInjector.inject(bridge, 1, "Rite of Belzenlok", ZoneType.Battlefield).card
            // One row for chapters I and II, one for III.
            val chapterRows = listOf(BELZENLOK_CHAPTER_I, BELZENLOK_CHAPTER_III)
            val cardData = catalogCard(BELZENLOK_GRP_ID, chapterRows.map { it to AbilityRegistry.TRIGGER_CATEGORY })

            val registry = AbilityRegistry.build(card, cardData, rowBaseId = { if (it in chapterRows) CHAPTER_BASE_ID else 0 })

            card.triggers
                .sortedBy { it.chapter }
                .map { registry.forTrigger(it.definitionId) }
                .toSet() shouldBe
                setOf(BELZENLOK_CHAPTER_I)
        }

        test("mana slot interleaved before activated land ability does not shift mapping") {
            val cardName = "Racers' Ring"
            val (b, _, _) = startWithBoard { _, _, _ -> }
            val injected = TestCardInjector.inject(b, 1, cardName, ZoneType.Battlefield)
            val card = injected.card
            val manaAbility = card.spellAbilities.single { it.isManaAbility() && it.isIntrinsic }
            val drawAbility =
                card.spellAbilities.single {
                    it.isActivatedAbility && !it.isManaAbility() && it.isIntrinsic
                }
            val cardData = CardDataDeriver.fromForgeCard(card, cardName)

            val registry = AbilityRegistry.build(card, cardData)

            assertSoftly {
                cardData.abilityKinds shouldBe listOf(SlotKind.Intrinsic, SlotKind.Mana, SlotKind.Activated)
                registry.forSpellAbility(manaAbility.id) shouldBe 1131
                registry.forSpellAbility(drawAbility.id) shouldBe 149629
                registry.slotLayout.forgeIndexFor(149629) shouldBe 0
            }
        }

        test("Evolved Sleeper activated abilities map to per-ability rows") {
            val cardName = "Evolved Sleeper"
            val (b, _, _) = startWithBoard { _, _, _ -> }
            val injected = TestCardInjector.inject(b, 1, cardName, ZoneType.Battlefield)
            val activatedAbilities =
                injected.card.spellAbilities
                    .filter { it.isActivatedAbility && it.isIntrinsic && !it.isManaAbility() }
            val cardData = CardDataDeriver.fromForgeCard(injected.card, cardName)

            val registry = AbilityRegistry.build(injected.card, cardData)

            assertSoftly {
                activatedAbilities shouldHaveSize 3
                registry.forSpellAbility(activatedAbilities[0].id) shouldBe 152784
                registry.forSpellAbility(activatedAbilities[1].id) shouldBe 152785
                registry.forSpellAbility(activatedAbilities[2].id) shouldBe 152786
            }
        }

        test("typed definition references resolve spell trigger and static namespaces") {
            val (b, _, _) = startWithBoard { _, _, _ -> }
            val bondwarden = TestCardInjector.inject(b, 1, "Enduring Bondwarden", ZoneType.Battlefield).card
            val ninja = TestCardInjector.inject(b, 1, "Ninja of the Deep Hours", ZoneType.Hand).card
            val pacifism = TestCardInjector.inject(b, 1, "Pacifism", ZoneType.Battlefield).card
            val activated = ninja.spellAbilities.single { it.isActivatedAbility && !it.isManaAbility() }
            val backupTrigger =
                bondwarden
                    .getKeywords()
                    .first { it.keyword == Keyword.BACKUP }
                    .triggers
                    .single()
            val restriction =
                pacifism.staticAbilities.single {
                    it.checkMode(StaticAbilityMode.CantAttack) && it.checkMode(StaticAbilityMode.CantBlock)
                }
            val bondwardenRegistry = AbilityRegistry.build(bondwarden, CardDataDeriver.fromForgeCard(bondwarden, bondwarden.name))
            val ninjaRegistry = AbilityRegistry.build(ninja, CardDataDeriver.fromForgeCard(ninja, ninja.name))
            val pacifismRegistry = AbilityRegistry.build(pacifism, CardDataDeriver.fromForgeCard(pacifism, pacifism.name))

            assertSoftly {
                ninjaRegistry.resolve(AbilityDefinitionRef.SpellAbility(activated.definitionId))?.definition shouldBe
                    AbilityDefinitionRef.SpellAbility(activated.definitionId)
                bondwardenRegistry.resolve(AbilityDefinitionRef.Trigger(backupTrigger.definitionId))?.keywordFamily shouldBe
                    AbilityKeywordFamily.Backup
                pacifismRegistry.resolve(AbilityDefinitionRef.StaticAbility(restriction.definitionId))?.abilityGrpId shouldBe 1083
                bondwardenRegistry.resolve(AbilityDefinitionRef.StaticAbility(backupTrigger.definitionId)) shouldBe null
            }
        }

        test("copied same-shape activated abilities resolve by definition") {
            val card = Card(999, null as Game?)
            card.name = "Same Shape"

            fun ability(): AbilityActivated =
                object : AbilityActivated(card, Cost("1", true), null) {
                    override fun resolve() = Unit
                }.also {
                    it.api = ApiType.Draw
                    card.addSpellAbility(it)
                }
            val first = ability()
            val second = ability()
            val firstCopy = first.copy()
            val secondCopy = second.copy()
            val cardData =
                CardData(
                    grpId = 9000,
                    titleId = 0,
                    power = "",
                    toughness = "",
                    colors = emptyList(),
                    types = emptyList(),
                    subtypes = emptyList(),
                    supertypes = emptyList(),
                    abilityIds = listOf(9001 to 0, 9002 to 0),
                    abilityKinds = listOf(SlotKind.Activated, SlotKind.Activated),
                    manaCost = emptyList(),
                )
            val registry = AbilityRegistry.build(card, cardData)

            assertSoftly {
                first.api shouldBe second.api
                first.payCosts.toSimpleString() shouldBe second.payCosts.toSimpleString()
                firstCopy.id shouldNotBe first.id
                secondCopy.id shouldNotBe second.id
                firstCopy.definitionId shouldBe first.definitionId
                secondCopy.definitionId shouldBe second.definitionId
                registry.forSpellAbility(firstCopy) shouldBe 9001
                registry.forSpellAbility(secondCopy) shouldBe 9002
            }
        }
    }) {
    private companion object {
        const val ACTIVATED_CATEGORY = 1
        const val CHAPTER_BASE_ID = 166
        const val INFERNO_TITAN_GRP_ID = 37428
        const val INFERNO_TITAN_PUMP = 1097
        const val INFERNO_TITAN_ENTERS_OR_ATTACKS = 92958
        const val BELZENLOK_GRP_ID = 67308
        const val BELZENLOK_CHAPTER_I = 119276
        const val BELZENLOK_CHAPTER_II = 119277
        const val BELZENLOK_CHAPTER_III = 118827
        const val CARROT_CAKE_GRP_ID = 91543
        const val CARROT_CAKE_ENTERS_OR_SACRIFICED = 173829
        const val FOOD_SACRIFICE = 197
        const val SCRIPTED_GRP_ID = 9300
        const val ACTIVATED_ROW = 9303
        const val FIRST_TRIGGER_ROW = 9301

        fun scriptedCard(
            owner: Player,
            vararg triggers: String,
        ): Card {
            val rules =
                CardRules.Reader().readCard(
                    listOf("Name:Scripted Sentry", "ManaCost:1", "Types:Creature Human", "PT:1/1") +
                        triggers +
                        listOf("SVar:TrigGain:DB$ GainLife | LifeAmount$ 1", "SVar:TrigDraw:DB$ Draw"),
                )
            return Card.fromPaperCard(PaperCard(rules, "TST", CardRarity.Common), owner)
        }

        fun catalogCard(
            grpId: Int,
            rows: List<Pair<Int, Int>>,
        ) = CardData(
            grpId = grpId,
            titleId = 0,
            power = "",
            toughness = "",
            colors = emptyList(),
            types = emptyList(),
            subtypes = emptyList(),
            supertypes = emptyList(),
            manaCost = emptyList(),
            abilityIds = rows.map { it.first to 0 },
            abilityKinds = rows.map { SlotKind.fromCategory(it.second) },
            abilityCategories = rows.map { it.second },
        )
    }
}
