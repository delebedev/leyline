package leyline.bridge.coord

import forge.card.mana.ManaCostShard
import forge.game.cost.Cost
import forge.game.keyword.Keyword
import forge.game.mana.ManaCostBeingPaid
import forge.game.spellability.AlternativeCost
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeSameInstanceAs
import leyline.bridge.PriorityActionCandidates
import leyline.bridge.handoff.DeferredCastCostPlan.AdditionalCostKind
import leyline.bridge.handoff.DeferredCastCostPlan.CastEffectComparison
import leyline.bridge.handoff.GameActionBridge
import leyline.bridge.handoff.PlayerAction
import leyline.bridge.types.ForgeCardId
import leyline.config.CostChoicePresentation
import leyline.game.InMemoryCardRepository
import leyline.game.bundle.CastingTimeOptionsBuilder
import leyline.game.data.AbilityInfo
import leyline.game.data.AbilityLocalization
import leyline.game.data.CardRepository
import leyline.game.data.ForgeCardRepository
import leyline.game.mapping.ActionMapper
import leyline.testkit.Board
import leyline.testkit.BoardTest
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor
import wotc.mtgo.gre.external.messaging.Messages.ParameterType

private fun Board.optionalRows(
    name: String,
    cards: CardRepository,
): List<Int> {
    val card = human.getZone(ZoneType.Hand).cards.single { it.name == name }
    val spell = card.getSpells().first().apply { activatingPlayer = human }
    val grpId = cards.findGrpIdByName(name).shouldNotBeNull()
    val offer =
        GameActionBridge.ActionOffer(
            Action
                .newBuilder()
                .setActionType(ActionType.Cast)
                .setGrpId(grpId)
                .setInstanceId(123)
                .build(),
            PlayerAction.CastSpell(ForgeCardId(card.id), 0, ability = spell),
        )
    val result = DeferredCastCostPlanMaterializer.materialize(offer, cards) { 1L }.shouldNotBeNull()
    return result.plan.optional
        .shouldNotBeNull()
        .entries
        .map { it.abilityGrpId }
}

private fun BoardTest.checkRows(
    name: String,
    rows: List<Int>,
    expected: List<Int>,
    grant: String? = null,
    categories: List<Int> = emptyList(),
) {
    test("$name optional costs use only matching keyword rows in $rows") {
        val board =
            startWithBoard { game, human, _ ->
                val target = addCard(name, human, ZoneType.Hand)
                if (grant != null) {
                    val source = addCard(grant, human)
                    game.action.checkStaticAbilities()
                    if (grant == "Raiding Schemes") {
                        // Model the grant on the spell without moving it through the stack.
                        val ability = source.staticAbilities.first()
                        target.addChangedCardKeywords(listOf("Conspire"), null, false, game.nextTimestamp, ability)
                    }
                }
            }
        val cards = InMemoryCardRepository()
        val catalog = board.bridge.cardRepository
        val data = catalog.findByGrpId(catalog.findGrpIdByName(name)!!).shouldNotBeNull()
        cards.registerData(
            data.copy(abilityIds = rows.map { it to 0 }, abilityCategories = categories, abilityKinds = emptyList()),
            name,
        )
        for (id in listOf(1876, 2852, 10685, 2747)) cards.registerAbilityInfo(id, AbilityInfo(34, emptyList()))
        cards.registerAbilityLocalization(9001, AbilityLocalization("", keyword = "Buyback"))
        cards.registerAbilityLocalization(9003, AbilityLocalization("", keyword = "Kicker", declaration = "Kicker:G:W"))
        board.optionalRows(name, cards) shouldBe expected
    }
}

