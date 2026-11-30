package leyline.mechanics.beammeup

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.game.data.KeywordAbilityIds
import leyline.game.mapping.PromptIds
import leyline.game.mapping.ZoneIds
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.detail
import leyline.testkit.detailInt
import leyline.testkit.detailString
import leyline.testkit.gameStateMessages
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage

private val CAST_PUZZLE =
    """
    [metadata]
    Name:Beam Me Up Open Communications
    Goal:Cast Open Communications from the graveyard by returning Grizzly Bears.
    Turns:3
    Difficulty:Easy

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humangraveyard=Open Communications
    humanbattlefield=Island;Island;Island;Grizzly Bears;Llanowar Elves
    humanlibrary=Island;Island;Island
    ailibrary=Forest;Forest;Forest
    """.trimIndent()

private val COUNTER_PUZZLE =
    """
    [metadata]
    Name:Beam Me Up Countered
    Goal:Counter your own beamed-up Open Communications.
    Turns:3
    Difficulty:Easy

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanhand=Counterspell
    humangraveyard=Open Communications
    humanbattlefield=Island;Island;Island;Island;Island;Grizzly Bears
    humanlibrary=Island;Island;Island
    ailibrary=Forest;Forest;Forest
    """.trimIndent()

private val SCOTTY_PUZZLE =
    """
    [metadata]
    Name:Beam Me Up From Scotty
    Goal:Cast Divination from the graveyard through the beam me up Scotty grants.
    Turns:3
    Difficulty:Easy

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humangraveyard=Divination
    humanbattlefield=Island;Island;Island;Scotty, Miracle Worker;Grizzly Bears
    humanlibrary=Island;Island;Island
    ailibrary=Forest;Forest;Forest
    """.trimIndent()

