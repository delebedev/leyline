package leyline.match

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import leyline.IntegrationTag
import leyline.game.mapping.ZoneIds
import leyline.testkit.TestCardRegistry
import leyline.testkit.clientMessage
import leyline.testkit.selectTargetsResp
import leyline.testkit.submitTargetsReq
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.ClientMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.NumericInputResp
import wotc.mtgo.gre.external.messaging.Messages.NumericInputType

/** Assist lets another person pay generic mana for a spell (CR 702.132a). */
class AssistTest :
    FunSpec({
        tags(IntegrationTag)

        for ((lands, most, help) in listOf(Triple(3, 2, 0), Triple(3, 2, 2), Triple(1, 1, 1))) {
            test("a person with $lands lands who is asked to assist pays $help and the spell resolves") {
                huddleUp().use { match ->
                    match.castAndAskSeat2("Huddle Up", helperLands = lands, targets = listOf(1, 2))

                    val (_, amount) = match.awaitGre(2) { it.hasNumericInputReq() }
                    val spell = match.inZone(2, grpId("Huddle Up"), ZoneIds.STACK)
                    match.reply(2, amount, number(help))
                    match.awaitResolved("Huddle Up")

                    val request = amount.numericInputReq
                    assertSoftly {
                        spell shouldContainExactly listOf(request.sourceId)
                        request.numericInputType shouldBe NumericInputType.ChooseAnyAmount
                        amount.prompt.parametersList
                            .single { it.parameterName == "instruction" }
                            .stringValue shouldBe "Assist: choose how much mana to pay for Huddle Up"
                        (request.minValue to request.maxValue) shouldBe (0 to most)
                        // protocol: UserActionTaken.seat-affector
                        for (viewer in 1..2) match.manaActivations(viewer) shouldContainExactlyInAnyOrder paid(helper = help)
                    }
                }
            }
        }

        test("a person who can pay nothing is not asked, and the spell resolves") {
            huddleUp().use { match ->
                match.castAndAskSeat2("Huddle Up", helperLands = 0, targets = listOf(1, 2))
                match.awaitResolved("Huddle Up")

                match.greHistory(2).filter { it.hasNumericInputReq() }.shouldBeEmpty()
                match.manaActivations(2) shouldContainExactlyInAnyOrder paid(helper = 0)
            }
        }

        test("the advice to a person asked to assist an X spell is to pay nothing") {
            HumanMatchFixture("30 Forest\n30 The Crowd Goes Wild", "60 Forest", dieRollWinner = 2).use { match ->
                match.castAndAskSeat2("The Crowd Goes Wild", helperLands = 4, targets = emptyList(), mana = 4, x = 3)

                val (_, amount) = match.awaitGre(2) { it.hasNumericInputReq() }
                match.takeAdvice(2)
                match.awaitResolved("The Crowd Goes Wild")

                amount.numericInputReq.maxValue shouldBe 3
                match.manaActivations(2).map { it.second } shouldBe List(4) { 1 }
            }
        }
    })

private fun huddleUp() = HumanMatchFixture("30 Island\n30 Huddle Up", "60 Forest", dieRollWinner = 2)

private fun grpId(name: String) = checkNotNull(TestCardRegistry.repo.findGrpIdByName(name))

private fun number(value: Int) =
    clientMessage(ClientMessageType.NumericInputResp_097b) {
        numericInputResp = NumericInputResp.newBuilder().setNumericInputValue(value).build()
    }

/** The lands tapped for Huddle Up, each with the seat that tapped it. */
private fun paid(helper: Int) = List(helper) { grpId("Forest") to 2 } + List(3 - helper) { grpId("Island") to 1 }

/** Seat 1 casts [name] once it has [mana] lands and seat 2 has exactly [helperLands], and names seat 2 to assist. */
private fun HumanMatchFixture.castAndAskSeat2(
    name: String,
    helperLands: Int,
    targets: List<Int>,
    mana: Int = 3,
    x: Int = 0,
) {
    keepAll()
    var played = 0
    val play = { seat: Int, actions: List<Action> ->
        val land = actions.firstOrNull { it.actionType == ActionType.Play_add3 }
        when {
            seat == 2 -> land?.takeIf { played < helperLands }?.also { played++ }
            land != null -> land
            played < helperLands || actions.count { it.actionType == ActionType.ActivateMana } < mana -> null
            else -> actions.firstOrNull { it.actionType == ActionType.Cast && it.grpId == grpId(name) }
        }
    }
    val question = { _: Int, gre: GREToClientMessage -> gre.hasSelectTargetsReq() || gre.hasNumericInputReq() }
    val (_, first) = playUntil(play, question)
    if (first.hasNumericInputReq()) reply(1, first, number(x)) else chooseTargets(first, targets)
    val (_, assistant) = awaitGre(1) { it.hasSelectTargetsReq() }
    assistant.selectTargetsReq.targetsList
        .single()
        .targetsList
        .map { it.targetInstanceId } shouldContainExactly listOf(2)
    chooseTargets(assistant, listOf(2))
}

private fun HumanMatchFixture.chooseTargets(
    prompt: GREToClientMessage,
    targets: List<Int>,
) {
    reply(1, prompt, selectTargetsResp(targets))
    reply(1, awaitGre(1) { it.hasSelectTargetsReq() }.second, submitTargetsReq())
}

private fun HumanMatchFixture.awaitResolved(name: String) =
    playUntil({ _, _ -> null }) { _, gre ->
        gre.hasActionsAvailableReq() &&
            inZone(2, grpId(name), ZoneIds.STACK).isEmpty() &&
            inZone(2, grpId(name), ZoneIds.P1_GRAVEYARD).isNotEmpty()
    }

/** Every mana ability activated so far as [viewer] was told: the land's card and the acting seat. */
private fun HumanMatchFixture.manaActivations(viewer: Int): List<Pair<Int, Int>> {
    val annotations = greHistory(viewer).flatMap { it.gameStateMessage.annotationsList }
    val sources =
        annotations
            .filter { AnnotationType.AbilityInstanceCreated in it.typeList }
            .associate { it.affectedIdsList.single() to it.affectorId }
    return annotations
        .filter { AnnotationType.UserActionTaken in it.typeList }
        .filter { action -> action.detailsList.any { it.key == "actionType" && ActionType.ActivateMana.number in it.valueInt32List } }
        .map { view(viewer).objects.getValue(sources.getValue(it.affectedIdsList.single())).grpId to it.affectorId }
}
