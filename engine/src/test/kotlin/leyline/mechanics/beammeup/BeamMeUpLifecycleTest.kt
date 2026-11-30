package leyline.mechanics.beammeup

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotBeEmpty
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

private fun puzzle(
    name: String,
    graveyard: String,
    battlefield: String,
    hand: String = "",
    aiBattlefield: String = "",
): String =
    """
    [metadata]
    Name:$name
    Goal:Cast $graveyard from the graveyard for its beam me up cost.
    Turns:3
    Difficulty:Easy

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanhand=$hand
    humangraveyard=$graveyard
    humanbattlefield=$battlefield
    humanlibrary=Island;Island;Island
    aibattlefield=$aiBattlefield
    ailibrary=Forest;Forest;Forest
    """.trimIndent()

private val ONE_CREATURE_PUZZLE =
    puzzle("Beam Me Up One Creature", "Open Communications", "Island;Island;Island;Grizzly Bears")
private val TWO_CREATURE_PUZZLE =
    puzzle("Beam Me Up Two Creatures", "Open Communications", "Island;Island;Island;Grizzly Bears;Llanowar Elves")
private val COUNTER_PUZZLE =
    puzzle(
        "Beam Me Up Countered",
        "Open Communications",
        "Island;Island;Island;Island;Island;Grizzly Bears",
        hand = "Counterspell",
    )
private val SCOTTY_GRANTED_PUZZLE =
    puzzle("Beam Me Up From Scotty", "Divination", "Island;Island;Island;Scotty, Miracle Worker;Grizzly Bears")
private val SCOTTY_OWN_ROW_PUZZLE =
    puzzle("Beam Me Up Own Row With Scotty", "Open Communications", "Island;Island;Island;Scotty, Miracle Worker;Grizzly Bears")
private val SCOTTY_OWN_ROW_TARGETED_PUZZLE =
    puzzle(
        "Beam Me Up Own Row With Scotty, Targeted",
        "Energize",
        "Island;Island;Island;Island;Scotty, Miracle Worker;Grizzly Bears",
        aiBattlefield = "Colossal Dreadmaw",
    )

