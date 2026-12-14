package leyline.game.state

import forge.card.CardRarity
import forge.card.CardRules
import forge.game.ability.ApiType
import forge.game.card.Card
import forge.game.card.CardFactory
import forge.game.keyword.Keyword
import forge.game.zone.ZoneType
import forge.item.PaperCard
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.bridge.coord.resolveActionOffer
import leyline.bridge.handoff.ActionResponseKey
import leyline.bridge.handoff.GameActionBridge
import leyline.bridge.handoff.PlayerAction
import leyline.bridge.handoff.disambiguateActionCatalog
import leyline.bridge.types.ForgeCardId
import leyline.game.InMemoryCardRepository
import leyline.game.codes.SlotKind
import leyline.game.data.AbilityInfo
import leyline.game.data.CardData
import leyline.game.data.ForgeCardRepository
import leyline.game.data.KeywordAbilityIds
import leyline.game.data.catalogKeywords
import leyline.game.data.grantedKeywordAbilityGrpId
import leyline.game.mapping.ActionMapper
import leyline.game.mapping.ActivatedActionEmitter
import leyline.game.snapshot.SnapshotCapture
import leyline.testkit.BoardTest
import leyline.testkit.TestCardInjector
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.ActionsAvailableReq

class AbilityRegistryKeywordTest :
    BoardTest({

        test("attached reconfigure offers both modes on the card reconfigure ability row") {
            val board =
                startWithBoard { game, human, _ ->
                    val bearer = addCard("Grizzly Bears", human, ZoneType.Battlefield)
                    val equipment = addCard("Lizard Blades", human, ZoneType.Battlefield)
                    val attach = equipment.spellAbilities.single { it.api == ApiType.Attach }
                    attach.activatingPlayer = human
                    equipment.attachToEntity(bearer, attach, true)
                    repeat(3) { addCard("Plains", human, ZoneType.Battlefield) }
                    game.action.checkStaticAbilities(false)
                }
            val (bridge, game, _) = board
            val card = board.human.battlefield.card("Lizard Blades")
            val iid = bridge.instanceId(card)
            val projection = ActionMapper.buildProjectionFromSnapshot(1, SnapshotCapture.run(game, bridge, "test", 0), bridge)
            val offers = projection.offers.filter { it.action.instanceId == iid && it.action.actionType == ActionType.Activate_add3 }
            val objectRows = handshakeFull(game, bridge, 1).gameObjectsList.single { it.instanceId == iid }.uniqueAbilitiesList
            val unattach = offers.single { (it.command as PlayerAction.ActivateAbility).ability?.api == ApiType.Unattach }
            val attach = offers.single { (it.command as PlayerAction.ActivateAbility).ability?.api == ApiType.Attach }
            val reconfigureRow = objectRows.single { it.id == attach.action.uniqueAbilityId }
            assertSoftly {
                attach.action.abilityGrpId shouldBe KeywordAbilityIds.RECONFIGURE_ATTACH
                unattach.action.abilityGrpId shouldBe KeywordAbilityIds.RECONFIGURE_UNATTACH
                unattach.action.uniqueAbilityId shouldBe attach.action.uniqueAbilityId
                reconfigureRow.grpId shouldNotBe KeywordAbilityIds.RECONFIGURE_ATTACH
                for (offer in offers.filter { it.action.uniqueAbilityId != 0 && it.action.uniqueAbilityId != reconfigureRow.id }) {
                    objectRows.single { it.id == offer.action.uniqueAbilityId }.grpId shouldBe offer.action.abilityGrpId
                }
            }
        }

        fun equipment(
            declarations: List<String>,
            sharedRow: Boolean = false,
        ): Pair<Card, CardData> {
            val board = startWithBoard { _, _, _ -> }
            val rules =
                CardRules.Reader().readCard(
                    listOf("Name:Paired Equipment", "ManaCost:1", "Types:Artifact Equipment") + declarations.map { "K:$it" },
                )
            val card = Card.fromPaperCard(PaperCard(rules, "TST", CardRarity.Common), board.human)
            val data =
                CardData(
                    grpId = 9000,
                    titleId = 0,
                    power = "",
                    toughness = "",
                    colors = emptyList(),
                    types = emptyList(),
                    subtypes = emptyList(),
                    supertypes = emptyList(),
                    manaCost = emptyList(),
                    abilityIds = declarations.indices.map { (if (sharedRow) 9001 else 9001 + it) to 0 },
                    abilityKinds = declarations.map { SlotKind.Keyword },
                )
            return card to data
        }

        for (equipFirst in listOf(true, false)) {
            test("printed activations keep their own rows when the equip row comes ${if (equipFirst) "first" else "last"}") {
                val board = startWithBoard { _, _, _ -> }
                val rules =
                    CardRules.Reader().readCard(
                        listOf(
                            "Name:Research Equipment",
                            "ManaCost:1",
                            "Types:Artifact Equipment",
                            "A:AB$ Draw | Cost$ 2 | NumCards$ 1 | SpellDescription$ Draw a card.",
                            "K:Equip:3",
                        ),
                    )
                val card = Card.fromPaperCard(PaperCard(rules, "TST", CardRarity.Common), board.human)
                val equip =
                    card.keywords
                        .single { it.keyword == Keyword.EQUIP }
                        .abilities
                        .single()
                val draw = card.spellAbilities.single { it.api == ApiType.Draw }
                val rows = listOf(EQUIP_ROW to 1, ACTIVATED_ROW to 1)
                val data = catalogCard(EQUIPMENT_GRP_ID, if (equipFirst) rows else rows.reversed())
                val registry = AbilityRegistry.build(card, data, rowKeywords = { if (it == EQUIP_ROW) setOf("equip") else emptySet() })
                val identities = listOf(equip, draw).map { AbilityRegistry.resolveActivated(card, it, { data }, { _, _ -> registry }) }
                assertSoftly {
                    identities.map { it.abilityGrpId } shouldBe listOf(EQUIP_ROW, ACTIVATED_ROW)
                    identities.map { it.uniqueAbilityId } shouldBe if (equipFirst) listOf(50, 51) else listOf(51, 50)
                }

                card.removeIntrinsicKeyword(Keyword.EQUIP)
                val remaining = AbilityRegistry.build(card, data, rowKeywords = { if (it == EQUIP_ROW) setOf("equip") else emptySet() })
                remaining.forSpellAbility(draw) shouldBe ACTIVATED_ROW
                val legacy = data.copy(abilityKinds = emptyList())
                val rebuilt = AbilityRegistry.build(card, legacy, rowKeywords = { if (it == EQUIP_ROW) setOf("equip") else emptySet() })
                assertSoftly {
                    rebuilt.forSpellAbility(draw) shouldBe ACTIVATED_ROW
                    rebuilt.slotLayout.forgeIndexFor(ACTIVATED_ROW) shouldBe 0
                    rebuilt.slotLayout.forgeIndexFor(EQUIP_ROW) shouldBe -1
                }
            }
        }

        test("a deferred mana root uses the spare activated row after equip is bound") {
            val board = startWithBoard { _, _, _ -> }
            val rules =
                CardRules.Reader().readCard(
                    listOf(
                        "Name:Chiming Equipment",
                        "ManaCost:1",
                        "Types:Artifact Equipment",
                        "A:AB$ ChoosePlayer | Cost$ T | Choices$ Player | SubAbility$ DBMana | SpellDescription$ Choose a player.",
                        "SVar:DBMana:DB$ Mana | Produced$ C | Defined$ ChosenPlayer",
                        "K:Equip:3",
                    ),
                )
            val card = Card.fromPaperCard(PaperCard(rules, "TST", CardRarity.Common), board.human)
            val mana = card.manaAbilities.single { it.manaPart == null }
            val equip =
                card.keywords
                    .single { it.keyword == Keyword.EQUIP }
                    .abilities
                    .single()
            val data = catalogCard(EQUIPMENT_GRP_ID, listOf(EQUIP_ROW to 1, ACTIVATED_ROW to 1))
            val registry = AbilityRegistry.build(card, data, rowKeywords = { if (it == EQUIP_ROW) setOf("equip") else emptySet() })
            assertSoftly {
                registry.forSpellAbility(equip) shouldBe EQUIP_ROW
                registry.forSpellAbility(mana) shouldBe ACTIVATED_ROW
            }
        }

        test("distinct intrinsic equip declarations retain separate catalog and recipient identities") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Commander's Plate", human, ZoneType.Battlefield)
                    addCard("Isamaru, Hound of Konda", human, ZoneType.Battlefield).setCommander(true)
                    repeat(5) { addCard("Plains", human, ZoneType.Battlefield) }
                }
            val card = board.human.battlefield.card("Commander's Plate")
            val repository = ForgeCardRepository.open()
            val data = checkNotNull(repository.findByGrpId(checkNotNull(repository.findGrpIdByName(card.name))))
            val keywords = card.keywords.filter { it.isIntrinsic && it.keyword == Keyword.EQUIP }
            keywords.shouldHaveSize(2)
            val abilities = keywords.map { it.abilities.single() }
            val registry = AbilityRegistry.build(card, data)
            val identities = abilities.map { AbilityRegistry.resolveActivated(card, it, { data }, { _, _ -> registry }) }
            println(
                "equip declarations=${keywords.map {
                    it.original
                }} costs=${abilities.map { it.payCosts.toSimpleString() }} catalog=${data.abilityIds} identities=$identities",
            )

            assertSoftly {
                keywords.map { it.original } shouldBe listOf("Equip:3:Creature.IsCommander+YouCtrl:commander", "Equip:5")
                identities.map { it.abilityGrpId } shouldBe data.abilityIds.take(2).map { it.first }
                identities.map { it.uniqueAbilityId } shouldBe listOf(50, 51)
                abilities.map { registry.forSpellAbility(it) }.distinct().shouldHaveSize(2)
            }
            val (bridge, game, _) = board
            val iid = bridge.instanceId(card)
            val projection = ActionMapper.buildProjectionFromSnapshot(1, SnapshotCapture.run(game, bridge, "test", 0), bridge)
            val offers = projection.offers.filter { it.action.instanceId == iid && it.action.actionType == ActionType.Activate_add3 }
            val catalog = offers.mapIndexed { index, offer -> index.toLong() to offer }.groupBy { ActionResponseKey.from(it.second.action) }
            assertSoftly {
                offers.size shouldBe 2
                offers.map { it.action.abilityGrpId } shouldBe data.abilityIds.take(2).map { it.first }
                offers.map { it.action.uniqueAbilityId } shouldBe listOf(50, 51)
                bridge.abilityIdentities.ledger.ambiguousCatalogs() shouldBe emptyMap()
            }
            for ((index, offer) in offers.withIndex()) {
                val selected = checkNotNull(resolveActionOffer(catalog, offer.action)).second
                val command = selected.command as PlayerAction.ActivateAbility
                assertSoftly {
                    checkNotNull(command.ability).id shouldBe abilities[index].id
                    command.ability.payCosts.totalMana.cmc shouldBe listOf(3, 5)[index]
                    selected shouldBe offer
                }
            }
        }

        test("ordinary single equip retains its first keyword catalog identity") {
            val board = startWithBoard { _, human, _ -> addCard("Bonesplitter", human, ZoneType.Battlefield) }
            val card = board.human.battlefield.card("Bonesplitter")
            val repository = ForgeCardRepository.open()
            val data = checkNotNull(repository.findByGrpId(checkNotNull(repository.findGrpIdByName(card.name))))
            val ability =
                card.keywords
                    .single { it.keyword == Keyword.EQUIP }
                    .abilities
                    .single()
            val registry = AbilityRegistry.build(card, data)
            val identity = AbilityRegistry.resolveActivated(card, ability, { data }, { _, _ -> registry })
            identity.abilityGrpId shouldBe data.abilityIds.first().first
            identity.uniqueAbilityId shouldBe 50
        }

        for ((label, declarations) in listOf(
            "identical declarations" to listOf("Equip:2", "Equip:2"),
            "equal costs with distinct targets" to listOf("Equip:3:Creature.IsCommander+YouCtrl:commander", "Equip:3"),
        )) {
            test("$label retain one live keyword per declaration slot") {
                val (card, data) = equipment(declarations)
                val abilities = card.keywords.filter { it.isIntrinsic }.map { it.abilities.single() }
                abilities.shouldHaveSize(2)
                val registry = AbilityRegistry.build(card, data)
                assertSoftly {
                    abilities.map { registry.forSpellAbility(it) } shouldBe listOf(9001, 9002)
                    abilities.map { registry.forSpellAbility(it.copy()) } shouldBe listOf(9001, 9002)
                }
            }
        }

        test("identical declarations sharing a catalog row retain distinct per-object ordinals") {
            val (card, data) = equipment(listOf("Equip:2", "Equip:2"), sharedRow = true)
            val abilities = card.keywords.filter { it.isIntrinsic }.map { it.abilities.single() }
            abilities.shouldHaveSize(2)
            val registry = AbilityRegistry.build(card, data)
            val identities = abilities.map { AbilityRegistry.resolveActivated(card, it, { data }, { _, _ -> registry }) }
            identities.map { it.abilityGrpId } shouldBe listOf(9001, 9001)
            identities.map { it.uniqueAbilityId } shouldBe listOf(50, 51)
            val emitted = ActionsAvailableReq.newBuilder()
            val offers =
                identities.mapIndexed { index, identity ->
                    val ability = abilities[index]
                    ActivatedActionEmitter.emitActivatedAbilityAction(
                        emitted,
                        instanceId = 100,
                        grpId = data.grpId,
                        abilityGrpId = identity.abilityGrpId,
                        uniqueAbilityId = identity.uniqueAbilityId,
                        abilityCost = ability.payCosts.totalMana,
                        canPay = true,
                        envelope = ActivatedActionEmitter.Envelope.PERMANENT_SOURCE,
                    )
                    GameActionBridge.ActionOffer(
                        emitted.getActions(index),
                        PlayerAction.ActivateAbility(ForgeCardId(card.id), index, ability = ability),
                        forgeAbilityId = ability.id,
                    )
                }
            disambiguateActionCatalog(offers).dropped shouldBe emptyList()
            val catalog = offers.mapIndexed { index, offer -> index.toLong() to offer }.groupBy { ActionResponseKey.from(it.second.action) }
            for ((index, offer) in offers.withIndex()) {
                val response =
                    offer.action
                        .toBuilder()
                        .clearManaCost()
                        .clearAutoTapSolution()
                        .build()
                val selected = checkNotNull(resolveActionOffer(catalog, response)).second
                (selected.command as PlayerAction.ActivateAbility).ability?.id shouldBe abilities[index].id
            }
        }

        test("copied permanent states retain both intrinsic declaration slots") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Commander's Plate", human, ZoneType.Battlefield)
                    addCard("Sculpting Steel", human, ZoneType.Battlefield)
                }
            val source = board.human.battlefield.card("Commander's Plate")
            val copy = board.human.battlefield.card("Sculpting Steel")
            copy.addCloneState(
                CardFactory.getCloneStates(source, copy, copy.spellAbilities.single { it.isSpell }),
                board.game.nextTimestamp,
            )
            val repository = ForgeCardRepository.open()
            val data = checkNotNull(repository.findByGrpId(checkNotNull(repository.findGrpIdByName(source.name))))
            val abilities = copy.keywords.filter { it.keyword == Keyword.EQUIP }.map { it.abilities.single() }
            abilities.shouldHaveSize(2)
            val registry = AbilityRegistry.build(copy, data)
            abilities.map { registry.forSpellAbility(it) } shouldBe data.abilityIds.take(2).map { it.first }
        }

        test("normalized family fallback reserves a later exact declaration first") {
            val (card, data) = equipment(listOf("Equip:X", "Equip:5"))
            card.removeIntrinsicKeyword(Keyword.EQUIP)
            card.addIntrinsicKeywords(listOf("Equip:3", "Equip:5"))
            val abilities = card.keywords.filter { it.isIntrinsic }.map { it.abilities.single() }
            val registry = AbilityRegistry.build(card, data)
            abilities.map { registry.forSpellAbility(it) } shouldBe listOf(9001, 9002)
        }

        test("ambiguous normalized keyword families do not invent declaration assignments") {
            val (card, data) = equipment(listOf("Equip:X", "Equip:X:Creature.IsCommander+YouCtrl:commander"))
            card.removeIntrinsicKeyword(Keyword.EQUIP)
            card.addIntrinsicKeywords(listOf("Equip:2", "Equip:3"))
            val abilities = card.keywords.filter { it.isIntrinsic }.map { it.abilities.single() }
            val registry = AbilityRegistry.build(card, data)
            abilities.shouldHaveSize(2)
            abilities.forEach { registry.forSpellAbility(it).shouldBeNull() }
        }

        test("identical triggered keywords retain their declaration occurrences") {
            val (card, data) = equipment(listOf("Prowess", "Prowess"))
            val triggers = card.keywords.filter { it.isIntrinsic }.map { it.triggers.single() }
            triggers.shouldHaveSize(2)
            val registry = AbilityRegistry.build(card, data)
            triggers.map { registry.forTrigger(it.definitionId) } shouldBe listOf(9001, 9002)
        }

        test("a granted keyword from the same family does not consume an intrinsic slot") {
            val board =
                startWithBoard { game, human, _ ->
                    addCard("Commander's Plate", human, ZoneType.Battlefield)
                    addCard("Puresteel Paladin", human, ZoneType.Battlefield)
                    repeat(2) { addCard("Ornithopter", human, ZoneType.Battlefield) }
                    game.action.checkStaticAbilities(false)
                }
            val card = board.human.battlefield.card("Commander's Plate")
            val repository = ForgeCardRepository.open()
            val data = checkNotNull(repository.findByGrpId(checkNotNull(repository.findGrpIdByName(card.name))))
            val keywords = card.keywords.filter { it.keyword == Keyword.EQUIP }
            keywords.shouldHaveSize(3)
            val registry = AbilityRegistry.build(card, data, repository::grantedKeywordAbilityGrpId)
            val intrinsic = keywords.filter { it.isIntrinsic }.map { it.abilities.single() }
            val granted = keywords.single { !it.isIntrinsic }.abilities.single()
            assertSoftly {
                intrinsic.map { registry.forSpellAbility(it) } shouldBe data.abilityIds.take(2).map { it.first }
                val expectedGrant = repository.grantedKeywordAbilityGrpId(granted).shouldNotBeNull()
                registry.forSpellAbility(granted) shouldBe expectedGrant
            }
        }

        test("intrinsic keywords take the catalog row that names the same keyword wherever the catalog puts it") {
            val (bridge, _, _) = startWithBoard { _, _, _ -> }
            val emrakul = TestCardInjector.inject(bridge, 2, "Emrakul, the Aeons Torn", ZoneType.Battlefield).card
            val repository = emrakulCatalog()
            val data = checkNotNull(repository.findByGrpId(EMRAKUL_GRP_ID))
            val annihilator =
                emrakul
                    .getKeywords()
                    .single { it.keyword == Keyword.ANNIHILATOR }
                    .triggers
                    .single()
            val printedTriggers = emrakul.triggers.filter { it.isIntrinsic && it.keyword == null }
            val registry = AbilityRegistry.build(emrakul, data, rowKeywords = repository::catalogKeywords)

            assertSoftly {
                registry.forTrigger(annihilator.definitionId) shouldBe ANNIHILATOR_SIX_ROW
                printedTriggers shouldHaveSize 2
                printedTriggers.map { registry.forTrigger(it.definitionId) }.toSet() shouldBe setOf(15698, 1330)
            }
        }

        test("the row check counts Annihilator on Flying's row, where positional keyword rows put it") {
            val (bridge, _, _) = startWithBoard { _, _, _ -> }
            val emrakul = TestCardInjector.inject(bridge, 2, "Emrakul, the Aeons Torn", ZoneType.Battlefield).card
            val repository = emrakulCatalog()
            val annihilator =
                emrakul
                    .getKeywords()
                    .single { it.keyword == Keyword.ANNIHILATOR }
                    .triggers
                    .single()
            val ability = annihilator.ensureAbility().also { it.trigger = annihilator }
            val ledger = AbilityIdentityLedger(RowAgreement(repository))

            ledger.checkRow(AbilityIdentityLedger.Site.Trigger, ability, FLYING_ROW)
            ledger.checkRow(AbilityIdentityLedger.Site.Trigger, ability, ANNIHILATOR_SIX_ROW)

            assertSoftly {
                ledger.rowMismatches() shouldBe mapOf("trigger/Emrakul, the Aeons Torn: Annihilator keyword on row $FLYING_ROW" to 1)
            }
        }

        test("a keyword the catalog does not name skips a printed trigger row in its declaration position") {
            val (bridge, _, _) = startWithBoard { _, _, _ -> }
            val sojourners = TestCardInjector.inject(bridge, 1, "Grixis Sojourners", ZoneType.Hand).card
            // One row for the printed "cycle or dies" trigger, whose two events Forge scripts as two triggers.
            val rows = listOf(TRIGGER_ROW to 2, CYCLING_ROW to 1)
            val data = catalogCard(SOJOURNERS_GRP_ID, rows)
            val cycling =
                sojourners
                    .getKeywords()
                    .single { it.keyword == Keyword.CYCLING }
                    .abilities
                    .single()
            val ledger = AbilityIdentityLedger()
            val registry = AbilityRegistry.build(sojourners, data, ledger = ledger)
            val identity = AbilityRegistry.resolveActivated(sojourners, cycling, { data }, { _, _ -> registry })

            assertSoftly {
                sojourners.triggers.filter { it.isIntrinsic }.map { registry.forTrigger(it.definitionId) } shouldBe
                    listOf(TRIGGER_ROW, TRIGGER_ROW)
                identity.abilityGrpId shouldBe CYCLING_ROW
                identity.uniqueAbilityId shouldBe 51
                ledger.missedByReason() shouldBe mapOf("keyword-slot/no-row" to 1)
            }
        }

        test("a keyword left without a row does not take the printed trigger's row") {
            val board = startWithBoard { _, _, _ -> }
            val rules =
                CardRules.Reader().readCard(
                    listOf(
                        "Name:Unnamed Prowler",
                        "ManaCost:1",
                        "Types:Creature Human",
                        "PT:1/1",
                        "K:Prowess",
                        "A:AB$ Pump | Cost$ 1 | Defined$ Self | NumAtt$ +1 | SpellDescription$ CARDNAME gets +1/+0.",
                        "T:Mode$ ChangesZone | Origin$ Any | Destination$ Battlefield | ValidCard$ Card.Self | Execute$ TrigGain | " +
                            "TriggerDescription$ When CARDNAME enters, you gain 1 life.",
                        "SVar:TrigGain:DB$ GainLife | LifeAmount$ 1",
                    ),
                )
            val card = Card.fromPaperCard(PaperCard(rules, "TST", CardRarity.Common), board.human)
            val data = catalogCard(PROWLER_GRP_ID, listOf(ACTIVATED_ROW to 1, TRIGGER_ROW to 2))
            val prowess =
                card
                    .getKeywords()
                    .single { it.keyword == Keyword.PROWESS }
                    .triggers
                    .single()
            val printed = card.triggers.single { it.isIntrinsic && it.definitionId != prowess.definitionId }
            val ledger = AbilityIdentityLedger()

            val registry = AbilityRegistry.build(card, data, ledger = ledger)

            assertSoftly {
                registry.forTrigger(printed.definitionId) shouldBe TRIGGER_ROW
                ledger.missedByReason() shouldBe mapOf("keyword-slot/no-row" to 1)
            }
        }
    }) {
    private companion object {
        const val EMRAKUL_GRP_ID = 51281
        const val FLYING_ROW = 8
        const val ANNIHILATOR_SIX_ROW = 15700
        const val SOJOURNERS_GRP_ID = 9100
        const val TRIGGER_ROW = 9101
        const val CYCLING_ROW = 9103
        const val PROWLER_GRP_ID = 9200
        const val ACTIVATED_ROW = 9201
        const val EQUIPMENT_GRP_ID = 9300
        const val EQUIP_ROW = 9301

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

        /**
         * Emrakul's catalog shape: its keywords sit between its triggers and statics, and Annihilator and
         * Protection chain to their keyword base rows.
         */
        fun emrakulCatalog(): InMemoryCardRepository {
            val rows = listOf(138085 to 3, 15698 to 2, FLYING_ROW to 3, 381 to 3, ANNIHILATOR_SIX_ROW to 2, 1330 to 2)
            val bases = mapOf(381 to 21, ANNIHILATOR_SIX_ROW to 87)
            return InMemoryCardRepository().apply {
                registerData(
                    CardData(
                        grpId = EMRAKUL_GRP_ID,
                        titleId = 0,
                        power = "15",
                        toughness = "15",
                        colors = emptyList(),
                        types = emptyList(),
                        subtypes = emptyList(),
                        supertypes = emptyList(),
                        manaCost = emptyList(),
                        abilityIds = rows.map { it.first to 0 },
                        abilityKinds = rows.map { SlotKind.fromCategory(it.second) },
                        abilityCategories = rows.map { it.second },
                    ),
                    "Emrakul, the Aeons Torn",
                )
                rows.forEach { (id, category) -> registerAbilityInfo(id, AbilityInfo(bases[id] ?: 0, emptyList(), category)) }
            }
        }
    }
}
