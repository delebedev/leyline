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
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType

/** The probe's judgments, on constructed requests and signal counts. */
class PlayProbeJudgmentTest :
    FunSpec({
        tags(UnitTag)

        test("two plays with one identity are a duplicate offer; plays that differ, passes and floating mana are not") {
            fun action(
                type: ActionType,
                abilityGrpId: Int,
            ) = Action
                .newBuilder()
                .setActionType(type)
                .setInstanceId(124)
                .setGrpId(200010670)
                .setAbilityGrpId(abilityGrpId)
                .build()
            val mana = action(ActionType.ActivateMana, 1005)
            assertSoftly {
                PlayThroughDriver.duplicateOfferKeys(listOf(mana, mana)) shouldBe setOf("ActivateMana ability 1005")
                PlayThroughDriver.duplicateOfferKeys(listOf(mana, action(ActionType.ActivateMana, 1006))).shouldBeEmpty()
                PlayThroughDriver.duplicateOfferKeys(List(2) { action(ActionType.Pass, 0) }).shouldBeEmpty()
                PlayThroughDriver.duplicateOfferKeys(List(2) { action(ActionType.FloatMana, 0) }).shouldBeEmpty()
            }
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
            val asked = { contents: String -> judge.judge(GREMessageType.NumericInputReq_695e, contents, "NumericInputReq") }
            val verdicts = listOf(asked("x=1"), asked("x=1"), judge.windowAnswered().let { asked("x=1") }, asked("x=2"), asked("x=1"))
            verdicts shouldContainExactly listOf(null, null, null, null, null)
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

        test("a stream check violation carries the first message the play caused") {
            val baseline =
                GameSignals(
                    mapOf(Kind.Validation to mapOf("annotation_ordering" to 1)),
                    mapOf("annotation_ordering" to listOf("on the board")),
                )
            val after =
                GameSignals(
                    mapOf(Kind.Validation to mapOf("annotation_ordering" to 2)),
                    mapOf("annotation_ordering" to listOf("on the board", "moved [A]|[B]\n here")),
                )
            after.since(baseline) shouldContainExactly
                listOf(Finding(Step.Game, Kind.Validation, "annotation_ordering: moved [A]/[B] here"))
        }
    })
