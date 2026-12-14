package leyline.mechanics.grantedalternativecost

import forge.game.card.CardLists
import forge.game.card.CardPredicates
import forge.game.phase.PhaseType
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.inspectors.forAll
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.bridge.getAllCastableAbilities
import leyline.copilot.chooseCastVariant
import leyline.copilot.choosePromptCastOfferForAbility
import leyline.game.generator.PuzzleSource
import leyline.game.mapping.GrantedAlternativeCosts
import leyline.testkit.SessionTest
import leyline.testkit.annotationsOfType
import leyline.testkit.beInGraveyardOf
import leyline.testkit.beOnBattlefieldOf
import leyline.testkit.detailInt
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
            passUntil(maxPasses = 40) {
                game().phaseHandler.playerTurn == ai && game().phaseHandler.phase == PhaseType.MAIN1
            }.shouldBeTrue()
            activeCasts("Rumbling Baloth").shouldBeEmpty()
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

        session(
            "Access Maze has no active offer if the caster lacks the life",
            puzzle = roomPuzzle.replace("HumanLife=20", "HumanLife=1").replace("Rumbling Baloth", "Rumbling Baloth;Forest"),
            fullControl = true,
        ) {
            activeCasts("Grizzly Bears").shouldBeEmpty()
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
            val lifeAbility = getAllCastableAbilities(anthemCard, human).single { GrantedAlternativeCosts.lifeCostGrant(it) != null }
            val repo = bridge.cardRepository
            val otherCopy = alternative.toBuilder().setInstanceId(human.hand.iid("Honor of the Pure")).build()
            val unavailable = listOf(base, otherCopy)
            assertSoftly {
                chooseCastVariant(lifeAbility, base.grpId, repo, anthem, base.instanceId) shouldBe alternative
                chooseCastVariant(lifeAbility, base.grpId, repo, unavailable, base.instanceId) shouldBe null
                choosePromptCastOfferForAbility(anthem, lifeAbility, human, repo, base.instanceId, base.grpId) shouldBe alternative
                choosePromptCastOfferForAbility(unavailable, lifeAbility, human, repo, base.instanceId, base.grpId) shouldBe null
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