class DeferredCastCostPlanMaterializerTest :
    BoardTest({
        checkRows("Goblin Ruinblaster", listOf(9, 1876, 99199), listOf(1876))
        checkRows("Burst Lightning", listOf(94999, 2852), listOf(2852))
        checkRows("Burst Lightning", listOf(2852, 94999), listOf(2852))
        checkRows("Burst Lightning", listOf(9002, 94999), listOf(0))
        checkRows("Capsize", listOf(9001, 9002), listOf(9001))
        checkRows("Asinine Antics", listOf(184787, 9002), listOf(184787))
        checkRows("Molten Exhale", listOf(9002, 188814), listOf(188814))
        checkRows("Gleeful Sabotage", listOf(9002, 79), listOf(79))
        checkRows("Stronghold Arena", listOf(10685, 2747, 152803, 152804), listOf(10685, 2747))
        checkRows("Stronghold Arena", listOf(10685, 152803, 152804), listOf(10685, 0))
        checkRows("Stronghold Arena", listOf(9003, 152803, 152804), listOf(9003, 9003))
        checkRows("Draconic Roar", listOf(9002, 101961), listOf(101961), categories = listOf(4, 5))
        checkRows("Llanowar Elves", listOf(1005), listOf(0), grant = "Defiler of Vigor")
        checkRows("Shock", listOf(9002), listOf(0), grant = "Raiding Schemes")

        test("Forge catalog identifies the optional static separately from Draconic Roar's damage") {
            val board = startWithBoard { _, human, _ -> addCard("Draconic Roar", human, ZoneType.Hand) }
            val cards = ForgeCardRepository.open()
            val row = board.optionalRows("Draconic Roar", cards).single()
            cards.findAbilityLocalization(row).shouldNotBeNull().text shouldContain "reveal a Dragon"
            cards.findAbilityInfo(row).shouldNotBeNull().category shouldBe 5
        }

        test("alternate choices retain exact engine-thread ability handles behind opaque tokens") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Deadly Precision", human, ZoneType.Hand)
                    repeat(6) { addCard("Swamp", human) }
                    addCard("Grizzly Bears", human)
                }
            val candidates = PriorityActionCandidates.query(board.game, board.human)
            val card =
                board.human
                    .getZone(ZoneType.Hand)
                    .cards
                    .first { it.name == "Deadly Precision" }
            val castCandidates = candidates.forCard(card).casts
            val cardId = ForgeCardId(card.id)
            val iid = board.bridge.getOrAllocInstanceId(cardId).value
            val grpId = board.bridge.resolveGrpId(card, iid)
            val offer =
                GameActionBridge.ActionOffer(
                    Action
                        .newBuilder()
                        .setActionType(ActionType.Cast)
                        .setInstanceId(iid)
                        .setGrpId(grpId)
                        .build(),
                    PlayerAction.CastSpell(cardId, 0, ability = castCandidates.first()),
                    castCandidates = castCandidates,
                )
            var nextToken = 100L

            val result =
                DeferredCastCostPlanMaterializer
                    .materialize(board.bridge, offer) { nextToken++ }
                    .shouldNotBeNull()
            val choices =
                result.plan.alternate
                    .shouldNotBeNull()
                    .choices

            choices shouldHaveSize offer.castCandidates.size
            val native =
                CastingTimeOptionsBuilder
                    .buildChooseOrCostCastingTimeOptionsReq(
                        iid,
                        grpId,
                        1,
                        choices,
                        CostChoicePresentation.Native,
                    )
            val text =
                CastingTimeOptionsBuilder
                    .buildChooseOrCostCastingTimeOptionsReq(
                        iid,
                        grpId,
                        1,
                        choices,
                        CostChoicePresentation.ForgeText,
                    )
            val nativeOption = native.castingTimeOptionReqList.single()
            val textOption = text.castingTimeOptionReqList.single()
            assertSoftly {
                nativeOption.selectNReq.prompt.parametersList
                    .map { it.type } shouldBe
                    listOf(ParameterType.PromptId, ParameterType.PromptId)
                textOption.selectNReq.prompt.parametersList
                    .map { it.stringValue } shouldBe choices.map { it.description }
                nativeOption.toBuilder().setSelectNReq(nativeOption.selectNReq.toBuilder().clearPrompt()).build() shouldBe
                    textOption.toBuilder().setSelectNReq(textOption.selectNReq.toBuilder().clearPrompt()).build()
            }
            choices.forEachIndexed { index, choice ->
                val selected =
                    result.childSelections
                        .getValue(choice.runtimeToken)
                        .offer.command as PlayerAction.CastSpell
                selected.ability shouldBeSameInstanceAs offer.castCandidates[index]
            }
        }

        test("optional cost description freezes Forge formatting independently of its ability catalog") {
            val board =
                startWithBoard { _, human, ai ->
                    addCard("Shivan Fire", human, ZoneType.Hand)
                    repeat(5) { addCard("Mountain", human) }
                    addCard("Centaur Courser", ai)
                }
            val card = board.human.hand.card("Shivan Fire")
            val ability =
                PriorityActionCandidates
                    .query(board.game, board.human)
                    .forCard(card)
                    .casts
                    .first()
            val id = ForgeCardId(card.id)
            val iid = board.bridge.getOrAllocInstanceId(id).value
            val offer =
                GameActionBridge.ActionOffer(
                    Action
                        .newBuilder()
                        .setActionType(ActionType.Cast)
                        .setInstanceId(iid)
                        .build(),
                    PlayerAction.CastSpell(id, 0, ability = ability),
                )
            val entry =
                DeferredCastCostPlanMaterializer
                    .materialize(offer, InMemoryCardRepository()) { 1L }
                    .shouldNotBeNull()
                    .plan.optional
                    .shouldNotBeNull()
                    .entries
                    .single()
            val original = entry.description.shouldNotBeNull()
            ability.payCosts = Cost("99", false)
            assertSoftly {
                original shouldContain "Kicker"
                original shouldContain "4"
                entry.description shouldBe original
                entry.abilityGrpId shouldBe 0
                entry.effectComparison shouldBe CastEffectComparison(2, 4, 0)

                fun request(
                    presentation: CostChoicePresentation,
                    effect: CastEffectComparison?,
                ) = CastingTimeOptionsBuilder.buildOptionalCostCastingTimeOptionsReq(
                    iid,
                    listOf(entry.copy(effectComparison = effect)),
                    1,
                    emptyList(),
                    presentation,
                )
                val shown = request(CostChoicePresentation.ForgeText, entry.effectComparison).castingTimeOptionReqList
                shown.map { it.ctoId } shouldBe listOf(1, 0)
                shown.map { it.castingTimeOptionType } shouldBe listOf(CastingTimeOptionType.Kicker, CastingTimeOptionType.Done)
                shown[0].prompt.parametersList.map { it.parameterName to it.stringValue } shouldBe
                    listOf("Cost" to original, "CastEffectV1" to "$iid:4:0")
                shown[1]
                    .prompt.parametersList
                    .single()
                    .stringValue shouldBe "$iid:2:0"
                request(CostChoicePresentation.Native, entry.effectComparison) shouldBe request(CostChoicePresentation.Native, null)
            }
        }

        test("binary keyword titles freeze Forge cost formatting without ability metadata") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Coruscation Mage", human, ZoneType.Hand)
                    repeat(4) { addCard("Mountain", human) }
                }
            val card = board.human.hand.card("Coruscation Mage")
            val ability =
                PriorityActionCandidates
                    .query(board.game, board.human)
                    .forCard(card)
                    .casts
                    .first()
            val id = ForgeCardId(card.id)
            val iid = board.bridge.getOrAllocInstanceId(id).value
            val offer =
                GameActionBridge.ActionOffer(
                    Action
                        .newBuilder()
                        .setActionType(ActionType.Cast)
                        .setInstanceId(iid)
                        .build(),
                    PlayerAction.CastSpell(id, 0, ability = ability),
                )
            val optional =
                DeferredCastCostPlanMaterializer
                    .materialize(offer, InMemoryCardRepository()) { 1L }
                    .shouldNotBeNull()
                    .plan.optional
                    .shouldNotBeNull()
            val entry = optional.entries.single()
            card.removeIntrinsicKeyword(Keyword.OFFSPRING)
            assertSoftly {
                entry.keywordName shouldBe "Offspring"
                entry.description shouldBe "Offspring {2}"
                entry.abilityGrpId shouldBe 0
                val native =
                    CastingTimeOptionsBuilder
                        .buildOptionalCostCastingTimeOptionsReq(
                            iid,
                            optional.entries,
                            1,
                            optional.baseManaCost,
                        )
                val withoutText =
                    CastingTimeOptionsBuilder
                        .buildOptionalCostCastingTimeOptionsReq(
                            iid,
                            optional.entries.map {
                                it.copy(description = null)
                            },
                            1,
                            optional.baseManaCost,
                        )
                native.toByteArray().toList() shouldBe withoutText.toByteArray().toList()
            }
        }

        test("printed additional mana survives reductions and later ability changes") {
            val board =
                startWithBoard { _, human, ai ->
                    addCard("Lightning Axe", human, ZoneType.Hand)
                    addCard("Grizzly Bears", human, ZoneType.Hand)
                    addCard("Goblin Electromancer", human)
                    addCard("Grizzly Bears", ai)
                    repeat(6) { addCard("Mountain", human) }
                }
            val card = board.human.hand.card("Lightning Axe")
            val casts = PriorityActionCandidates.query(board.game, board.human).forCard(card).casts
            val iid = board.bridge.getOrAllocInstanceId(ForgeCardId(card.id)).value
            val grpId = board.bridge.resolveGrpId(card, iid)
            val offer =
                GameActionBridge.ActionOffer(
                    Action
                        .newBuilder()
                        .setActionType(ActionType.Cast)
                        .setInstanceId(iid)
                        .setGrpId(grpId)
                        .build(),
                    PlayerAction.CastSpell(ForgeCardId(card.id), 0, ability = casts.first()),
                    castCandidates = casts,
                )
            var token = 1L
            val result =
                DeferredCastCostPlanMaterializer
                    .materialize(board.bridge, offer) {
                        token++
                    }.shouldNotBeNull()
            val choices =
                result.plan.alternate
                    .shouldNotBeNull()
                    .choices
            val manaIndex = casts.indexOfFirst { it.payCosts.isOnlyManaCost }
            manaIndex shouldBe 1
            val ability = casts[manaIndex]
            val description = choices[manaIndex].description
            assertSoftly {
                description shouldContain "Additional cost: {5}"
                ability.payCosts.totalMana.cmc shouldBe 6
                ActionMapper.computeEffectiveCost(ability, board.human).shouldNotBeNull().cmc shouldBe 5
            }
            ability.description = "Changed after freezing"
            val text =
                CastingTimeOptionsBuilder
                    .buildChooseOrCostCastingTimeOptionsReq(
                        iid,
                        grpId,
                        1,
                        choices,
                        CostChoicePresentation.ForgeText,
                    )
            text.castingTimeOptionReqList
                .single()
                .selectNReq.prompt.parametersList[manaIndex]
                .stringValue shouldBe description
        }

        test("one-card native labels do not erase quantity restrictions or other costs") {
            val board =
                startWithBoard { _, human, _ ->
                    // Every cost tried below can be paid, so each stays an offered option.
                    addCard("Demand Answers", human, ZoneType.Hand)
                    addCard("Grizzly Bears", human, ZoneType.Hand)
                    addCard("Duress", human, ZoneType.Hand)
                    repeat(2) { addCard("Ornithopter", human) }
                    repeat(2) { addCard("Mountain", human) }
                }
            val card = board.human.hand.card("Demand Answers")
            val casts = PriorityActionCandidates.query(board.game, board.human).forCard(card).casts
            casts shouldHaveSize 2
            val cardId = ForgeCardId(card.id)
            val iid = board.bridge.getOrAllocInstanceId(cardId).value
            val offer =
                GameActionBridge.ActionOffer(
                    Action
                        .newBuilder()
                        .setActionType(ActionType.Cast)
                        .setInstanceId(iid)
                        .build(),
                    PlayerAction.CastSpell(cardId, 0, ability = casts.first()),
                    castCandidates = casts,
                )
            val cases =
                listOf(
                    "PayLife<3>" to AdditionalCostKind.PayLife(3),
                    "PayLife<4>" to AdditionalCostKind.PayLife(4),
                    "PayLife<X>" to AdditionalCostKind.Unsupported,
                    "PayLife<3> Discard<1/Card>" to AdditionalCostKind.Unsupported,
                    "Discard<2/Card>" to AdditionalCostKind.Unsupported,
                    "Discard<1/Card.Black>" to AdditionalCostKind.Unsupported,
                    "Sac<2/Artifact>" to AdditionalCostKind.Sacrifice,
                    "Sac<1/Artifact.YouCtrl>" to AdditionalCostKind.Sacrifice,
                    "Sac<1/Artifact> Discard<1/Card>" to AdditionalCostKind.Sacrifice,
                )
            var token = 1L
            for ((cost, expected) in cases) {
                casts.first().payCosts = Cost("1 R $cost", false)
                val result = DeferredCastCostPlanMaterializer.materialize(board.bridge, offer) { token++ }.shouldNotBeNull()
                result.plan.alternate
                    .shouldNotBeNull()
                    .choices
                    .first()
                    .kind shouldBe expected
                if (expected is AdditionalCostKind.PayLife) {
                    val choices =
                        result.plan.alternate
                            .shouldNotBeNull()
                            .choices
                    val native =
                        CastingTimeOptionsBuilder
                            .buildChooseOrCostCastingTimeOptionsReq(
                                iid,
                                0,
                                1,
                                choices,
                                CostChoicePresentation.Native,
                            ).castingTimeOptionReqList
                            .single()
                            .selectNReq.prompt
                    native.parametersCount shouldBe if (expected.amount == 3) 2 else 0
                    casts.first().payCosts = Cost("1 R PayLife<5>", false)
                    choices.first().kind shouldBe expected
                }
            }
        }

        test("alternate mana plan uses selected flashback cost while a free cast has no payment choices") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Lingering Souls", human, ZoneType.Graveyard)
                    addCard("K'rrik, Son of Yawgmoth", human)
                    addCard("Mountain", human)
                }
            val card =
                board.human
                    .getZone(ZoneType.Graveyard)
                    .cards
                    .first()
            val ability =
                PriorityActionCandidates
                    .query(board.game, board.human)
                    .forCard(card)
                    .casts
                    .first { it.alternativeCost == AlternativeCost.Flashback }
            ability.activatingPlayer = board.human
            board.game.action.checkStaticAbilities(false)
            board.human.hasKeyword("PayLifeInsteadOf:B") shouldBe true
            val id = ForgeCardId(card.id)
            val iid = board.bridge.getOrAllocInstanceId(id).value
            val offer =
                GameActionBridge.ActionOffer(
                    Action
                        .newBuilder()
                        .setActionType(ActionType.Cast)
                        .setInstanceId(iid)
                        .setAlternativeGrpId(1)
                        .build(),
                    PlayerAction.CastSpell(id, 0, ability = ability),
                )
            val result = DeferredCastCostPlanMaterializer.materialize(board.bridge, offer) { error("no child token") }.shouldNotBeNull()
            assertSoftly {
                result.plan.hybrid
                    .shouldNotBeNull()
                    .rows shouldBe listOf(listOf(ManaColor.Phyrexian_afc9, ManaColor.Black_afc9))
                ability.payCosts.totalMana.toString() shouldBe "{1}{B}"
                board.human.life shouldBe 20
                board.human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .count { it.isTapped } shouldBe 0
            }
            val free = ability.copyWithDefinedCost(Cost("0", false))
            DeferredCastCostPlanMaterializer
                .materialize(
                    board.bridge,
                    offer.copy(command = PlayerAction.CastSpell(id, 0, ability = free)),
                ) { error("no child token") }
                .shouldBeNull()
        }

        test("hybrid plan freezes nested values and preserves the exact offered ability") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Temur Tawnyback", human, ZoneType.Hand)
                    repeat(3) { addCard("Island", human) }
                    repeat(3) { addCard("Mountain", human) }
                    repeat(3) { addCard("Plains", human) }
                }
            val candidates = PriorityActionCandidates.query(board.game, board.human)
            val card =
                board.human
                    .getZone(ZoneType.Hand)
                    .cards
                    .first { it.name == "Temur Tawnyback" }
            val castCandidates = candidates.forCard(card).casts
            val cardId = ForgeCardId(card.id)
            val iid = board.bridge.getOrAllocInstanceId(cardId).value
            val grpId = board.bridge.resolveGrpId(card, iid)
            val offer =
                GameActionBridge.ActionOffer(
                    Action
                        .newBuilder()
                        .setActionType(ActionType.Cast)
                        .setInstanceId(iid)
                        .setGrpId(grpId)
                        .build(),
                    PlayerAction.CastSpell(cardId, 0, ability = castCandidates.first()),
                    castCandidates = castCandidates,
                )
            val command = offer.command as PlayerAction.CastSpell
            val result = DeferredCastCostPlanMaterializer.materialize(board.bridge, offer) { error("no child token") }.shouldNotBeNull()

            assertSoftly {
                command.ability shouldBeSameInstanceAs offer.castCandidates[command.abilityId!!]
                result.plan.hybrid
                    .shouldNotBeNull()
                    .shardKeys
                    .shouldNotBeEmpty()
                shouldThrow<UnsupportedOperationException> {
                    (result.plan.hybrid.shardKeys as MutableList<String>).add(ManaCostShard.BLACK.name)
                }
                shouldThrow<UnsupportedOperationException> {
                    (
                        result.plan.hybrid.rows
                            .first() as MutableList<ManaColor>
                    ).add(ManaColor.Blue_afc9)
                }
                shouldThrow<UnsupportedOperationException> {
                    (
                        result.plan.hybrid.manaCost
                            .first()
                            .colors as MutableList<ManaColor>
                    ).add(ManaColor.Blue_afc9)
                }
            }
        }

        test("mixed Phyrexian shards sharing a color keep their printed rows and exact payment order") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Grizzly Bears", human, ZoneType.Hand)
                    addCard("Forest", human)
                    addCard("Island", human)
                    addCard("Plains", human)
                }
            val card = board.human.hand.card("Grizzly Bears")
            val ability = card.spells.first().copyWithDefinedCost(Cost("GWP GP GUP GWP", false))
            ability.activatingPlayer = board.human
            val cardId = ForgeCardId(card.id)
            val offer =
                GameActionBridge.ActionOffer(
                    Action
                        .newBuilder()
                        .setActionType(ActionType.Cast)
                        .setInstanceId(board.bridge.getOrAllocInstanceId(cardId).value)
                        .build(),
                    PlayerAction.CastSpell(cardId, 0, ability = ability),
                )
            val plan =
                DeferredCastCostPlanMaterializer
                    .materialize(board.bridge, offer) { error("no child token") }
                    .shouldNotBeNull()
                    .plan.hybrid
                    .shouldNotBeNull()
            val green = ManaColor.Green_afc9
            val white = ManaColor.White_afc9
            val blue = ManaColor.Blue_afc9
            val life = ManaColor.Phyrexian_afc9
            val choices = listOf(white, life, blue, green)
            val answers = plan.answers(choices)
            val toPay = ManaCostBeingPaid(ability.payCosts.totalMana)
            val amount = HybridManaChoices.apply(toPay, answers, lifeForBlack = false)
            assertSoftly {
                plan.rows shouldBe
                    listOf(listOf(green, white, life), listOf(life, green), listOf(green, blue, life), listOf(green, white, life))
                answers.map { it.shardKey } shouldBe
                    listOf(ManaCostShard.GWP, ManaCostShard.GP, ManaCostShard.GUP, ManaCostShard.GWP).map { it.name }
                plan.pays(choices) shouldBe true
                toPay.toManaCost().toString() shouldBe "{W}{U}{G}"
                amount shouldBe HybridManaChoices.LifePayment(2, 1, explicit = true)
            }
        }

        test("optional plan preserves the exact offered ability") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Burst Lightning", human, ZoneType.Hand)
                    repeat(6) { addCard("Mountain", human) }
                }
            val candidates = PriorityActionCandidates.query(board.game, board.human)
            val card =
                board.human
                    .getZone(ZoneType.Hand)
                    .cards
                    .first { it.name == "Burst Lightning" }
            val castCandidates = candidates.forCard(card).casts
            val cardId = ForgeCardId(card.id)
            val iid = board.bridge.getOrAllocInstanceId(cardId).value
            val grpId = board.bridge.resolveGrpId(card, iid)
            val offer =
                GameActionBridge.ActionOffer(
                    Action
                        .newBuilder()
                        .setActionType(ActionType.Cast)
                        .setInstanceId(iid)
                        .setGrpId(grpId)
                        .build(),
                    PlayerAction.CastSpell(cardId, 0, ability = castCandidates.first()),
                    castCandidates = castCandidates,
                )
            val command = offer.command as PlayerAction.CastSpell
            val result = DeferredCastCostPlanMaterializer.materialize(board.bridge, offer) { error("no child token") }.shouldNotBeNull()

            command.ability shouldBeSameInstanceAs castCandidates.first()
            result.plan.optional
                .shouldNotBeNull()
                .entries
                .shouldNotBeEmpty()
        }

        test("non-cast offer has no deferred cost plan or runtime handles") {
            val pass = Action.newBuilder().setActionType(ActionType.Pass).build()
            val offer = GameActionBridge.ActionOffer(pass, PlayerAction.PassPriority)

            DeferredCastCostPlanMaterializer.materialize(offer, InMemoryCardRepository()) { error("no token") } shouldBe null
        }
    })
