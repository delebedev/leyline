package leyline.match

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import leyline.IntegrationTag
import leyline.game.mapping.ZoneIds
import leyline.testkit.TestCardRegistry
import leyline.testkit.clientMessage
import leyline.testkit.selectTargetsResp
import leyline.testkit.submitTargetsReq
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.ClientMessageType
import wotc.mtgo.gre.external.messaging.Messages.NumericInputResp
import wotc.mtgo.gre.external.messaging.Messages.NumericInputType

/** Assist lets another person pay generic mana for a spell (CR 702.132a). */
class AssistTest :
    FunSpec({
        tags(IntegrationTag)

        for (help in listOf(0, 2)) {
            test("a person asked to assist pays $help and the spell resolves") {
                HumanMatchFixture("30 Island\n30 Huddle Up", "60 Forest", dieRollWinner = 2).use { match ->
                    match.keepAll()
                    val (huddle, island, forest) =
                        listOf("Huddle Up", "Island", "Forest").map { checkNotNull(TestCardRegistry.repo.findGrpIdByName(it)) }
                    val cast = { seat: Int, actions: List<Action> ->
                        actions.firstOrNull { it.actionType == ActionType.Play_add3 }
                            ?: actions.firstOrNull { seat == 1 && it.actionType == ActionType.Cast && it.grpId == huddle }
                    }
                    val (_, targets) = match.playUntil(cast) { _, gre -> gre.hasSelectTargetsReq() }
                    match.reply(1, targets, selectTargetsResp(listOf(1, 2)))
                    match.reply(1, match.awaitGre(1) { it.hasSelectTargetsReq() }.second, submitTargetsReq())
                    val (_, assistant) = match.awaitGre(1) { it.hasSelectTargetsReq() }
                    assistant.selectTargetsReq.targetsList
                        .single()
                        .targetsList
                        .map { it.targetInstanceId } shouldContainExactly listOf(2)
                    match.reply(1, assistant, selectTargetsResp(listOf(2)))
                    match.reply(1, match.awaitGre(1) { it.hasSelectTargetsReq() }.second, submitTargetsReq())

                    val (_, amount) = match.awaitGre(2) { it.hasNumericInputReq() }
                    val spell = match.inZone(2, huddle, ZoneIds.STACK)
                    val request = amount.numericInputReq
                    match.reply(
                        2,
                        amount,
                        clientMessage(ClientMessageType.NumericInputResp_097b) {
                            numericInputResp = NumericInputResp.newBuilder().setNumericInputValue(help).build()
                        },
                    )

                    match.playUntil({ _, _ -> null }) { _, gre ->
                        gre.hasActionsAvailableReq() && match.inZone(2, huddle, ZoneIds.P1_GRAVEYARD).isNotEmpty()
                    }
                    // The lands may have untapped since, so this looks at every state from the question on.
                    val tapped = { grpId: Int ->
                        match
                            .greHistory(2)
                            .dropWhile { it.msgId != amount.msgId }
                            .flatMap { it.gameStateMessage.gameObjectsList }
                            .filter { it.grpId == grpId && it.isTapped }
                            .distinctBy { it.instanceId }
                            .size
                    }
                    assertSoftly {
                        spell shouldContainExactly listOf(request.sourceId)
                        request.numericInputType shouldBe NumericInputType.ChooseAnyAmount
                        amount.prompt.parametersList
                            .single { it.parameterName == "instruction" }
                            .stringValue shouldBe "Assist: choose how much mana to pay for Huddle Up"
                        (request.minValue to request.maxValue) shouldBe (0 to 2)
                        tapped(forest) shouldBe help
                        tapped(island) shouldBe 3 - help
                    }
                }
            }
        }
    })
