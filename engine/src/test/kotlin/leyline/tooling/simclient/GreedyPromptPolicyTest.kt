package leyline.tooling.simclient

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import leyline.copilot.SimDecision
import leyline.testkit.MatchFlowHarness
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.ParameterType
import wotc.mtgo.gre.external.messaging.Messages.Prompt
import wotc.mtgo.gre.external.messaging.Messages.PromptParameter
import wotc.mtgo.gre.external.messaging.Messages.StringInputReq

class GreedyPromptPolicyTest :
    FunSpec({
        tags(UnitTag)

        fun cardNamePrompt(
            msgId: Int,
            rejected: Boolean,
        ): GREToClientMessage {
            val prompt = Prompt.newBuilder()
            if (rejected) {
                prompt.addParameters(
                    PromptParameter
                        .newBuilder()
                        .setParameterName("validationError")
                        .setType(ParameterType.NonLocalizedString)
                        .setStringValue("Enter a valid card name allowed by this effect."),
                )
            }
            return GREToClientMessage
                .newBuilder()
                .setMsgId(msgId)
                .setGameStateId(msgId)
                .setType(GREMessageType.StringInputReq_695e)
                .setStringInputReq(StringInputReq.newBuilder().setSourceId(7))
                .setPrompt(prompt)
                .build()
        }

        test("card-name prompt names the next candidate after a rejected name and restarts on a new prompt") {
            val harness = MatchFlowHarness()
            val policy = GreedyPromptPolicy(harness)

            fun answer(msg: GREToClientMessage): SimPromptResponseValue {
                harness.allMessages += msg
                val prompt = SimPromptLedger(harness).activePrompt()!!
                return policy.respondToPrompt(prompt, ActionAttemptLedger { 1 }).value
            }

            assertSoftly {
                answer(cardNamePrompt(1, rejected = false)) shouldBe SimPromptResponseValue.Decision(SimDecision.CardName("Grizzly Bears"))
                answer(cardNamePrompt(2, rejected = true)) shouldBe SimPromptResponseValue.Decision(SimDecision.CardName("Plains"))
                answer(cardNamePrompt(3, rejected = false)) shouldBe SimPromptResponseValue.Decision(SimDecision.CardName("Grizzly Bears"))
            }
        }
    })
