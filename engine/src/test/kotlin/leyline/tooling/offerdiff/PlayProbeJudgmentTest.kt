package leyline.tooling.offerdiff

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import leyline.tooling.offerdiff.CardPoolPlayProbe.Finding
import leyline.tooling.offerdiff.CardPoolPlayProbe.Kind
import leyline.tooling.offerdiff.CardPoolPlayProbe.Step
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType

/** The probe's judgments, on constructed requests and signal counts. */
class PlayProbeJudgmentTest :
    FunSpec({
        tags(UnitTag)

        test("the answerable families are the ones the greedy policy answers from the request") {
            PlayThroughDriver.ANSWERABLE shouldBe
                setOf(
                    GREMessageType.SelectTargetsReq_695e,
                    GREMessageType.SelectNreq,
                    GREMessageType.OrderReq_695e,
                    GREMessageType.DistributionReq_695e,
                    GREMessageType.SearchReq_695e,
                    GREMessageType.SearchFromGroupsReq_695e,
                    GREMessageType.SelectReplacementReq_695e,
                    GREMessageType.PayCostsReq_695e,
                    GREMessageType.GroupReq_695e,
                    GREMessageType.CastingTimeOptionsReq_695e,
                    GREMessageType.OptionalActionMessage_695e,
                    GREMessageType.NumericInputReq_695e,
                    GREMessageType.StringInputReq_695e,
                    GREMessageType.AssignDamageReq_695e,
                )
        }

        test("a request of a family with no request-only answer is unanswerable") {
            RequestJudge().judge(GREMessageType.SelectNgroupReq, "a", "SelectNgroupReq") shouldBe
                PlayThroughDriver.Failure(Kind.Unanswerable, "SelectNgroupReq")
        }

        test("a request asked again unchanged straight after its answer is rejected on its third asking") {
            val judge = RequestJudge()
            assertSoftly {
                judge.judge(GREMessageType.SelectNreq, "same", "SelectNreq").shouldBeNull()
                judge.judge(GREMessageType.SelectNreq, "same", "SelectNreq").shouldBeNull()
                judge.judge(GREMessageType.SelectNreq, "same", "SelectNreq") shouldBe
                    PlayThroughDriver.Failure(Kind.Rejected, "SelectNreq")
            }
        }

        test("a request with other contents, or one after a priority window, starts the count over") {
            val judge = RequestJudge()
            judge.judge(GREMessageType.NumericInputReq_695e, "x=1", "NumericInputReq").shouldBeNull()
            judge.judge(GREMessageType.NumericInputReq_695e, "x=1", "NumericInputReq").shouldBeNull()
            judge.windowAnswered()
            judge.judge(GREMessageType.NumericInputReq_695e, "x=1", "NumericInputReq").shouldBeNull()
            judge.judge(GREMessageType.NumericInputReq_695e, "x=2", "NumericInputReq").shouldBeNull()
            judge.judge(GREMessageType.NumericInputReq_695e, "x=1", "NumericInputReq").shouldBeNull()
        }

        test("a signal fails a play when its count grows after the first window, even when the key was already there") {
            val baseline =
                GameSignals(
                    mapOf(
                        Kind.UnnamedDefaultAnswer to mapOf("ChooseTypeEffect | choose_type | Generic" to 1),
                        Kind.OfferAfterPlay to mapOf("Bears Hand ProjectionDrop" to 1),
                    ),
                )
            val after =
                GameSignals(
                    mapOf(
                        Kind.UnnamedDefaultAnswer to mapOf("ChooseTypeEffect | choose_type | Generic" to 2),
                        Kind.OfferAfterPlay to mapOf("Bears Hand ProjectionDrop" to 1),
                        Kind.Validation to mapOf("zone-transfer" to 1),
                    ),
                )
            after.since(baseline) shouldContainExactly
                listOf(
                    Finding(Step.Game, Kind.Validation, "zone-transfer"),
                    Finding(Step.Game, Kind.UnnamedDefaultAnswer, "ChooseTypeEffect | choose_type | Generic"),
                )
        }

        test("signals that did not grow fail nothing") {
            val board = GameSignals(mapOf(Kind.PromptOptionGap to mapOf("gap" to 3)))
            board.since(board).shouldBeEmpty()
        }
    })
