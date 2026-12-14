package leyline.mechanics.mayhem

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.game.data.KeywordAbilityIds
import leyline.game.mapping.ZoneIds
import leyline.testkit.RESOLVED_SPELL_DEPARTURE
import leyline.testkit.SessionTest
import leyline.testkit.annotationsOfType
import leyline.testkit.beAltCostOffer
import leyline.testkit.beInGraveyardOf
import leyline.testkit.beOnBattlefieldOf
import leyline.testkit.detailInt
import leyline.testkit.detailString
import leyline.testkit.haveManaCost
import leyline.testkit.persistentAnnotationsOfType
import leyline.testkit.stackDepartureRows
import leyline.tooling.headless.MatchFlowHarness
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.ActionsAvailableReq
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

private const val CARNAGE = "Carnage, Crimson Chaos"
private const val QUICKSAND = "Sandman's Quicksand"
private const val GRANTING_CARD = "Green Goblin"

private val CARNAGE_PUZZLE =
    """
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanhand=Tormenting Voice;$CARNAGE
    humangraveyard=$QUICKSAND
    humanbattlefield=Mountain;Mountain;Swamp;Swamp;Swamp;Swamp;Grizzly Bears
    aibattlefield=Runeclaw Bear
    humanlibrary=Mountain;Mountain;Mountain;Mountain;Mountain
    ailibrary=Mountain;Mountain;Mountain;Mountain
    """.trimIndent()

