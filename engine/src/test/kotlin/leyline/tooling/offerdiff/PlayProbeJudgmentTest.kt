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
import wotc.mtgo.gre.external.messaging.Messages.GameObjectInfo
import wotc.mtgo.gre.external.messaging.Messages.ManaInfo
import wotc.mtgo.gre.external.messaging.Messages.PlayerInfo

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

        test("a zero-output mana ability must newly tap the offered source") {
            val mana =
                Action
                    .newBuilder()
                    .setActionType(ActionType.ActivateMana)
                    .setInstanceId(124)
                    .build()
            val source = GameObjectInfo.newBuilder().setInstanceId(mana.instanceId).build()
            val other = GameObjectInfo.newBuilder().setInstanceId(125).build()
            val before = ClientView(mapOf(source.instanceId to source, other.instanceId to other), emptyMap(), emptyMap())
            val tappedSource = before.copy(objects = before.objects + (source.instanceId to source.toBuilder().setIsTapped(true).build()))
            val tappedOther = before.copy(objects = before.objects + (other.instanceId to other.toBuilder().setIsTapped(true).build()))
            val noTap = PlayThroughDriver.Failure(Kind.NoChange, "source did not tap")
            assertSoftly {
                PlayThroughDriver.noChange(mana, true, before, tappedSource, expectsTapOnly = true).shouldBeNull()
                PlayThroughDriver.noChange(mana, true, before, tappedOther, expectsTapOnly = true) shouldBe noTap
                PlayThroughDriver.noChange(mana, true, tappedSource, tappedSource, expectsTapOnly = true) shouldBe noTap
            }
        }

        test("a mana ability expected to produce mana still fails if it only taps the source") {
            val mana =
                Action
                    .newBuilder()
                    .setActionType(ActionType.ActivateMana)
                    .setInstanceId(124)
                    .build()
            val source = GameObjectInfo.newBuilder().setInstanceId(mana.instanceId).build()
            val before = ClientView(mapOf(source.instanceId to source), emptyMap(), emptyMap())
            val tappedSource = before.copy(objects = mapOf(source.instanceId to source.toBuilder().setIsTapped(true).build()))
            val player =
                PlayerInfo
                    .newBuilder()
                    .setSystemSeatNumber(1)
                    .addManaPool(ManaInfo.newBuilder().setCount(1))
                    .build()
            val producedMana = tappedSource.copy(players = mapOf(player.systemSeatNumber to player))
            assertSoftly {
                PlayThroughDriver.noChange(mana, true, before, tappedSource, expectsTapOnly = false) shouldBe
                    PlayThroughDriver.Failure(Kind.NoChange, "no mana")
                PlayThroughDriver.noChange(mana, true, before, producedMana, expectsTapOnly = false).shouldBeNull()
                PlayThroughDriver.noChange(mana, true, before, producedMana, expectsTapOnly = true) shouldBe
                    PlayThroughDriver.Failure(Kind.NoChange, "unexpected mana")
            }
        }

        test("a request of a family with no request-only answer is unanswerable") {
            RequestJudge().judge(GREMessageType.SelectNgroupReq, "a", "SelectNgroupReq") shouldBe
                PlayThroughDriver.Failure(Kind.Unanswerable, "SelectNgroupReq")
        }

        test("a request asked again unchanged straight after its answer is rejected on its ninth asking") {
            val judge = RequestJudge()
            val verdicts = List(9) { judge.judge(GREMessageType.SelectNreq, "same", "SelectNreq") }
            assertSoftly {
                verdicts.take(8).forEach { it.shouldBeNull() }
                verdicts.last() shouldBe PlayThroughDriver.Failure(Kind.Rejected, "SelectNreq")
            }
        }

        test("a yes/no request is accepted three times in a step, then declined, and asked again after that it is repeated") {
            val judge = RequestJudge()
            val optional = GREMessageType.OptionalActionMessage_695e
            val accepted = List(4) { judge.judge(optional, "copy?", "OptionalActionMessage").shouldBeNull().let { judge.accepts("copy?") } }
            val again = judge.judge(optional, "copy?", "OptionalActionMessage")
            judge.stepStarted()
            assertSoftly {
                accepted shouldContainExactly listOf(true, true, true, false)
                again shouldBe PlayThroughDriver.Failure(Kind.Repeated, "OptionalActionMessage")
                judge.judge(optional, "copy?", "OptionalActionMessage").shouldBeNull()
                judge.accepts("copy?") shouldBe true
            }
        }

        test("yes/no requests whose contents differ are declined once the step accepted twelve") {
            val judge = RequestJudge()
            List(12) { judge.accepts("copy $it") }.all { it } shouldBe true
            judge.accepts("copy 12") shouldBe false
        }

        test("a request with other contents, or one after a priority window, starts the count over") {
            // Rejected on the third unchanged asking, so only a missing reset reaches it.
            val judge = RequestJudge(maxRepeats = 2)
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