class BeamMeUpLifecycleTest :
    SessionTest({
        session("beam me up returns the chosen creature, resolves, and exiles the spell", puzzle = CAST_PUZZLE) {
            val beamGrpId = beamMeUpAbilityGrpId("Open Communications")
            val graveyardIid = human.graveyard.iid("Open Communications")
            val bearsIid = human.battlefield.iid("Grizzly Bears")
            val elvesIid = human.battlefield.iid("Llanowar Elves")
            val handBefore = human.getZone(ZoneType.Hand).size()

            val offer = checkNotNull(latestCastOffer(graveyardIid)) { "missing beam me up offer" }
            // protocol: BeamMeUp.offer
            assertSoftly {
                offer.alternativeGrpId shouldBe beamGrpId
                offer.alternativeSourceZcid shouldBe graveyardIid
                offer.manaCostList.map { it.abilityGrpId }.toSet() shouldBe setOf(beamGrpId)
            }

            val castStart = messageSnapshot()
            castSpellByName("Open Communications", zone = ZoneType.Graveyard, alternativeGrpId = beamGrpId).shouldBeTrue()
            passUntil(maxPasses = 5) { allMessages.any { it.hasPayCostsReq() } }.shouldBeTrue()

            val payCosts = allMessages.last { it.hasPayCostsReq() }
            val stackIid =
                messagesSince(castStart)
                    .gameStateMessages()
                    .flatMap { it.annotationsList }
                    .first { it.isZoneTransfer(ZoneIds.P1_GRAVEYARD, ZoneIds.STACK) }
                    .affectedIdsList
                    .single()
            // protocol: BeamMeUp.return-prompt
            assertSoftly {
                payCosts.prompt.promptId shouldBe PromptIds.RETURN_CREATURE_YOU_CONTROL_COST
                payCosts.prompt.parametersList
                    .single { it.parameterName == "CardId" }
                    .numberValue shouldBe stackIid
                payCosts.payCostsReq.effectCostReq.costSelection.idsList
                    .shouldContainExactly(listOf(bearsIid, elvesIid).sorted())
                payCosts.payCostsReq.effectCostReq.costSelection.minSel shouldBe 1
                payCosts.payCostsReq.effectCostReq.costSelection.maxSel shouldBe 1
            }

            respondToEffectCost(listOf(bearsIid))
            passUntil(maxPasses = 10) {
                human.getZone(ZoneType.Exile).cards.any { it.name == "Open Communications" }
            }.shouldBeTrue()

            val annotations = messagesSince(castStart).gameStateMessages().flatMap { it.annotationsList }
            val castingTimeOption =
                messagesSince(castStart)
                    .gameStateMessages()
                    .flatMap { it.persistentAnnotationsList }
                    .firstOrNull { AnnotationType.CastingTimeOption in it.typeList }
            val userAction =
                annotations.firstOrNull {
                    AnnotationType.UserActionTaken in it.typeList && it.detail("alternativeGrpId")?.getValueInt32(0) == beamGrpId
                }
            val returned = annotations.firstOrNull { it.isZoneTransfer(ZoneIds.BATTLEFIELD, ZoneIds.P1_HAND) }
            val exiled = annotations.firstOrNull { it.isZoneTransfer(ZoneIds.STACK, ZoneIds.EXILE) }

            // protocol: BeamMeUp.cast-marker, BeamMeUp.accepted, BeamMeUp.return-transfer, BeamMeUp.leave-exile
            assertSoftly {
                checkNotNull(castingTimeOption) { "missing CastingTimeOption" }.let {
                    it.detailInt("type") shouldBe CastingTimeOptionType.CastThroughAbility.number
                    it.detailInt("alternateCostGrpId") shouldBe beamGrpId
                }
                checkNotNull(userAction) { "missing accepted cast" }.detailInt("actionType") shouldBe ActionType.Cast.number
                checkNotNull(returned) { "missing return transfer" }.let {
                    it.detailString("category") shouldBe "Return"
                    it.affectorId shouldBe stackIid
                }
                checkNotNull(exiled) { "missing Stack to Exile transfer" }.affectedIdsList.single() shouldNotBe stackIid
                human.getZone(ZoneType.Hand).cards.map { it.name } shouldContain "Grizzly Bears"
                human.getZone(ZoneType.Hand).size() shouldBe handBefore + 2
                human.getZone(ZoneType.Battlefield).cards.map { it.name } shouldContain "Llanowar Elves"
                human.getZone(ZoneType.Battlefield).cards.count { it.name == "Island" && it.isTapped } shouldBe 3
                human
                    .getZone(ZoneType.Graveyard)
                    .cards
                    .none { it.name == "Open Communications" }
                    .shouldBeTrue()
            }
        }

        session("a countered beam me up spell is exiled", puzzle = COUNTER_PUZZLE, fullControl = true) {
            val beamGrpId = beamMeUpAbilityGrpId("Open Communications")
            val bearsIid = human.battlefield.iid("Grizzly Bears")

            castSpellByName("Open Communications", zone = ZoneType.Graveyard, alternativeGrpId = beamGrpId).shouldBeTrue()
            passUntil(maxPasses = 5) { allMessages.any { it.hasPayCostsReq() } }.shouldBeTrue()
            val castStart = messageSnapshot()
            respondToEffectCost(listOf(bearsIid))
            val stackIid =
                messagesSince(castStart)
                    .gameStateMessages()
                    .flatMap { it.annotationsList }
                    .first { it.isZoneTransfer(ZoneIds.BATTLEFIELD, ZoneIds.P1_HAND) }
                    .affectorId

            castSpellByName("Counterspell").shouldBeTrue()
            selectTargets(listOf(stackIid))
            passUntil(maxPasses = 10) {
                human.getZone(ZoneType.Exile).cards.any { it.name == "Open Communications" }
            }.shouldBeTrue()

            assertSoftly {
                human.getZone(ZoneType.Graveyard).cards.map { it.name } shouldContainExactly listOf("Counterspell")
                human.getZone(ZoneType.Hand).cards.map { it.name } shouldContainExactly listOf("Grizzly Bears")
            }
        }

        session("a card given beam me up by Scotty is cast the same way", puzzle = SCOTTY_PUZZLE) {
            val graveyardIid = human.graveyard.iid("Divination")
            val bearsIid = human.battlefield.iid("Grizzly Bears")
            val scottyIid = human.battlefield.iid("Scotty, Miracle Worker")

            val offer = checkNotNull(latestCastOffer(graveyardIid)) { "missing granted beam me up offer" }
            assertSoftly {
                offer.alternativeGrpId shouldNotBe 0
                offer.manaCostList.sumOf { it.count } shouldBe 3
            }

            val castStart = messageSnapshot()
            castSpellByName("Divination", zone = ZoneType.Graveyard, alternativeGrpId = offer.alternativeGrpId).shouldBeTrue()
            passUntil(maxPasses = 5) { allMessages.any { it.hasPayCostsReq() } }.shouldBeTrue()
            val selectable =
                allMessages
                    .last { it.hasPayCostsReq() }
                    .payCostsReq.effectCostReq.costSelection.idsList
            assertSoftly {
                selectable shouldContain bearsIid
                selectable shouldNotContain scottyIid
            }

            respondToEffectCost(listOf(bearsIid))
            passUntil(maxPasses = 10) {
                human.getZone(ZoneType.Exile).cards.any { it.name == "Divination" }
            }.shouldBeTrue()

            val castingTimeOption =
                messagesSince(castStart)
                    .gameStateMessages()
                    .flatMap { it.persistentAnnotationsList }
                    .firstOrNull { AnnotationType.CastingTimeOption in it.typeList }
            assertSoftly {
                castingTimeOption?.detailInt("alternateCostGrpId") shouldBe offer.alternativeGrpId
                human.getZone(ZoneType.Hand).cards.map { it.name } shouldContain "Grizzly Bears"
                human.getZone(ZoneType.Hand).size() shouldBe 3
                human
                    .getZone(ZoneType.Graveyard)
                    .cards
                    .none { it.name == "Divination" }
                    .shouldBeTrue()
            }
        }
    })

private fun MatchFlowHarness.beamMeUpAbilityGrpId(cardName: String): Int {
    val repo = bridge.cardRepository
    return checkNotNull(repo.findKeywordAbilityGrpId(checkNotNull(repo.findGrpIdByName(cardName)), KeywordAbilityIds.BEAM_ME_UP))
}

private fun MatchFlowHarness.latestCastOffer(instanceId: Int): Action? =
    allMessages
        .asReversed()
        .firstOrNull(GREToClientMessage::hasActionsAvailableReq)
        ?.actionsAvailableReq
        ?.actionsList
        ?.firstOrNull { it.actionType == ActionType.Cast && it.instanceId == instanceId }

private fun AnnotationInfo.isZoneTransfer(
    from: Int,
    to: Int,
): Boolean =
    AnnotationType.ZoneTransfer_af5a in typeList &&
        detail("zone_src")?.getValueInt32(0) == from &&
        detail("zone_dest")?.getValueInt32(0) == to