class MayhemLifecycleTest :
    SessionTest({
        session(
            "Carnage can be cast for Mayhem after discard but a card already in the graveyard cannot",
            puzzle = CARNAGE_PUZZLE,
        ) {
            val oldGraveyardIid = human.graveyard.iid(QUICKSAND)
            handDiscard(CARNAGE)

            val carnage = graveyardCastOffers(human.graveyard.iid(CARNAGE)).single()
            val carnageMayhem = mayhemAbility(CARNAGE)
            assertSoftly {
                carnage.alternativeGrpId shouldBe carnageMayhem
                carnage should beAltCostOffer(carnageMayhem)
                carnage should haveManaCost(black = 1, red = 1)
                anyCastOffers(oldGraveyardIid).shouldBeEmpty()
            }
            submitAction(carnage)
            passUntilResolved()
            CARNAGE should beOnBattlefieldOf(human)
        }

        // protocol: Cast.accepted CastingTimeOption.alternative-matches-action
        session(
            "Sandman's Quicksand paid through Mayhem spares the caster's creatures",
            puzzleFile = "data/puzzles/mayhem-sandmans-quicksand.pzl",
        ) {
            handDiscard(QUICKSAND)

            val graveyardIid = human.graveyard.iid(QUICKSAND)
            val quicksand = graveyardCastOffers(graveyardIid).single()
            val quicksandMayhem = mayhemAbility(QUICKSAND)
            val beforeCast = messageSnapshot()
            submitAction(quicksand)
            passUntilResolved()
            val messages = messagesSince(beforeCast)
            val castStackIid =
                messages
                    .annotationsOfType(AnnotationType.ObjectIdChanged)
                    .single { it.detailInt("orig_id") == graveyardIid }
                    .detailInt("new_id")
            val castTransfer =
                messages
                    .annotationsOfType(AnnotationType.ZoneTransfer_af5a)
                    .single { it.affectedIdsList == listOf(castStackIid) && it.detailString("category") == "CastSpell" }
            val accepted =
                messages.annotationsOfType(AnnotationType.UserActionTaken).single { it.affectedIdsList == listOf(castStackIid) }
            val castMarker =
                messages.persistentAnnotationsOfType(AnnotationType.CastingTimeOption).single { it.affectorId == castStackIid }
            assertSoftly {
                quicksand should haveManaCost(generic = 3, black = 1)
                quicksand.alternativeGrpId shouldBe quicksandMayhem
                quicksand.abilityGrpId shouldBe 0
                quicksand should beAltCostOffer(quicksandMayhem)
                quicksand.alternativeSourceZcid shouldBe graveyardIid
                quicksand.facetId shouldBe graveyardIid
                castTransfer.detailInt("zone_src") shouldBe ZoneIds.P1_GRAVEYARD
                castTransfer.detailInt("zone_dest") shouldBe ZoneIds.STACK
                accepted.detailInt("actionType") shouldBe ActionType.Cast.number
                accepted.detailInt("alternativeGrpId") shouldBe quicksand.alternativeGrpId
                castMarker.detailInt("type") shouldBe CastingTimeOptionType.CastThroughAbility.number
                castMarker.detailInt("alternateCostGrpId") shouldBe quicksand.alternativeGrpId
                castMarker.detailInt("castAbilityGrpId") shouldBe quicksand.alternativeGrpId
                messages.stackDepartureRows(ZoneIds.P1_GRAVEYARD) shouldBe RESOLVED_SPELL_DEPARTURE
                "Grizzly Bears" should beOnBattlefieldOf(human)
                "Runeclaw Bear" should beInGraveyardOf(ai)
                QUICKSAND should beInGraveyardOf(human)
            }
        }

        for (useGrantedMayhem in listOf(true, false)) {
            val remainingLand = if (useGrantedMayhem) "Swamp" else "Forest"
            val chosenMayhem = if (useGrantedMayhem) "granted" else "intrinsic"
            // protocol: Cast.static-reduction Cast.accepted CastingTimeOption.alternative-matches-action
            session(
                "Green Goblin reduces both Mayhem costs and the caster pays the $chosenMayhem cost",
                puzzle =
                    """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20

                    humanhand=Tormenting Voice;$QUICKSAND
                    humanbattlefield=Norman Osborn|Transformed;Mountain;Mountain;Swamp;$remainingLand;Grizzly Bears
                    aibattlefield=Runeclaw Bear
                    humanlibrary=Mountain;Mountain;Mountain
                    ailibrary=Mountain;Mountain;Mountain
                    """.trimIndent(),
            ) {
                repeat(2) { activateMana("Mountain").shouldBeTrue() }
                handDiscard(QUICKSAND)

                val repo = bridge.cardRepository
                val grantingCardGrpId = checkNotNull(repo.findGrpIdByName(GRANTING_CARD))
                val grantedRow = checkNotNull(repo.findGrantedKeywordAbilityGrpId(grantingCardGrpId, "Mayhem:CardManaCost"))
                val printedRow = mayhemAbility(QUICKSAND)
                val graveyardIid = human.graveyard.iid(QUICKSAND)
                val graveyardCard = human.graveyard.card(QUICKSAND)
                val offers = anyCastOffers(graveyardIid)
                val printed = offers.single { it.alternativeGrpId == printedRow }
                val granted = offers.single { it.alternativeGrpId == grantedRow }
                val active = graveyardCastOffers(graveyardIid)
                val untappedLands = human.getCardsIn(ZoneType.Battlefield).filter { it.isLand && !it.isTapped }
                assertSoftly {
                    human.manaPool.totalMana() shouldBe 0
                    untappedLands.map { it.name }.sorted() shouldBe listOf("Swamp", remainingLand).sorted()
                    graveyardCard.castFrom shouldBe null
                    graveyardCard.castSA shouldBe null
                    offers.size shouldBe 2
                    printed should beAltCostOffer(printedRow)
                    printed should haveManaCost(generic = 1, black = 1)
                    granted should beAltCostOffer(grantedRow)
                    granted should haveManaCost(black = 2)
                    active.map { it.alternativeGrpId }.toSet() shouldBe
                        if (useGrantedMayhem) setOf(printedRow, grantedRow) else setOf(printedRow)
                    bridge.affordabilityDiagnostics.snapshot().offeredWhileUnsureByCard[QUICKSAND] shouldBe null
                }

                val chosenRow = if (useGrantedMayhem) grantedRow else printedRow
                val beforeCast = messageSnapshot()
                submitAction(active.single { it.alternativeGrpId == chosenRow })
                passUntilResolved()
                val messages = messagesSince(beforeCast)
                val accepted =
                    messages
                        .annotationsOfType(AnnotationType.UserActionTaken)
                        .single { it.detailInt("actionType") == ActionType.Cast.number }
                val castMarker = messages.persistentAnnotationsOfType(AnnotationType.CastingTimeOption).single()
                val payments = messages.annotationsOfType(AnnotationType.ManaPaid).filter { it.affectedIdsList == accepted.affectedIdsList }
                val expectedColors =
                    listOf(
                        ManaColor.Black_afc9.number,
                        if (useGrantedMayhem) ManaColor.Black_afc9.number else ManaColor.Green_afc9.number,
                    )
                assertSoftly {
                    accepted.detailInt("alternativeGrpId") shouldBe chosenRow
                    castMarker.detailInt("alternateCostGrpId") shouldBe chosenRow
                    payments.map { it.detailInt("color") }.sorted() shouldBe expectedColors.sorted()
                    "Grizzly Bears" should beOnBattlefieldOf(human)
                    "Runeclaw Bear" should beInGraveyardOf(ai)
                    QUICKSAND should beInGraveyardOf(human)
                }
            }
        }

        session(
            "a discarded card loses its Mayhem offer by the caster's next main phase",
            puzzle = CARNAGE_PUZZLE,
            turns = 3,
        ) {
            handDiscard(CARNAGE)
            val carnageIid = human.graveyard.iid(CARNAGE)
            graveyardCastOffers(carnageIid).single().actionType shouldBe ActionType.Cast

            val discardTurn = turn()
            passUntil(maxPasses = 40) {
                turn() > discardTurn && game().phaseHandler.playerTurn == human && game().phaseHandler.phase.isMain
            }.shouldBeTrue()
            assertSoftly {
                turn() shouldBe discardTurn + 2
                game().phaseHandler.playerTurn shouldBe human
                anyCastOffers(carnageIid).shouldBeEmpty()
                CARNAGE should beInGraveyardOf(human)
            }
        }
    })

private fun MatchFlowHarness.handDiscard(card: String) {
    val discardIid = human.hand.iid(card)
    castSpellByName("Tormenting Voice").shouldBeTrue()
    respondToSelectN(listOf(discardIid))
    passUntilResolved()
    card should beInGraveyardOf(human)
}

private fun MatchFlowHarness.latestActions(): ActionsAvailableReq = allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq

private fun MatchFlowHarness.graveyardCastOffers(instanceId: Int): List<Action> = latestActions().actionsList.castsOf(instanceId)

private fun MatchFlowHarness.anyCastOffers(instanceId: Int): List<Action> =
    latestActions().let { (it.actionsList + it.inactiveActionsList).castsOf(instanceId) }

private fun List<Action>.castsOf(instanceId: Int): List<Action> = filter { it.instanceId == instanceId && it.actionType == ActionType.Cast }

private fun MatchFlowHarness.mayhemAbility(card: String): Int {
    val repo = bridge.cardRepository
    val cardGrpId = checkNotNull(repo.findGrpIdByName(card))
    return checkNotNull(repo.findKeywordAbilityGrpId(cardGrpId, KeywordAbilityIds.MAYHEM))
}