class BeamMeUpLifecycleTest :
    SessionTest({
        session("with one creature, beam me up asks for it, returns it, resolves, and exiles the spell", puzzle = ONE_CREATURE_PUZZLE) {
            val beamGrpId = beamMeUpAbilityGrpId("Open Communications")
            val graveyardIid = human.graveyard.iid("Open Communications")
            val bearsIid = human.battlefield.iid("Grizzly Bears")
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
            val payCosts = returnPromptSince(castStart)
            val stackIid =
                transfersSince(
                    castStart,
                ).first { it.isZoneTransfer(ZoneIds.P1_GRAVEYARD, ZoneIds.STACK) }.affectedIdsList.single()
            // protocol: BeamMeUp.return-prompt
            assertSoftly {
                payCosts.prompt.parametersList
                    .single { it.parameterName == "CardId" }
                    .numberValue shouldBe stackIid
                payCosts.payCostsReq.effectCostReq.costSelection.idsList shouldContainExactly listOf(bearsIid)
                payCosts.payCostsReq.effectCostReq.costSelection.minSel shouldBe 1
                payCosts.payCostsReq.effectCostReq.costSelection.maxSel shouldBe 1
            }

            respondToEffectCost(listOf(bearsIid))
            passUntil(maxPasses = 10) {
                human.getZone(ZoneType.Exile).cards.any { it.name == "Open Communications" }
            }.shouldBeTrue()

            val annotations = transfersSince(castStart)
            val castingTimeOption = castingTimeOptionsSince(castStart).firstOrNull()
            val userAction = acceptedCastSince(castStart)
            val returned = annotations.firstOrNull { it.isZoneTransfer(ZoneIds.BATTLEFIELD, ZoneIds.P1_HAND) }
            val exiled = annotations.firstOrNull { it.isZoneTransfer(ZoneIds.STACK, ZoneIds.EXILE) }

            // protocol: BeamMeUp.cast-marker, BeamMeUp.accepted, BeamMeUp.return-transfer, BeamMeUp.leave-exile
            assertSoftly {
                checkNotNull(castingTimeOption) { "missing CastingTimeOption" }.let {
                    it.detailInt("type") shouldBe CastingTimeOptionType.CastThroughAbility.number
                    it.detailInt("alternateCostGrpId") shouldBe beamGrpId
                }
                checkNotNull(userAction) { "missing accepted cast" }.let {
                    it.detailInt("actionType") shouldBe ActionType.Cast.number
                    it.detailInt("alternativeGrpId") shouldBe beamGrpId
                }
                checkNotNull(returned) { "missing return transfer" }.let {
                    it.detailString("category") shouldBe "Return"
                    it.affectorId shouldBe stackIid
                }
                checkNotNull(exiled) { "missing Stack to Exile transfer" }.affectedIdsList.single() shouldNotBe stackIid
                human.getZone(ZoneType.Hand).cards.map { it.name } shouldContain "Grizzly Bears"
                human.getZone(ZoneType.Hand).size() shouldBe handBefore + 2
                human.getZone(ZoneType.Battlefield).cards.count { it.name == "Island" && it.isTapped } shouldBe 3
                human
                    .getZone(ZoneType.Graveyard)
                    .cards
                    .none { it.name == "Open Communications" }
                    .shouldBeTrue()
            }
        }

        session("with two creatures, beam me up offers both and returns only the chosen one", puzzle = TWO_CREATURE_PUZZLE) {
            val beamGrpId = beamMeUpAbilityGrpId("Open Communications")
            val bearsIid = human.battlefield.iid("Grizzly Bears")
            val elvesIid = human.battlefield.iid("Llanowar Elves")

            val castStart = messageSnapshot()
            castSpellByName("Open Communications", zone = ZoneType.Graveyard, alternativeGrpId = beamGrpId).shouldBeTrue()
            val payCosts = returnPromptSince(castStart)
            // protocol: BeamMeUp.return-prompt
            payCosts.payCostsReq.effectCostReq.costSelection.idsList shouldContainExactlyInAnyOrder listOf(bearsIid, elvesIid)

            respondToEffectCost(listOf(elvesIid))
            passUntil(maxPasses = 10) {
                human.getZone(ZoneType.Exile).cards.any { it.name == "Open Communications" }
            }.shouldBeTrue()

            assertSoftly {
                transfersSince(castStart).count { it.isZoneTransfer(ZoneIds.BATTLEFIELD, ZoneIds.P1_HAND) } shouldBe 1
                human.getZone(ZoneType.Hand).cards.map { it.name } shouldContain "Llanowar Elves"
                human.getZone(ZoneType.Hand).cards.map { it.name } shouldNotContain "Grizzly Bears"
                human.getZone(ZoneType.Battlefield).cards.map { it.name } shouldContain "Grizzly Bears"
            }
        }

        session("a countered beam me up spell is exiled", puzzle = COUNTER_PUZZLE, fullControl = true) {
            val beamGrpId = beamMeUpAbilityGrpId("Open Communications")
            val bearsIid = human.battlefield.iid("Grizzly Bears")

            val castStart = messageSnapshot()
            castSpellByName("Open Communications", zone = ZoneType.Graveyard, alternativeGrpId = beamGrpId).shouldBeTrue()
            returnPromptSince(castStart)
                .payCostsReq.effectCostReq.costSelection.idsList shouldContainExactly listOf(bearsIid)
            val paymentStart = messageSnapshot()
            respondToEffectCost(listOf(bearsIid))
            val stackIid = transfersSince(paymentStart).first { it.isZoneTransfer(ZoneIds.BATTLEFIELD, ZoneIds.P1_HAND) }.affectorId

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

        session("a card given beam me up by Scotty is cast the same way", puzzle = SCOTTY_GRANTED_PUZZLE) {
            val graveyardIid = human.graveyard.iid("Divination")
            val bearsIid = human.battlefield.iid("Grizzly Bears")

            val offer = checkNotNull(latestCastOffer(graveyardIid)) { "missing granted beam me up offer" }
            offer.manaCostList.sumOf { it.count } shouldBe 3

            val castStart = messageSnapshot()
            castSpellByName("Divination", zone = ZoneType.Graveyard, alternativeGrpId = offer.alternativeGrpId).shouldBeTrue()
            val payCosts = returnPromptSince(castStart)
            // Scotty can't be beamed up to cast a spell through the beam me up it grants.
            payCosts.payCostsReq.effectCostReq.costSelection.idsList shouldContainExactly listOf(bearsIid)

            respondToEffectCost(listOf(bearsIid))
            passUntil(maxPasses = 10) {
                human.getZone(ZoneType.Exile).cards.any { it.name == "Divination" }
            }.shouldBeTrue()

            assertSoftly {
                offer.alternativeGrpId shouldBe scottyBeamMeUpAbilityGrpId()
                castingTimeOptionsSince(castStart).map { it.detailInt("alternateCostGrpId") }.toSet() shouldBe setOf(offer.alternativeGrpId)
                acceptedCastSince(castStart)?.detailInt("alternativeGrpId") shouldBe offer.alternativeGrpId
                human.getZone(ZoneType.Hand).cards.map { it.name } shouldContain "Grizzly Bears"
                human.getZone(ZoneType.Hand).size() shouldBe 3
            }
        }

        session("with Scotty out, a card with its own beam me up is offered through both", puzzle = SCOTTY_OWN_ROW_TARGETED_PUZZLE) {
            val offers = castOffers(human.graveyard.iid("Energize"))
            assertSoftly {
                offers.size shouldBe 2
                offers.associate { it.alternativeGrpId to it.manaCostList.sumOf { cost -> cost.count } } shouldBe
                    mapOf(beamMeUpAbilityGrpId("Energize") to 4, scottyBeamMeUpAbilityGrpId() to 2)
            }
        }

        session("with Scotty out, the card's own beam me up names its own row throughout", puzzle = SCOTTY_OWN_ROW_PUZZLE) {
            assertCastThroughout("Open Communications", targetIid = null, throughOwnKeyword = true)
        }

        session(
            "with Scotty out, Scotty's beam me up on a card with its own names Scotty's row throughout",
            puzzle = SCOTTY_OWN_ROW_PUZZLE,
        ) {
            assertCastThroughout("Open Communications", targetIid = null, throughOwnKeyword = false)
        }

        session(
            "with Scotty out, a targeted card's own beam me up names its own row throughout",
            puzzle = SCOTTY_OWN_ROW_TARGETED_PUZZLE,
        ) {
            assertCastThroughout("Energize", targetIid = ai.battlefield.iid("Colossal Dreadmaw"), throughOwnKeyword = true)
        }

        session(
            "with Scotty out, Scotty's beam me up on a targeted card with its own names Scotty's row throughout",
            puzzle = SCOTTY_OWN_ROW_TARGETED_PUZZLE,
        ) {
            assertCastThroughout("Energize", targetIid = ai.battlefield.iid("Colossal Dreadmaw"), throughOwnKeyword = false)
        }
    })

/**
 * Casts [cardName] from the graveyard through its own beam me up or through the one Scotty grants,
 * and checks that the offer, every `CastingTimeOption` from the targeting and payment windows to
 * the stack, and the accepted cast all name the offer's row. Scotty can't be returned for the
 * beam me up it grants, but can for the card's own.
 */
private fun MatchFlowHarness.assertCastThroughout(
    cardName: String,
    targetIid: Int?,
    throughOwnKeyword: Boolean,
) {
    val ownGrpId = beamMeUpAbilityGrpId(cardName)
    val expectedRow = if (throughOwnKeyword) ownGrpId else scottyBeamMeUpAbilityGrpId()
    val bearsIid = human.battlefield.iid("Grizzly Bears")
    val scottyIid = human.battlefield.iid("Scotty, Miracle Worker")
    val offers = castOffers(human.graveyard.iid(cardName))
    val offer =
        checkNotNull(offers.firstOrNull { it.alternativeGrpId == expectedRow }) {
            "missing ${if (throughOwnKeyword) "own" else "granted"} beam me up offer among ${offers.map { it.alternativeGrpId }}"
        }
    val rowId = offer.alternativeGrpId

    val castStart = messageSnapshot()
    castSpellByName(cardName, zone = ZoneType.Graveyard, alternativeGrpId = rowId).shouldBeTrue()
    if (targetIid != null) {
        passUntil(maxPasses = 5) { messagesSince(castStart).any { it.hasSelectTargetsReq() } }.shouldBeTrue()
        selectTargets(listOf(targetIid))
    }
    val payCosts = returnPromptSince(castStart)
    val windowOptions = castingTimeOptionsSince(castStart).map { it.detailInt("alternateCostGrpId") }
    respondToEffectCost(listOf(bearsIid))
    passUntil(maxPasses = 10) { human.getZone(ZoneType.Exile).cards.any { it.name == cardName } }.shouldBeTrue()

    assertSoftly {
        rowId shouldNotBe 0
        offer.manaCostList.map { it.abilityGrpId }.toSet() shouldBe setOf(rowId)
        payCosts.payCostsReq.effectCostReq.costSelection.idsList shouldContainExactlyInAnyOrder
            if (throughOwnKeyword) listOf(bearsIid, scottyIid) else listOf(bearsIid)
        // An untargeted spell publishes its marker with the accepted cast; a targeted one already in the targeting window.
        if (targetIid != null) windowOptions.shouldNotBeEmpty()
        windowOptions.all { it == rowId }.shouldBeTrue()
        castingTimeOptionsSince(castStart).map { it.detailInt("alternateCostGrpId") }.toSet() shouldBe setOf(rowId)
        acceptedCastSince(castStart)?.detailInt("alternativeGrpId") shouldBe rowId
        human.getZone(ZoneType.Hand).cards.map { it.name } shouldContain "Grizzly Bears"
    }
}

/** Scotty, Miracle Worker's `AddKeyword` definition, which keys the row of the beam me up it grants. */
private const val SCOTTY_GRANTED_KEYWORD = "Beam me up"

/** The row of the beam me up Scotty grants; never the keyword's base ability. */
private fun MatchFlowHarness.scottyBeamMeUpAbilityGrpId(): Int {
    val repo = bridge.cardRepository
    val scotty = checkNotNull(repo.findGrpIdByName("Scotty, Miracle Worker"))
    return checkNotNull(repo.findGrantedKeywordAbilityGrpId(scotty, SCOTTY_GRANTED_KEYWORD)) { "Scotty has no granted beam me up row" }
        .also { check(it != KeywordAbilityIds.BEAM_ME_UP) }
}

private fun MatchFlowHarness.beamMeUpAbilityGrpId(cardName: String): Int {
    val repo = bridge.cardRepository
    return checkNotNull(repo.findKeywordAbilityGrpId(checkNotNull(repo.findGrpIdByName(cardName)), KeywordAbilityIds.BEAM_ME_UP))
}

/** The one return-cost request published since [start]: a `PayCostsReq` with the beam me up return prompt. */
private fun MatchFlowHarness.returnPromptSince(start: Int): GREToClientMessage {
    passUntil(maxPasses = 5) { messagesSince(start).any { it.hasPayCostsReq() } }.shouldBeTrue()
    val request = messagesSince(start).single { it.hasPayCostsReq() }
    request.prompt.promptId shouldBe PromptIds.RETURN_CREATURE_YOU_CONTROL_COST
    return request
}

private fun MatchFlowHarness.latestCastOffer(instanceId: Int): Action? = castOffers(instanceId).firstOrNull()

/** Every cast offered for [instanceId] in the latest action list. */
private fun MatchFlowHarness.castOffers(instanceId: Int): List<Action> =
    allMessages
        .asReversed()
        .firstOrNull(GREToClientMessage::hasActionsAvailableReq)
        ?.actionsAvailableReq
        ?.actionsList
        .orEmpty()
        .filter { it.actionType == ActionType.Cast && it.instanceId == instanceId }

private fun MatchFlowHarness.transfersSince(start: Int): List<AnnotationInfo> =
    messagesSince(start).gameStateMessages().flatMap { it.annotationsList }

private fun MatchFlowHarness.castingTimeOptionsSince(start: Int): List<AnnotationInfo> =
    messagesSince(start)
        .gameStateMessages()
        .flatMap { it.persistentAnnotationsList }
        .filter { AnnotationType.CastingTimeOption in it.typeList }

private fun MatchFlowHarness.acceptedCastSince(start: Int): AnnotationInfo? =
    transfersSince(start).firstOrNull {
        AnnotationType.UserActionTaken in it.typeList && it.detailInt("actionType") == ActionType.Cast.number
    }

private fun AnnotationInfo.isZoneTransfer(
    from: Int,
    to: Int,
): Boolean =
    AnnotationType.ZoneTransfer_af5a in typeList &&
        detail("zone_src")?.getValueInt32(0) == from &&
        detail("zone_dest")?.getValueInt32(0) == to
