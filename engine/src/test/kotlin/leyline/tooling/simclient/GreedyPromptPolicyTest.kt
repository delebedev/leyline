package leyline.tooling.simclient

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import leyline.bridge.types.StaticChoiceIds
import leyline.copilot.DefaultDecisions
import leyline.copilot.SimDecision
import leyline.testkit.MatchFlowHarness
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.ParameterType
import wotc.mtgo.gre.external.messaging.Messages.Prompt
import wotc.mtgo.gre.external.messaging.Messages.PromptParameter
import wotc.mtgo.gre.external.messaging.Messages.SelectNReq
import wotc.mtgo.gre.external.messaging.Messages.SelectionListType
import wotc.mtgo.gre.external.messaging.Messages.StaticList
import wotc.mtgo.gre.external.messaging.Messages.StringInputReq

class GreedyPromptPolicyTest :
    FunSpec({
        tags(UnitTag)

        fun cardNamePrompt(
            msgId: Int,
            sourceId: Int,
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
                .setStringInputReq(StringInputReq.newBuilder().setSourceId(sourceId))
                .setPrompt(prompt)
                .build()
        }

        fun MatchFlowHarness.answer(msg: GREToClientMessage): SimPromptResponseValue {
            allMessages += msg
            val prompt = SimPromptLedger(this).activePrompt()!!
            return GreedyPromptPolicy(this).respondToPrompt(prompt, ActionAttemptLedger { 1 }).value
        }

        fun named(name: String) = SimPromptResponseValue.Decision(SimDecision.CardName(name))

        test("each rejected card-name prompt for a source names the next candidate") {
            val harness = MatchFlowHarness()

            assertSoftly {
                harness.answer(cardNamePrompt(1, sourceId = 7, rejected = false)) shouldBe named("Grizzly Bears")
                harness.answer(cardNamePrompt(2, sourceId = 7, rejected = true)) shouldBe named("Plains")
                harness.answer(cardNamePrompt(3, sourceId = 7, rejected = true)) shouldBe named("Lightning Bolt")
                harness.answer(cardNamePrompt(4, sourceId = 8, rejected = false)) shouldBe named("Grizzly Bears")
            }
        }

        test("a card-name source that rejects every candidate fails instead of repeating names") {
            val harness = MatchFlowHarness()
            harness.allMessages += cardNamePrompt(1, sourceId = 7, rejected = false)
            DefaultDecisions.CARD_NAME_CANDIDATES.indices.drop(1).forEach {
                harness.allMessages +=
                    cardNamePrompt(it + 1, 7, rejected = true)
            }

            shouldThrow<IllegalStateException> {
                harness.answer(cardNamePrompt(DefaultDecisions.CARD_NAME_CANDIDATES.size + 1, sourceId = 7, rejected = true))
            }
        }

        test("an answered card-name prompt is not answered again after the re-ask") {
            val harness = MatchFlowHarness()
            val ledger = SimPromptLedger(harness)
            harness.allMessages += cardNamePrompt(1, sourceId = 7, rejected = false)
            ledger.markHandled(1)
            harness.allMessages += cardNamePrompt(2, sourceId = 7, rejected = true)

            assertSoftly {
                ledger.activePrompt()?.msgId shouldBe 2
                ledger.markHandled(2)
                ledger.activePrompt() shouldBe null
            }
        }

        test("a single pick from a static odd-or-even list sent without ids takes the list's default") {
            val harness = MatchFlowHarness()
            val msg =
                GREToClientMessage
                    .newBuilder()
                    .setMsgId(1)
                    .setGameStateId(1)
                    .setType(GREMessageType.SelectNreq)
                    .setSelectNReq(
                        SelectNReq
                            .newBuilder()
                            .setListType(SelectionListType.Static)
                            .setStaticList(StaticList.Parities)
                            .setMinSel(1)
                            .setMaxSel(1),
                    ).build()
            harness.answer(msg) shouldBe
                SimPromptResponseValue.Decision(SimDecision.SelectN(listOfNotNull(StaticChoiceIds.parityIdForName("even"))))
        }
    })
