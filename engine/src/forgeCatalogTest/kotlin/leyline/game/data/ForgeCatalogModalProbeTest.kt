package leyline.game.data

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import leyline.ForgeCatalogTag
import leyline.IntegrationTag
import leyline.bridge.bootstrap.GameBootstrap
import leyline.testkit.battlefield
import leyline.testkit.exile
import leyline.testkit.graveyard
import leyline.testkit.library
import leyline.tooling.headless.HeadlessResponseMode
import leyline.tooling.headless.TestCardRegistry
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.IdType
import wotc.mtgo.gre.external.messaging.Messages.ModalReq
import wotc.mtgo.gre.external.messaging.Messages.SelectNReq
import wotc.mtgo.gre.external.messaging.Messages.SelectionListType
import java.nio.file.Files

class ForgeCatalogModalProbeTest :
    FunSpec({
        tags(IntegrationTag, ForgeCatalogTag)
        timeout = 600_000L
        beforeSpec { GameBootstrap.initializeCardDatabase(quiet = true) }
        afterEach { TestCardRegistry.repo.registeredCount shouldBe 0 }

        test("subability modal choices retain ordered identities and canonical deck lookup") {
            val repo = ForgeCardRepository.open()
            val name = "Dance with Calamity"
            val cardId = requireNotNull(repo.findDeckGrpIdByName(name))
            val options = requireNotNull(repo.lookupModalOptions(cardId))
            assertSoftly {
                options.parentGrpId shouldBe requireNotNull(repo.findByGrpId(cardId)).abilityIds.single().first
                options.childGrpIds.distinct().size shouldBe 2
                options.childGrpIds.map { repo.findAbilityLocalization(it)?.text } shouldBe
                    listOf(
                        "As many times as you choose, you may exile the top card of your library.",
                        "If the total mana value of the cards exiled this way is 13 or less, " +
                            "you may cast any number of spells from among those cards without paying their mana costs.",
                    )
                val cold = ForgeCardRepository.open()
                cold.findDeckGrpIdByName(name) shouldBe cardId
                cold.lookupModalOptions(cardId) shouldBe options
                val index = Files.createTempFile("subability-modal-index-", ".json")
                val archiveHash = "a".repeat(64)
                ForgeCardRepository.writeCatalogIndex(index, archiveHash)
                val indexed = ForgeCardRepository.open(index, archiveHash)
                indexed.findDeckGrpIdByName(name) shouldBe cardId
                indexed.lookupModalOptions(cardId) shouldBe options
                indexed.catalogVersion shouldBe repo.catalogVersion
                repo.catalogIdentityIds
                    .filterKeys { it.startsWith("$name:face:0:mode:") }
                    .values
                    .toSet() shouldBe options.childGrpIds.toSet()
            }
        }

        test("saga chapter charms ask their mode and resolve on each chapter") {
            forgeCatalogProbe(
                "saga-chapter-charm",
                "humanhand=Life of Toshiro Umezawa\n" +
                    "humanbattlefield=Swamp;Swamp;Grizzly Bears",
                responseMode = HeadlessResponseMode.PolicyVisible,
            ) { repo ->
                val sagaId = requireNotNull(repo.findDeckGrpIdByName("Life of Toshiro Umezawa"))
                val options = requireNotNull(repo.lookupModalOptions(sagaId))
                options.childGrpIds.map { repo.findAbilityLocalization(it)?.text } shouldBe
                    listOf(
                        "Target creature gets +2/+2 until end of turn.",
                        "Target creature gets -1/-1 until end of turn.",
                        "You gain 2 life.",
                    )

                fun chooseGainLife(
                    before: Int,
                    expectedLife: Int,
                ) {
                    passUntil(maxPasses = 40) { messagesSince(before).any { it.hasCastingTimeOptionsReq() } }.shouldBeTrue()
                    val modal =
                        messagesSince(before)
                            .last { it.hasCastingTimeOptionsReq() }
                            .castingTimeOptionsReq
                            .getCastingTimeOptionReq(0)
                            .modalReq
                    modal.modalOptionsList.map { it.grpId } shouldBe options.childGrpIds
                    respondModalChoice(listOf(modal.getModalOptions(2).grpId))
                    passUntil(maxPasses = 10) { human.life == expectedLife && game().stack.isEmpty }.shouldBeTrue()
                }

                val beforeCast = messageSnapshot()
                castSpellByName("Life of Toshiro Umezawa").shouldBeTrue()
                chooseGainLife(beforeCast, 22)
                chooseGainLife(messageSnapshot(), 24)
                val saga = human.battlefield.card("Life of Toshiro Umezawa")
                assertSoftly {
                    saga.getCounters(forge.game.card.CounterEnumType.LORE) shouldBe 2
                    game().isGameOver shouldBe false
                    passUntil(maxPasses = 5) { allMessages.last().hasActionsAvailableReq() }.shouldBeTrue()
                }
            }
        }

        test("modal activated ability on the stack carries its rules text through mode and target choice") {
            forgeCatalogProbe(
                "modal-activated-text",
                "humanbattlefield=Goblin Cratermaker;Mountain;Mountain\naibattlefield=Grizzly Bears",
            ) { repo ->
                // The ability object keeps its grpId through mode and target choice, so its text is the ability's rules text.
                fun stackAbilityTexts(since: Int) =
                    gameStateMessagesSince(since)
                        .flatMap { it.gameObjectsList }
                        .filter { it.type == GameObjectType.Ability }
                        .map { repo.findAbilityLocalization(it.grpId)?.text }
                        .distinct()
                val rulesText =
                    "Choose one \u2014\n" +
                        "\u2022 CARDNAME deals 2 damage to target creature.\n" +
                        "\u2022 Destroy target colorless nonland permanent."
                check(activateAbility("Goblin Cratermaker"))
                check(passUntil(5) { allMessages.last().hasCastingTimeOptionsReq() })
                val modeRequest = stackAbilityTexts(0)
                val modal =
                    allMessages
                        .last()
                        .castingTimeOptionsReq
                        .getCastingTimeOptionReq(0)
                        .modalReq
                val afterMode = messageSnapshot()
                respondModalChoice(listOf(modal.getModalOptions(0).grpId))
                check(passUntil(5) { allMessages.last().hasSelectTargetsReq() })
                val targetRequest = stackAbilityTexts(afterMode)
                val bears = ai.battlefield.card("Grizzly Bears")
                val afterTarget = messageSnapshot()
                selectTargets(listOf(ai.battlefield.iid("Grizzly Bears")))
                check(passUntil(10) { ai.graveyard.cards.contains(bears) })
                assertSoftly {
                    modeRequest shouldBe listOf(rulesText)
                    targetRequest shouldBe listOf(rulesText)
                    stackAbilityTexts(afterTarget) shouldBe listOf(rulesText)
                }
            }
        }

        test("modal abilities and spells read as their choose clause and modes") {
            val repo = ForgeCardRepository.open()

            fun texts(name: String) =
                requireNotNull(repo.findByGrpId(requireNotNull(repo.findDeckGrpIdByName(name)) { name }))
                    .abilityIds
                    .mapNotNull { repo.findAbilityLocalization(it.first)?.text }
            assertSoftly {
                texts("Lobelia, Defender of Bag End") shouldContain
                    "Choose one \u2014\n" +
                    "\u2022 Until end of turn, you may play a card exiled with NICKNAME without paying its mana cost.\n" +
                    "\u2022 Each opponent loses 2 life and you gain 2 life."
                texts("Cryptic Command").single() shouldBe
                    "Choose two \u2014\n\u2022 Counter target spell.\n\u2022 Return target permanent to its owner's hand.\n" +
                    "\u2022 Tap all creatures your opponents control.\n\u2022 Draw a card."
                texts("Return the Favor").last() shouldBe
                    "+ {1} \u2014 Copy target instant spell, sorcery spell, activated ability, or triggered ability. " +
                    "You may choose new targets for the copy.\n" +
                    "+ {1} \u2014 Change the target of target spell or ability with a single target."
                texts("Season of Gathering").single() shouldBe
                    "Choose up to five {P} worth of modes. You may choose the same mode more than once.\n" +
                    "{P} \u2014 Put a +1/+1 counter on a creature you control. It gains vigilance and trample until end of turn.\n" +
                    "{P}{P} \u2014 Choose artifact or enchantment. Destroy all permanents of the chosen type.\n" +
                    "{P}{P}{P} \u2014 Draw cards equal to the greatest power among creatures you control."
                texts("Ice Magic").last() shouldBe
                    "\u2022 Blizzard \u2014 {0} \u2014 Return target creature to its owner's hand.\n" +
                    "\u2022 Blizzara \u2014 {2} \u2014 Target creature's owner puts it on the top or bottom of their library.\n" +
                    "\u2022 Blizzaga \u2014 {5}{U} \u2014 Target creature's owner shuffles it into their library."
                mapOf(
                    "Kargan Intimidator" to "Choose one that hasn't been chosen this turn \u2014",
                    "Fatal Lore" to "An opponent chooses one \u2014",
                    "Aetheric Amplifier" to "Choose one. Activate only as a sorcery.",
                    "Rain of Thorns" to "Choose one or more \u2014",
                    "Reviving Melody" to "Choose one or both \u2014",
                ).forEach { (name, clause) ->
                    texts(name).filter { it.startsWith("Choose") || it.startsWith("An opponent") }.map { it.lines().first() } shouldBe
                        listOf(clause)
                }
            }
        }

        test("no modal ability falls back to its script line") {
            val repo = ForgeCardRepository.open()
            val charmRows =
                repo.catalogIdentityIds.filterKeys { key ->
                    !key.startsWith("token") && ":ability:" in key && Regex("""(AB|SP)\$ Charm\b""").containsMatchIn(key)
                }
            charmRows.size shouldBeGreaterThan 500
            val scripts =
                charmRows.mapNotNull { (key, id) ->
                    val name = key.substringBefore(":face:")
                    requireNotNull(repo.findGrpIdByName(name)) { key }
                    requireNotNull(repo.findAbilityLocalization(id)) { key }.text.takeIf { "$ Charm" in it }?.let { name to it }
                }
            scripts shouldBe emptyList()
        }

        test("choices inside repetition bodies and sub-ability chains register their options") {
            val repo = ForgeCardRepository.open()
            mapOf(
                "Torment of Hailfire" to 2,
                "Remorseless Punishment" to 2,
                "Rottenmouth Viper" to 2,
                "Forbidden Ritual" to 2,
                "Aetherspouts" to 2,
            ).forEach { (name, count) ->
                val cardId = requireNotNull(repo.findDeckGrpIdByName(name)) { name }
                repo.lookupModalOptions(cardId)?.childGrpIds?.size shouldBe count
            }
        }

        test("repeated generic choice asks the opponent each repetition and the spell resolves") {
            forgeCatalogProbe(
                "repeat-generic-choice",
                "ActivePlayer=AI\n" +
                    "aihand=Torment of Hailfire\n" +
                    "aibattlefield=Swamp;Swamp;Swamp;Swamp\n" +
                    "humanhand=Forest;Forest\n" +
                    "humanbattlefield=Grizzly Bears",
                responseMode = HeadlessResponseMode.PolicyVisible,
            ) { repo ->
                val cardId = requireNotNull(repo.findDeckGrpIdByName("Torment of Hailfire"))
                val options = requireNotNull(repo.lookupModalOptions(cardId))
                options.childGrpIds.map { repo.findAbilityLocalization(it)?.text } shouldBe
                    listOf(
                        "You lose 3 life unless you sacrifice a nonland permanent.",
                        "You lose 3 life unless you discard a card.",
                    )

                fun resolved() = game().stack.isEmpty && ai.graveyard.cards.any { it.name == "Torment of Hailfire" }
                val modals = mutableListOf<ModalReq>()
                repeat(12) {
                    if (resolved()) return@repeat
                    passUntil(maxPasses = 40) { bridge.hasPendingNonActionInteraction() || resolved() }
                    if (!bridge.hasPendingNonActionInteraction()) return@repeat
                    val prompt = allMessages.last()
                    when {
                        prompt.hasCastingTimeOptionsReq() -> {
                            val modal = prompt.castingTimeOptionsReq.getCastingTimeOptionReq(0).modalReq
                            modals += modal
                            respondModalChoice(listOf(modal.getModalOptions(1).grpId))
                        }
                        // Pay the discard on the first repetition, decline it on the second.
                        prompt.hasSelectNReq() -> respondToSelectN(prompt.selectNReq.idsList.take(if (modals.size == 1) 1 else 0))
                        else -> error("Unexpected prompt ${prompt.type}")
                    }
                }
                assertSoftly {
                    resolved().shouldBeTrue()
                    modals.size shouldBe 2
                    modals.forEach { modal -> modal.modalOptionsList.map { it.grpId } shouldBe options.childGrpIds }
                    human.life shouldBe 17
                    human.graveyard.cards.map { it.name } shouldBe listOf("Forest")
                    game().isGameOver shouldBe false
                }
            }
        }

        // The second client data lists three modes of an unrelated modal ability on the same card.
        for ((clientModes, unrelatedModes) in listOf("no client modes" to null, "an unrelated modal ability" to listOf(-1, -2, -3))) {
            test("repeated generic choice with $clientModes asks each repetition as a named label choice") {
                forgeCatalogProbe(
                    "repeat-generic-choice-named-labels-${unrelatedModes?.size ?: 0}",
                    "ActivePlayer=AI\n" +
                        "aihand=Torment of Hailfire\n" +
                        "aibattlefield=Swamp;Swamp;Swamp;Swamp\n" +
                        "humanhand=Forest;Forest\n" +
                        "humanbattlefield=Grizzly Bears",
                    responseMode = HeadlessResponseMode.PolicyVisible,
                    serve = { repo ->
                        object : CardRepository by repo {
                            override fun lookupModalOptions(cardGrpId: Int): ModalAbilityInfo? =
                                unrelatedModes?.let { ModalAbilityInfo(parentGrpId = -10, childGrpIds = it) }
                        }
                    },
                ) {
                    fun resolved() = game().stack.isEmpty && ai.graveyard.cards.any { it.name == "Torment of Hailfire" }
                    val choices = mutableListOf<SelectNReq>()
                    repeat(12) {
                        if (resolved()) return@repeat
                        passUntil(maxPasses = 40) { bridge.hasPendingNonActionInteraction() || resolved() }
                        if (!bridge.hasPendingNonActionInteraction()) return@repeat
                        val prompt = allMessages.last()
                        check(prompt.hasSelectNReq()) { "Unexpected prompt ${prompt.type}" }
                        val selectN = prompt.selectNReq
                        if (selectN.idType == IdType.PromptParameterIndex) {
                            choices += selectN
                            // The second label is the discard mode.
                            respondToSelectN(listOf(selectN.getIds(1)))
                        } else {
                            // Pay the discard on the first repetition, decline it on the second.
                            respondToSelectN(selectN.idsList.take(if (choices.size == 1) 1 else 0))
                        }
                    }
                    assertSoftly {
                        resolved().shouldBeTrue()
                        allMessages.none { it.hasCastingTimeOptionsReq() } shouldBe true
                        choices.size shouldBe 2
                        choices.forEach { choice ->
                            choice.listType shouldBe SelectionListType.Dynamic
                            choice.idsList shouldBe listOf(1, 2)
                            choice.prompt.parametersList.map { it.stringValue } shouldBe
                                listOf(
                                    "You lose 3 life unless you sacrifice a nonland permanent.",
                                    "You lose 3 life unless you discard a card.",
                                )
                        }
                        human.life shouldBe 17
                        human.graveyard.cards.map { it.name } shouldBe listOf("Forest")
                        game().isGameOver shouldBe false
                    }
                }
            }
        }

        for ((exileCount, castExiled) in listOf(1 to true, 1 to false, 2 to false)) {
            test("subability generic choice exiles $exileCount cards and ${if (castExiled) "casts one" else "declines casting"}") {
                forgeCatalogProbe(
                    "subability-modal-choice-$exileCount-$castExiled",
                    "humanhand=Dance with Calamity;Ornithopter\n" +
                        "humanlibrary=Ornithopter;Ornithopter;Ornithopter;Ornithopter;Ornithopter\n" +
                        "humanbattlefield=Mountain;Mountain;Mountain;Mountain;Mountain;Mountain;Mountain;Mountain",
                    responseMode = HeadlessResponseMode.PolicyVisible,
                ) { repo ->
                    val cardId = requireNotNull(repo.findDeckGrpIdByName("Dance with Calamity"))
                    val cto = castSpellUntilCastingTimeOptionsReq("Dance with Calamity").getCastingTimeOptionReq(0)
                    val modal = cto.modalReq
                    val options = requireNotNull(repo.lookupModalOptions(cardId))
                    assertSoftly {
                        modal.minSel shouldBe 1
                        modal.maxSel shouldBe 1
                        modal.modalOptionsList.map { it.grpId } shouldBe options.childGrpIds
                    }
                    val before = messageSnapshot()
                    respondModalChoice(listOf(modal.getModalOptions(0).grpId))
                    human.exile.cards.size shouldBe 1
                    human.library.cards.size shouldBe 4
                    val firstRepeat = allMessages.last { it.hasOptionalActionMessage() }
                    firstRepeat.optionalActionMessage.sourceId shouldBe cto.affectedId
                    if (exileCount == 2) {
                        respondToOptionalAction(accept = true)
                        val nextRepeat = allMessages.last { it.hasOptionalActionMessage() }
                        nextRepeat.msgId shouldBeGreaterThan firstRepeat.msgId
                        nextRepeat.optionalActionMessage.sourceId shouldBe firstRepeat.optionalActionMessage.sourceId
                    }
                    human.exile.cards.size shouldBe exileCount
                    human.library.cards.size shouldBe 5 - exileCount
                    respondToOptionalAction(accept = false)
                    if (exileCount == 2) {
                        allMessages.last { it.hasSelectNReq() }.selectNReq.minSel shouldBe 0
                        respondToSelectN(emptyList())
                    } else {
                        // One exiled card is offered as a free cast and a pass (#1503).
                        val play = allMessages.last { it.hasActionsAvailableReq() }
                        val actions = play.actionsAvailableReq.actionsList
                        assertSoftly {
                            play.msgId shouldBeGreaterThan firstRepeat.msgId
                            actions.map { it.actionType } shouldBe listOf(ActionType.Cast, ActionType.Pass)
                            actions.first().instanceId shouldBe human.exile.iid("Ornithopter")
                        }
                        submitAction(actions.first { it.actionType == if (castExiled) ActionType.Cast else ActionType.Pass })
                    }
                    passUntilResolved(maxPasses = 8)
                    assertSoftly {
                        human.graveyard.card("Dance with Calamity").name shouldBe "Dance with Calamity"
                        human.battlefield.cards.count { it.name == "Ornithopter" } shouldBe if (castExiled) 1 else 0
                        human.exile.cards.size shouldBe exileCount - if (castExiled) 1 else 0
                        game().stackZone.size() shouldBe 0
                        game().isGameOver shouldBe false
                        messagesSince(before).any { it.hasActionsAvailableReq() }.shouldBeTrue()
                    }
                }
            }
        }
    })
