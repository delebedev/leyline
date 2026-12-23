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
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.OptionalActionMessage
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

        test("a counter cost gathers its amount across the sources") {
            val msg =
                GREToClientMessage
                    .newBuilder()
                    .setMsgId(1)
                    .setGameStateId(1)
                    .setType(GREMessageType.PayCostsReq_695e)
                    .apply {
                        payCostsReqBuilder.effectCostReqBuilder.gatherReqBuilder.apply {
                            amountToGather = 4
                            addSourcesBuilder().setSourceId(300).setMaxAmount(3)
                            addSourcesBuilder().setSourceId(361).setMaxAmount(2)
                        }
                    }.build()

            MatchFlowHarness().answer(msg) shouldBe
                SimPromptResponseValue.Decision(SimDecision.GatherCounters(mapOf(300 to 3, 361 to 1)))
        }

        fun optional(
            msgId: Int,
            source: Int = 77,
        ) = GREToClientMessage
            .newBuilder()
            .setType(GREMessageType.OptionalActionMessage_695e)
            .setMsgId(msgId)
            .setGameStateId(msgId)
            .setOptionalActionMessage(OptionalActionMessage.newBuilder().setSourceId(source))
            .build()

        fun choice(
            msgId: Int,
            option: Int = 8,
        ) = GREToClientMessage
            .newBuilder()
            .setType(GREMessageType.SelectNreq)
            .setMsgId(msgId)
            .setGameStateId(msgId)
            .setSelectNReq(
                SelectNReq
                    .newBuilder()
                    .setMinSel(1)
                    .setMaxSel(1)
                    .addIds(option),
            ).build()

        fun repeatedDecision(
            option: Int = 8,
            source: Int = 77,
            progress: Boolean = false,
            repeats: Int = 3,
        ): SimPromptResponseValue {
            val harness = MatchFlowHarness()
            repeat(repeats) { index ->
                harness.allMessages += optional(3 * index + 1)
                harness.allMessages += choice(3 * index + 2, if (index == 2) option else 8)
                val state = GameStateMessage.newBuilder().setGameStateId(index + 1)
                if (progress) state.addDiffDeletedInstanceIds(101)
                harness.allMessages +=
                    GREToClientMessage
                        .newBuilder()
                        .setType(GREMessageType.GameStateMessage_695e)
                        .setGameStateMessage(state)
                        .setMsgId(3 * index + 3)
                        .build()
            }
            return harness.answer(optional(10, source))
        }

        test("decline an optional continuation after three identical selections with no game changes") {
            repeatedDecision() shouldBe SimPromptResponseValue.Decision(SimDecision.OptionalAction(false))
        }

        test("an initial offer, a different source, new choices and changed objects still get a yes") {
            val accept = SimPromptResponseValue.Decision(SimDecision.OptionalAction(true))
            assertSoftly {
                MatchFlowHarness().answer(optional(1)) shouldBe accept
                repeatedDecision(repeats = 2) shouldBe accept
                repeatedDecision(source = 78) shouldBe accept
                repeatedDecision(option = 9) shouldBe accept
                repeatedDecision(progress = true) shouldBe accept
            }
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
