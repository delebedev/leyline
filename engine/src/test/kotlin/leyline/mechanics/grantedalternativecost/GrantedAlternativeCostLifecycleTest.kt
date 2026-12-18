package leyline.mechanics.grantedalternativecost

import forge.game.card.CardLists
import forge.game.card.CardPredicates
import forge.game.card.CounterEnumType
import forge.game.phase.PhaseType
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.inspectors.forAll
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.bridge.getAllCastableAbilities
import leyline.config.CostChoicePresentation
import leyline.copilot.chooseCastVariant
import leyline.copilot.choosePromptCastOfferForAbility
import leyline.game.generator.PuzzleSource
import leyline.game.mapping.GrantedAlternativeCosts
import leyline.testkit.SessionTest
import leyline.testkit.annotationsOfType
import leyline.testkit.beInGraveyardOf
import leyline.testkit.beOnBattlefieldOf
import leyline.testkit.detailInt
import leyline.testkit.detailString
import leyline.testkit.gameStateMessages
import leyline.testkit.persistentAnnotationsOfType
import leyline.tooling.headless.MatchFlowHarness
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

/**
 * Casting through Dream Halls discards a card that shares a color with the
 * spell and records Dream Halls' static row as the casting-time cost.
 */
class GrantedAlternativeCostLifecycleTest :
    SessionTest({
        val puzzle =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20

            humanbattlefield=Dream Halls
            humanhand=Wind Drake;Raging Goblin;Opt;Shock
            humanlibrary=Island;Island;Island
            ailibrary=Forest;Forest;Forest
            """.trimIndent()

        fun MatchFlowHarness.castOffer(card: String): Action {
            val iid = human.hand.iid(card)
            return allMessages
                .last { it.hasActionsAvailableReq() }
                .actionsAvailableReq.actionsList
                .single { it.actionType == ActionType.Cast && it.instanceId == iid }
        }

        fun MatchFlowHarness.castDiscarding(
            card: String,
            discard: String,
        ): Pair<Action, Int> {
            val offer = castOffer(card)
            val spell = human.hand.card(card)
            val ability = getAllCastableAbilities(spell, human).single { GrantedAlternativeCosts.grantingStatic(it, human) != null }
            val match = choosePromptCastOfferForAbility(listOf(offer), ability, human, bridge.cardRepository, offer.instanceId, offer.grpId)
            match shouldBe offer
            val castStart = messageSnapshot()
            submitAction(offer)
            val discardIid = human.hand.iid(discard)
            allMessages.last().selectNReq.idsList shouldContain discardIid
            respondToSelectN(listOf(discardIid))
            passUntilResolved(maxPasses = 20)
            val castingTimeOption =
                messagesSince(castStart)
                    .filter { it.hasGameStateMessage() }
                    .flatMap { it.gameStateMessage.persistentAnnotationsList }
                    .single { it.typeList.contains(AnnotationType.CastingTimeOption) }
            return offer to castingTimeOption.detailInt("alternateCostGrpId")
        }

        session("each spell cast through Dream Halls discards a card sharing its color and records its row", puzzle = puzzle) {
            val (drakeOffer, drakeCost) = castDiscarding("Wind Drake", "Opt")
            val (goblinOffer, goblinCost) = castDiscarding("Raging Goblin", "Shock")
            assertSoftly {
                human.getZone(ZoneType.Battlefield).cards.map { it.name } shouldContainExactlyInAnyOrder
                    listOf("Dream Halls", "Wind Drake", "Raging Goblin")
                human.getZone(ZoneType.Graveyard).cards.map { it.name } shouldContainExactlyInAnyOrder listOf("Opt", "Shock")
                drakeCost shouldBe drakeOffer.alternativeGrpId
                goblinCost shouldBe goblinOffer.alternativeGrpId
            }
        }

        val commanderPuzzle =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=40
            AILife=40

            humanbattlefield=Dream Halls;Island;Island;Island
            humanhand=Opt
            humancommand=Wind Drake|IsCommander
            humanlibrary=Island;Island;Island
            ailibrary=Forest;Forest;Forest
            """.trimIndent()

        session("a commander cast through Dream Halls discards a card and leaves the lands untapped", puzzle = commanderPuzzle) {
            val drakeIid = instanceIdOf("Wind Drake", zone = ZoneType.Command)
            val offer =
                allMessages
                    .last { it.hasActionsAvailableReq() }
                    .actionsAvailableReq.actionsList
                    .single { it.actionType == ActionType.Cast && it.instanceId == drakeIid && it.alternativeGrpId != 0 }
            val castStart = messageSnapshot()
            submitAction(offer)
            val optIid = human.hand.iid("Opt")
            allMessages.last().selectNReq.idsList shouldContain optIid
            respondToSelectN(listOf(optIid))
            passUntilResolved(maxPasses = 20)
            val castingTimeOption =
                messagesSince(castStart)
                    .filter { it.hasGameStateMessage() }
                    .flatMap { it.gameStateMessage.persistentAnnotationsList }
                    .single { it.typeList.contains(AnnotationType.CastingTimeOption) }
            assertSoftly {
                "Wind Drake" should beOnBattlefieldOf(human)
                "Opt" should beInGraveyardOf(human)
                "Island" should beOnBattlefieldOf(human, count = 3)
                CardLists.filter(human.getCardsIn(ZoneType.Battlefield), CardPredicates.nameEquals("Island")).forAll {
                    it.isTapped shouldBe
                        false
                }
                castingTimeOption.detailInt("alternateCostGrpId") shouldBe offer.alternativeGrpId
            }
        }

        val roomPuzzle = PuzzleSource.definitionFromResource("data/puzzles/access-maze-life-cast.pzl").content

        fun MatchFlowHarness.activeCasts(card: String): List<Action> {
            val iid = human.hand.iid(card)
            return allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq.actionsList.filter {
                it.instanceId == iid && it.actionType == ActionType.Cast
            }
        }

        fun MatchFlowHarness.sourceRow(card: String): Int {
            val repo = bridge.cardRepository
            val face = checkNotNull(repo.findGrpIdByNameAnyFace(card))
            return checkNotNull(repo.findByGrpId(face)).abilityIds.map { it.first }.single { id ->
                repo.findAbilityLocalization(id)?.text?.contains("paying life equal to its mana value") == true
            }
        }

        session("Access Maze offers one life cast each turn without mana", puzzle = roomPuzzle, fullControl = true) {
            val grantedRow = sourceRow("Access Maze")
            val bears = activeCasts("Grizzly Bears").single()
            bears.alternativeGrpId shouldBe grantedRow
            bears.manaCostCount shouldBe 0
            val beforeCast = messageSnapshot()
            submitAction(bears)
            passUntilResolved()
            val messages = messagesSince(beforeCast)
            val cast =
                messages.annotationsOfType(AnnotationType.UserActionTaken).single {
                    it.detailInt("actionType") == ActionType.Cast.number
                }
            val marker = messages.persistentAnnotationsOfType(AnnotationType.CastingTimeOption).single()
            assertSoftly {
                cast.detailInt("alternativeGrpId") shouldBe grantedRow
                marker.detailInt("alternateCostGrpId") shouldBe grantedRow
                "Grizzly Bears" should beOnBattlefieldOf(human)
                human.life shouldBe 18
                activeCasts("Rumbling Baloth").shouldBeEmpty()
            }
            val reachedOpponentMain =
                passUntil(maxPasses = 40) {
                    game().phaseHandler.playerTurn == ai && game().phaseHandler.phase == PhaseType.MAIN1
                }
            assertSoftly {
                reachedOpponentMain.shouldBeTrue()
                activeCasts("Rumbling Baloth").shouldBeEmpty()
            }
            passUntil(maxPasses = 40) {
                game().phaseHandler.playerTurn == human && game().phaseHandler.phase == PhaseType.MAIN1
            }.shouldBeTrue()
            val baloth = activeCasts("Rumbling Baloth").single()
            baloth.alternativeGrpId shouldBe grantedRow
            submitAction(baloth)
            passUntilResolved()
            assertSoftly {
                "Rumbling Baloth" should beOnBattlefieldOf(human)
                human.life shouldBe 14
            }
        }

        val nissaPuzzle = PuzzleSource.definitionFromResource("data/puzzles/nissa-energy-cast.pzl").content

        fun MatchFlowHarness.nissaRow(): Int {
            val repo = bridge.cardRepository
            val face = checkNotNull(repo.findGrpIdByNameAnyFace("Nissa, Worldsoul Speaker"))
            return checkNotNull(repo.findByGrpId(face)).abilityIds.map { it.first }.single { id ->
                repo.findAbilityLocalization(id)?.text?.contains("rather than pay the mana cost for permanent spells") == true
            }
        }

        session(
            "Nissa offers a permanent spell for eight energy beside its mana cost, and that cast pays the energy",
            puzzle = nissaPuzzle,
        ) {
            val grantedRow = nissaRow()
            val casts = activeCasts("Grizzly Bears")
            casts.map { it.alternativeGrpId } shouldContainExactlyInAnyOrder listOf(0, grantedRow)
            val energyCast = casts.single { it.alternativeGrpId == grantedRow }
            energyCast.manaCostCount shouldBe 0
            val beforeCast = messageSnapshot()
            submitAction(energyCast)
            passUntilResolved()
            val cast =
                messagesSince(beforeCast).annotationsOfType(AnnotationType.UserActionTaken).single {
                    it.detailInt("actionType") == ActionType.Cast.number
                }
            assertSoftly {
                cast.detailInt("alternativeGrpId") shouldBe grantedRow
                "Grizzly Bears" should beOnBattlefieldOf(human)
                human.getCounters(CounterEnumType.ENERGY) shouldBe 0
                human.getCardsIn(ZoneType.Battlefield).filter { it.isLand }.forAll { it.isTapped shouldBe false }
            }
        }

        session("with seven energy Nissa's energy cast is not offered", puzzle = nissaPuzzle.replace("ENERGY=8", "ENERGY=7")) {
            activeCasts("Grizzly Bears").map { it.alternativeGrpId } shouldBe listOf(0)
        }

        // protocol: CastingTimeOption.spell-envelope, CastingTimeOption.alternative-matches-action
        session(
            "Access Maze records a targeted spell's life cost in the frame that moves it onto the stack",
            puzzle = roomPuzzle.replace("Grizzly Bears;Rumbling Baloth", "Lightning Bolt"),
            fullControl = true,
        ) {
            val offer = activeCasts("Lightning Bolt").single()
            val grantedRow = sourceRow("Access Maze")
            val castStart = messageSnapshot()
            submitAction(offer)
            val messages = messagesSince(castStart)
            val targetPrompt = messages.single { it.hasSelectTargetsReq() }
            val frame = messages.takeWhile { it != targetPrompt }.gameStateMessages().single { it.gameStateId == targetPrompt.gameStateId }
            val stackId = targetPrompt.selectTargetsReq.sourceId
            val rename = frame.annotationsList.single { AnnotationType.ObjectIdChanged in it.typeList }
            val transfer = frame.annotationsList.single { AnnotationType.ZoneTransfer_af5a in it.typeList }
            val markers = frame.persistentAnnotationsList.filter { AnnotationType.CastingTimeOption in it.typeList }
            markers shouldHaveSize 1
            val marker = markers.single()
            assertSoftly {
                offer.alternativeGrpId shouldBe grantedRow
                rename.detailInt("orig_id") shouldBe offer.instanceId
                rename.detailInt("new_id") shouldBe stackId
                transfer.detailString("category") shouldBe "CastSpell"
                transfer.affectedIdsList shouldBe listOf(stackId)
                marker.affectorId shouldBe stackId
                marker.affectedIdsList shouldBe listOf(stackId)
                marker.detailInt("alternateCostGrpId") shouldBe grantedRow
                marker.detailInt("castAbilityGrpId") shouldBe grantedRow
            }

            selectTargets(listOf(OPPONENT_SEAT))
            passUntilResolved()
            val settled = messagesSince(castStart)
            val cast =
                settled.annotationsOfType(AnnotationType.UserActionTaken).single {
                    it.detailInt("actionType") == ActionType.Cast.number
                }
            assertSoftly {
                settled.persistentAnnotationsOfType(AnnotationType.CastingTimeOption) shouldBe listOf(marker)
                cast.detailInt("alternativeGrpId") shouldBe grantedRow
                human.life shouldBe 19
                ai.life shouldBe 17
            }
        }

        val roomWithManaPuzzle =
            roomPuzzle
                .replace("Grizzly Bears;Rumbling Baloth", "Lightning Bolt;Shock")
                .replace("UnlockedRoom:RightSplit", "UnlockedRoom:RightSplit;Mountain")

        for (payLifeFirst in listOf(true, false)) {
            val firstPrice = if (payLifeFirst) "life" else "mana"
            session(
                "Access Maze preserves the other price after casting Lightning Bolt for $firstPrice",
                puzzle = roomWithManaPuzzle,
                fullControl = true,
            ) {
                val grantedRow = sourceRow("Access Maze")
                val bolt = human.hand.card("Lightning Bolt").id
                val shock = human.hand.card("Shock").id
                val mountain = human.battlefield.card("Mountain")
                val firstOffers = activeCasts("Lightning Bolt")
                val printedOffer = firstOffers.single { it.alternativeGrpId == 0 }
                val lifeOffer = firstOffers.single { it.alternativeGrpId == grantedRow }
                assertSoftly {
                    firstOffers shouldHaveSize 2
                    lifeOffer.instanceId shouldBe printedOffer.instanceId
                    lifeOffer.manaCostList.shouldBeEmpty()
                    printedOffer.manaCostList.sumOf { it.count } shouldBe 1
                }

                submitAction(if (payLifeFirst) lifeOffer else printedOffer)
                selectTargets(listOf(OPPONENT_SEAT))
                passUntilResolved()
                assertSoftly {
                    human.graveyard.card("Lightning Bolt").id shouldBe bolt
                    human.hand.card("Shock").id shouldBe shock
                    ai.life shouldBe 17
                    human.life shouldBe if (payLifeFirst) 19 else 20
                    mountain.isTapped shouldBe !payLifeFirst
                }

                val followUp = activeCasts("Shock").single()
                followUp.alternativeGrpId shouldBe if (payLifeFirst) 0 else grantedRow
                submitAction(followUp)
                selectTargets(listOf(OPPONENT_SEAT))
                passUntilResolved()
                assertSoftly {
                    human.graveyard.card("Shock").id shouldBe shock
                    ai.life shouldBe 15
                    human.life shouldBe 19
                    mountain.isTapped shouldBe true
                }
            }
        }

        // protocol: CastAdventure.parent-instance, CastAdventure.face-cost, CastAdventure.minimal-fields
        session(
            "Access Maze leaves the printed instant Adventure castable on both players' turns",
            puzzle =
                roomPuzzle
                    .replace("Grizzly Bears;Rumbling Baloth", "Bonecrusher Giant")
                    .replace("UnlockedRoom:RightSplit", "UnlockedRoom:RightSplit;Mountain;Mountain"),
            fullControl = true,
        ) {
            val parentId = human.hand.iid("Bonecrusher Giant")
            val grantedRow = sourceRow("Access Maze")
            val turnOffers = allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq.actionsList
            val onTurn = turnOffers.filter { it.instanceId == parentId }
            val printed = onTurn.single { it.actionType == ActionType.CastAdventure }
            assertSoftly {
                onTurn.filter { it.actionType == ActionType.Cast }.map { it.alternativeGrpId } shouldBe listOf(grantedRow)
                printed.alternativeGrpId shouldBe 0
                printed.abilityGrpId shouldBe 0
                printed.sourceId shouldBe 0
                printed.alternativeSourceZcid shouldBe 0
                printed.manaCostList.sumOf { it.count } shouldBe 2
            }

            val beforeOpponentTurn = messageSnapshot()
            passUntil(maxPasses = 40) {
                game().phaseHandler.playerTurn == ai && game().phaseHandler.phase == PhaseType.MAIN1
            }.shouldBeTrue()
            val offTurn =
                messagesSince(beforeOpponentTurn)
                    .last { it.hasActionsAvailableReq() }
                    .actionsAvailableReq.actionsList
                    .filter { it.instanceId == parentId }
            assertSoftly {
                offTurn.map { it.actionType } shouldBe listOf(ActionType.CastAdventure)
                offTurn.map { it.alternativeGrpId } shouldBe listOf(0)
                offTurn.map { offer -> offer.manaCostList.sumOf { it.count } } shouldBe listOf(2)
            }
        }

        session(
            "Access Maze has no active offer if the caster lacks the life",
            puzzle = roomPuzzle.replace("HumanLife=20", "HumanLife=1").replace("Rumbling Baloth", "Rumbling Baloth;Forest"),
            fullControl = true,
        ) {
            activeCasts("Grizzly Bears").shouldBeEmpty()
        }

        session(
            "Lightning Axe keeps each printed additional cost separate from the Access Maze offer",
            puzzle =
                roomPuzzle
                    .replace("Grizzly Bears;Rumbling Baloth", "Lightning Axe;Grizzly Bears")
                    .replace("UnlockedRoom:RightSplit", "UnlockedRoom:RightSplit;Mountain;Mountain;Mountain;Mountain;Mountain;Mountain")
                    .replace("ailibrary=", "aibattlefield=Hill Giant\nailibrary="),
            fullControl = true,
            costChoicePresentation = CostChoicePresentation.ForgeText,
        ) {
            val offers = activeCasts("Lightning Axe")
            val printed = offers.single { it.alternativeGrpId == 0 }
            val lifeOffer = offers.single { it.alternativeGrpId == sourceRow("Access Maze") }
            val choices = getAllCastableAbilities(human.hand.card("Lightning Axe"), human)
            val printedChoices = choices.filter { it.mayPlayOption == null }
            val repo = bridge.cardRepository
            assertSoftly {
                printedChoices.map { it.payCosts.totalMana.cmc } shouldContainExactlyInAnyOrder listOf(1, 6)
                printedChoices.map { it.isBasicSpell } shouldBe listOf(false, false)
                printedChoices.forAll { choice ->
                    choosePromptCastOfferForAbility(offers, choice, human, repo, printed.instanceId, printed.grpId) shouldBe printed
                    choosePromptCastOfferForAbility(listOf(lifeOffer), choice, human, repo, printed.instanceId, printed.grpId) shouldBe null
                }
            }

            submitAction(printed)
            val option = lastCastingTimeOptionsReq().castingTimeOptionReqList.single()
            val parameters = option.selectNReq.prompt.parametersList
            val labels = parameters.map { it.stringValue.substringAfter("Additional cost: ").removeSuffix(")") }
            labels shouldContainExactlyInAnyOrder listOf("Discard a card", "{5}")
        }

        // protocol: Cast.choose-or-cost
        session(
            "Access Maze omits Lightning Axe's additional mana from its life offer and still pays it",
            puzzle =
                roomPuzzle
                    .replace("Grizzly Bears;Rumbling Baloth", "Lightning Axe")
                    .replace("UnlockedRoom:RightSplit", "UnlockedRoom:RightSplit;Mountain;Mountain;Mountain;Mountain;Mountain")
                    .replace("ailibrary=", "aibattlefield=Hill Giant\nailibrary="),
            fullControl = true,
        ) {
            val lifeOffer = activeCasts("Lightning Axe").single()
            lifeOffer.alternativeGrpId shouldBe sourceRow("Access Maze")
            lifeOffer.manaCostList.shouldBeEmpty()

            submitAction(lifeOffer)
            selectTargets(listOf(ai.battlefield.iid("Hill Giant")))
            passUntilResolved()
            assertSoftly {
                human.life shouldBe 19
                human.getCardsIn(ZoneType.Battlefield).count { it.name == "Mountain" && it.isTapped } shouldBe 5
                "Hill Giant" should beInGraveyardOf(ai)
            }
        }

        session(
            "Demon's life offer is limited to enchantments and leaves their normal casts selectable",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Demon of Fate's Design;Plains;Plains;Plains
                humanhand=Glorious Anthem;Honor of the Pure;Savannah Lions
                humanlibrary=Plains;Plains;Plains
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val grantedRow = sourceRow("Demon of Fate's Design")
            val anthem = activeCasts("Glorious Anthem")
            anthem.map { it.alternativeGrpId } shouldContainExactlyInAnyOrder listOf(0, grantedRow)
            activeCasts("Savannah Lions").single().alternativeGrpId shouldBe 0
            val base = anthem.single { it.alternativeGrpId == 0 }
            val alternative = anthem.single { it.alternativeGrpId == grantedRow }
            val anthemCard = human.hand.card("Glorious Anthem")
            val abilities = getAllCastableAbilities(anthemCard, human)
            val lifeAbility = abilities.single { GrantedAlternativeCosts.resourceCostGrant(it) != null }
            val manaAbility = abilities.single { it.isBasicSpell }
            val repo = bridge.cardRepository
            val otherCopy = alternative.toBuilder().setInstanceId(human.hand.iid("Honor of the Pure")).build()
            val unavailable = listOf(base, otherCopy)
            assertSoftly {
                chooseCastVariant(lifeAbility, base.grpId, repo, anthem, base.instanceId) shouldBe alternative
                chooseCastVariant(lifeAbility, base.grpId, repo, unavailable, base.instanceId) shouldBe null
                choosePromptCastOfferForAbility(anthem, lifeAbility, human, repo, base.instanceId, base.grpId) shouldBe alternative
                choosePromptCastOfferForAbility(unavailable, lifeAbility, human, repo, base.instanceId, base.grpId) shouldBe null
                choosePromptCastOfferForAbility(anthem, manaAbility, human, repo, base.instanceId, base.grpId) shouldBe base
                choosePromptCastOfferForAbility(listOf(alternative), manaAbility, human, repo, base.instanceId, base.grpId) shouldBe null
            }
            submitAction(base)
            passUntilResolved()
            human.life shouldBe 20
            val honor = activeCasts("Honor of the Pure").single()
            honor.alternativeGrpId shouldBe grantedRow
            submitAction(honor)
            passUntilResolved()
            assertSoftly {
                "Glorious Anthem" should beOnBattlefieldOf(human)
                "Honor of the Pure" should beOnBattlefieldOf(human)
                human.life shouldBe 18
            }
        }
    })
