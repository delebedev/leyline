package leyline.copilot

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import leyline.UnitTag
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.ActionsAvailableReq
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage

/** Answers nobody chose for the opening-hand actions request take the battlefield puts and decline the rest. */
class OpeningHandDecisionsTest :
    FunSpec({
        tags(UnitTag)

        test("an opening-hand actions request takes the default put, or passes when none is left") {
            val put =
                Action
                    .newBuilder()
                    .setActionType(ActionType.OpeningHandAction)
                    .setInstanceId(100)
                    .setAbilityGrpId(175903)
                    .build()
            val reveal =
                Action
                    .newBuilder()
                    .setActionType(ActionType.OpeningHandAction)
                    .setInstanceId(101)
                    .setAbilityGrpId(7)
                    .build()
            val pass = Action.newBuilder().setActionType(ActionType.Pass).build()
            val prompt =
                GREToClientMessage
                    .newBuilder()
                    .setType(GREMessageType.ActionsAvailableReq_695e)
                    .setActionsAvailableReq(
                        ActionsAvailableReq
                            .newBuilder()
                            .addActions(put)
                            .addActions(reveal)
                            .addActions(pass),
                    ).build()

            fun answer(default: Action?) =
                PromptDecisionAdvisor(ForgeAiPolicy({ error("unused") }, leyline.bridge.types.SeatId(1))) { default }
                    .decide(prompt)
                    .shouldBeInstanceOf<PromptDecisionResult.Chosen>()
                    .decision
            assertSoftly {
                answer(put) shouldBe SimDecision.PerformAction(put)
                answer(null) shouldBe SimDecision.PassPriority
                // The request alone does not say which action is a put, so a blind consult leaves it to the server default.
                BlindDecisions.decide(prompt) shouldBe null
            }
        }
    })
