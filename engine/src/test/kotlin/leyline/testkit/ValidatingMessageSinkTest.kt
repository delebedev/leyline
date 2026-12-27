package leyline.testkit

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldExist
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import leyline.UnitTag
import leyline.bridge.types.SeatId
import leyline.game.annotations.AnnotationBuilder
import leyline.game.bundle.InvariantCheck
import leyline.game.bundle.InvariantSelection
import leyline.game.codes.DetailKeys
import leyline.game.iid
import leyline.game.mapping.ZoneIds
import leyline.infra.ListMessageSink
import leyline.tooling.headless.StackTargetSubmissionCheck
import wotc.mtgo.gre.external.messaging.Messages.*
import wotc.mtgo.gre.external.messaging.Messages.Target

/**
 * Unit tests for [ValidatingMessageSink].
 *
 * Hand-built proto messages that trigger each invariant violation.
 * No engine boot required.
 */
class ValidatingMessageSinkTest :
    FunSpec({

        tags(UnitTag)

        // --- Helpers ---

        fun gre(
            msgId: Int = 1,
            gsId: Int = 0,
            configure: GREToClientMessage.Builder.() -> Unit = {},
        ): GREToClientMessage =
            GREToClientMessage
                .newBuilder()
                .setType(GREMessageType.GameStateMessage_695e)
                .setMsgId(msgId)
                .setGameStateId(gsId)
                .apply(configure)
                .build()

        fun gsm(
            gsId: Int,
            prevGsId: Int = 0,
            type: GameStateType = GameStateType.Diff,
            pendingMessageCount: Int = 0,
            update: GameStateUpdate = GameStateUpdate.None_a0c7,
            annotations: List<AnnotationInfo> = emptyList(),
        ): GameStateMessage =
            GameStateMessage
                .newBuilder()
                .setGameStateId(gsId)
                .setPrevGameStateId(prevGsId)
                .setType(type)
                .setPendingMessageCount(pendingMessageCount)
                .setUpdate(update)
                .addAllAnnotations(annotations)
                .build()

        fun annotation(
            id: Int,
            type: AnnotationType = AnnotationType.None_af5a,
        ): AnnotationInfo =
            AnnotationInfo
                .newBuilder()
                .setId(id)
                .addType(type)
                .build()

        fun intDetail(
            key: String,
            value: Int,
        ): KeyValuePairInfo =
            KeyValuePairInfo
                .newBuilder()
                .setKey(key)
                .setType(KeyValuePairValueType.Int32)
                .addValueInt32(value)
                .build()

        fun lenientSink() = ValidatingMessageSink(strict = false)

        fun strictSink() = ValidatingMessageSink(strict = true)

        fun selectedSink(selection: InvariantSelection) = ValidatingMessageSink(strict = false, selection = selection)

        fun focusedSink(
            reason: String,
            vararg checks: InvariantCheck,
        ) = selectedSink(InvariantSelection.only(reason, *checks))

        fun stackTargetPackets(
            rowTarget: Int,
            rowOwner: Int = 102,
        ): List<GREToClientMessage> {
            val stack =
                ZoneInfo
                    .newBuilder()
                    .setZoneId(ZoneIds.STACK)
                    .setType(ZoneType.Stack)
                    .addAllObjectInstanceIds(listOf(100, 101, 102))
            val target = Target.newBuilder().setTargetInstanceId(100).setLegalAction(SelectAction.Unselect)
            val group =
                TargetSelection
                    .newBuilder()
                    .setTargetIdx(1)
                    .setSelectedTargets(1)
                    .setPrompt(Prompt.newBuilder().setPromptId(10))
                    .addTargets(target)
            val req = SelectTargetsReq.newBuilder().setSourceId(102).addTargets(group)
            val row =
                annotation(20, AnnotationType.TargetSpec)
                    .toBuilder()
                    .setAffectorId(rowOwner)
                    .addAffectedIds(rowTarget)
                    .addDetails(intDetail(DetailKeys.INDEX, 1))
                    .addDetails(intDetail(DetailKeys.PROMPT_ID, 10))
            val submitted = AnnotationBuilder.playerSubmittedTargets(102.iid, SeatId(1))
            return listOf(
                gre(msgId = 1, gsId = 1) {
                    addSystemSeatIds(1)
                    setGameStateMessage(gsm(1, type = GameStateType.Full).toBuilder().addZones(stack))
                },
                gre(msgId = 2, gsId = 1) {
                    type = GREMessageType.SelectTargetsReq_695e
                    addSystemSeatIds(1)
                    setSelectTargetsReq(req)
                },
                gre(msgId = 3, gsId = 2) {
                    addSystemSeatIds(1)
                    setGameStateMessage(gsm(2, prevGsId = 1).toBuilder().addPersistentAnnotations(row))
                },
                gre(msgId = 4, gsId = 3) {
                    addSystemSeatIds(1)
                    setGameStateMessage(gsm(3, prevGsId = 2, annotations = listOf(submitted)))
                },
            )
        }

        test("a row published before the submission marker preserves the selected stack target") {
            // protocol: SelectTargetsReq.echo, TargetSpec.request-group
            val check = StackTargetSubmissionCheck()
            val sink = ValidatingMessageSink(strict = false, stackTargets = check)
            sink.send(stackTargetPackets(rowTarget = 100))
            check.submissionsChecked shouldBe 1
            sink.messagesByCheck["stack_target_submission"].orEmpty().shouldBeEmpty()
        }

        test("a row pointing to a different live stack target does not satisfy the submission") {
            val check = StackTargetSubmissionCheck()
            val sink = ValidatingMessageSink(strict = false, stackTargets = check)
            sink.send(stackTargetPackets(rowTarget = 101))
            check.submissionsChecked shouldBe 1
            sink.messagesByCheck.getValue("stack_target_submission").single() shouldContain "[(20, [101])]"
        }

        test("a row published on the wrong owner before the marker is reported immediately") {
            val check = StackTargetSubmissionCheck()
            val sink = ValidatingMessageSink(strict = false, stackTargets = check)
            sink.send(stackTargetPackets(rowTarget = 100, rowOwner = 150).dropLast(1))
            check.submissionsChecked shouldBe 0
            sink.messagesByCheck.getValue("stack_target_submission").single() shouldContain "non-stack owner 150"
        }

        test("default strict sink rejects persistent packet conflicts") {
            // protocol: Messages.persistent-id-once
            val row = annotation(42, AnnotationType.DamagedThisTurn)
            val malformed =
                listOf(
                    gsm(1, type = GameStateType.Full).toBuilder().addAllPersistentAnnotations(listOf(row, row)).build(),
                    gsm(1, type = GameStateType.Full).toBuilder().addAllDiffDeletedPersistentAnnotationIds(listOf(42, 42)).build(),
                    gsm(1, type = GameStateType.Full)
                        .toBuilder()
                        .addPersistentAnnotations(row)
                        .addDiffDeletedPersistentAnnotationIds(42)
                        .build(),
                )
            for (packet in malformed) {
                shouldThrow<AssertionError> {
                    strictSink().send(listOf(greMessage(msgId = 1, gsm = packet)))
                }.message shouldContain "id=42"
            }
        }

        test("default strict sink rejects a mismatched ordinary spell identity pair") {
            val pair =
                annotation(1, AnnotationType.ObjectIdChanged)
                    .toBuilder()
                    .addDetails(intDetail(DetailKeys.ORIG_ID, 100))
                    .addDetails(intDetail(DetailKeys.NEW_ID, 200))
                    .build()
            val transfer =
                annotation(2, AnnotationType.ZoneTransfer_af5a)
                    .toBuilder()
                    .addAffectedIds(201)
                    .addDetails(intDetail(DetailKeys.ZONE_SRC, ZoneIds.P1_HAND))
                    .addDetails(intDetail(DetailKeys.ZONE_DEST, ZoneIds.STACK))
                    .addDetails(KeyValuePairInfo.newBuilder().setKey(DetailKeys.CATEGORY).addValueString("CastSpell"))
                    .build()
            val packet =
                gsm(1, type = GameStateType.Full, annotations = listOf(pair, transfer))
                    .toBuilder()
                    .addZones(ZoneInfo.newBuilder().setZoneId(ZoneIds.P1_HAND).setType(ZoneType.Hand))
                    .addZones(ZoneInfo.newBuilder().setZoneId(ZoneIds.STACK).setType(ZoneType.Stack))
                    .build()
            shouldThrow<AssertionError> {
                strictSink().send(listOf(greMessage(msgId = 1, gsm = packet)))
            }.message shouldContain "requires one ObjectIdChanged pair"
        }

        // --- Positive: clean stream ---

        test("Clean message stream produces no violations") {
            val sink = lenientSink()

            val gsm1 = gsm(gsId = 1, type = GameStateType.Full, annotations = listOf(annotation(1)))
            val gsm2 = gsm(gsId = 2, prevGsId = 1, annotations = listOf(annotation(1), annotation(2)))
            val gsm3 = gsm(gsId = 3, prevGsId = 2)

            sink.send(listOf(greMessage(msgId = 1, gsm = gsm1)))
            sink.send(listOf(greMessage(msgId = 2, gsm = gsm2)))
            sink.send(listOf(greMessage(msgId = 3, gsm = gsm3)))

            assertSoftly {
                sink.violations.shouldBeEmpty()
                sink.messages.size shouldBe 3
                sink.assertClean()
            }
        }

        // --- msgId uniqueness ---

        test("Detects a msgId repeated by a later message") {
            // protocol: Messages.msgid-unique
            val sink = lenientSink()

            sink.send(listOf(greMessage(msgId = 16, gsm = gsm(gsId = 11, type = GameStateType.Full))))
            sink.send(listOf(gre(msgId = 17, gsId = 11) { setType(GREMessageType.TimerStateMessage_695e).addSystemSeatIds(1) }))
            sink.send(listOf(gre(msgId = 16, gsId = 11) { setType(GREMessageType.SetSettingsResp_695e).addSystemSeatIds(1) }))

            assertSoftly {
                sink.violationsByCheck[InvariantCheck.MsgIdUnique.id] shouldBe 1
                sink.violations.single() shouldContain "Duplicate msgId 16: SetSettingsResp_695e repeats GameStateMessage_695e"
            }
        }

        test("Accepts msgIds that skip values or arrive below an earlier one, and messages without one") {
            // protocol: Messages.msgid-unique
            val sink = lenientSink()

            sink.send(listOf(greMessage(msgId = 2, gsm = gsm(gsId = 1, type = GameStateType.Full))))
            sink.send(listOf(gre(msgId = 7, gsId = 1) { setType(GREMessageType.TimerStateMessage_695e) }))
            sink.send(listOf(greMessage(msgId = 5, gsm = gsm(gsId = 2, prevGsId = 1))))
            sink.send(listOf(gre(msgId = 0, gsId = 2) { setType(GREMessageType.Uimessage_aa0d) }))
            sink.send(listOf(gre(msgId = 0, gsId = 2) { setType(GREMessageType.Uimessage_aa0d) }))

            sink.violations.shouldBeEmpty()
        }

        test("Checks msgId uniqueness per seat") {
            // protocol: Messages.msgid-unique
            val sink = lenientSink()

            sink.send(listOf(gre(msgId = 3, gsId = 1) { setType(GREMessageType.DieRollResultsResp_695e).addSystemSeatIds(1) }))
            sink.send(listOf(gre(msgId = 3, gsId = 1) { setType(GREMessageType.DieRollResultsResp_695e).addSystemSeatIds(2) }))
            sink.send(listOf(gre(msgId = 3, gsId = 1) { setType(GREMessageType.TimerStateMessage_695e).addSystemSeatIds(1) }))

            assertSoftly {
                sink.violationsByCheck[InvariantCheck.MsgIdUnique.id] shouldBe 1
                sink.violations.single() shouldContain "(seat 1)"
            }
        }

        // --- gsId monotonicity ---

        test("Detects non-monotonic gsId") {
            // protocol: Messages.gsid-advances
            val sink = lenientSink()

            val gsm1 = gsm(gsId = 5, type = GameStateType.Full)
            val gsm2 = gsm(gsId = 3, prevGsId = 5) // violation: 3 < 5

            sink.send(listOf(greMessage(msgId = 1, gsm = gsm1)))
            sink.send(listOf(greMessage(msgId = 2, gsm = gsm2)))

            sink.violations shouldBe listOf("gsId=3 gsId not monotonic: got 3, expected > 5")
        }

        test("Detects a GSM without a gsId") {
            // protocol: Messages.gsid-advances
            val sink = lenientSink()

            sink.send(listOf(greMessage(msgId = 1, gsm = gsm(gsId = 5, type = GameStateType.Full))))
            sink.send(listOf(greMessage(msgId = 2, gsm = gsm(gsId = 0))))

            sink.violations shouldBe listOf("gsId=0 gsId not monotonic: got 0, expected > 5")
        }

        test("Detects a repeated gsId") {
            // protocol: Messages.gsid-advances
            val sink = lenientSink()

            sink.send(listOf(greMessage(msgId = 1, gsm = gsm(gsId = 5, type = GameStateType.Full))))
            sink.send(listOf(greMessage(msgId = 2, gsm = gsm(gsId = 5))))

            sink.violationsByCheck[InvariantCheck.GsIdUnique.id] shouldBe 1
        }

        test("Lenient validation records violations by check") {
            val sink = lenientSink()

            sink.send(listOf(greMessage(msgId = 1, gsm = gsm(gsId = 5, type = GameStateType.Full))))
            sink.send(listOf(greMessage(msgId = 2, gsm = gsm(gsId = 3))))

            sink.violationsByCheck[InvariantCheck.GsIdMonotonicity.id] shouldBe 1
        }

        test("gsId monotonicity throws in strict mode") {
            val sink = strictSink()
            val gsm1 = gsm(gsId = 5, type = GameStateType.Full)

            sink.send(listOf(greMessage(msgId = 1, gsm = gsm1)))

            shouldThrow<AssertionError> {
                sink.send(listOf(greMessage(msgId = 2, gsm = gsm(gsId = 3))))
            }.message shouldContain "gsId not monotonic"
        }

        test("Selection can relax one protocol fact while preserving others") {
            val sink =
                selectedSink(
                    InvariantSelection.protocolFactsExcept(
                        "exercise partial validation selection",
                        InvariantCheck.GsIdNoSelfRef,
                    ),
                )

            val gsm1 = gsm(gsId = 1, type = GameStateType.Full)
            val gsm2 = gsm(gsId = 2, prevGsId = 2)
            val gsm3 = gsm(gsId = 1, prevGsId = 2)

            sink.send(listOf(greMessage(msgId = 1, gsm = gsm1)))
            sink.send(listOf(greMessage(msgId = 2, gsm = gsm2)))
            sink.send(listOf(greMessage(msgId = 3, gsm = gsm3)))

            sink.violations.none { "Self-referential gsId" in it } shouldBe true
            sink.violations.shouldExist { "gsId not monotonic" in it }
        }

        // --- No self-referential gsId ---

        test("Detects self-referential gsId == prevGsId") {
            // protocol: Messages.gsid-advances
            val sink = lenientSink()

            // Seed gsId=5 first so monotonicity passes
            val seed = gsm(gsId = 5, type = GameStateType.Full)
            sink.send(listOf(greMessage(msgId = 1, gsm = seed)))

            val bad = gsm(gsId = 7, prevGsId = 7) // violation: self-ref
            sink.send(listOf(greMessage(msgId = 2, gsm = bad)))

            sink.violationsByCheck[InvariantCheck.GsIdNoSelfRef.id] shouldBe 1
            sink.violations.shouldExist { "Self-referential gsId" in it }
        }

        // --- Delegation ---

        test("Messages are captured in inner sink") {
            val inner = ListMessageSink()
            val sink = ValidatingMessageSink(inner, strict = false)

            val msg = gre(msgId = 1)
            sink.send(listOf(msg))

            assertSoftly {
                inner.messages.size shouldBe 1
                inner.messages[0] shouldBe msg
                sink.messages.size shouldBe 1
            }
        }

        test("sendRaw delegates to inner sink") {
            val sink = lenientSink()
            val raw = MatchServiceToClientMessage.newBuilder().setRequestId(42).build()

            sink.sendRaw(raw)

            sink.rawMessages.size shouldBe 1
            sink.rawMessages[0].requestId shouldBe 42
        }

        test("clear delegates to inner sink") {
            val sink = lenientSink()
            sink.send(listOf(gre(msgId = 1)))
            sink.sendRaw(MatchServiceToClientMessage.getDefaultInstance())

            sink.clear()

            sink.messages.shouldBeEmpty()
            sink.rawMessages.shouldBeEmpty()
        }

        // --- assertClean ---

        test("assertClean throws when violations exist") {
            val sink = lenientSink()

            // Force a violation
            sink.send(listOf(greMessage(msgId = 1, gsm = gsm(gsId = 5))))
            sink.send(listOf(greMessage(msgId = 2, gsm = gsm(gsId = 3))))

            shouldThrow<AssertionError> {
                sink.assertClean()
            }.message!!.lowercase() shouldContain "violation"
        }

        // --- annotation ordering ---

        test("Detects ObjectIdChanged after annotation referencing its newId") {
            // protocol: AnnotationOrdering.identity-first
            val sink = focusedSink("annotation ordering check", InvariantCheck.AnnotationOrdering)

            val zt =
                AnnotationInfo
                    .newBuilder()
                    .setId(1)
                    .addType(AnnotationType.ZoneTransfer_af5a)
                    .addAffectedIds(200) // references newId=200
                    .build()
            val oic =
                AnnotationInfo
                    .newBuilder()
                    .setId(2)
                    .addType(AnnotationType.ObjectIdChanged)
                    .addAffectedIds(100) // origId
                    .addDetails(
                        KeyValuePairInfo
                            .newBuilder()
                            .setKey("new_id")
                            .addValueInt32(200),
                    ).build()

            // Wrong order: ZT before OIC
            val badGsm = gsm(gsId = 1, type = GameStateType.Full, annotations = listOf(zt, oic))
            sink.send(listOf(greMessage(msgId = 1, gsm = badGsm)))

            sink.violationsByCheck[InvariantCheck.AnnotationOrdering.id] shouldBe 2
            sink.violations.shouldExist { "annotation ordering violation" in it }
        }

        test("strict sink fails a frame whose ordering rules form a cycle, naming the rules and the frame's types") {
            val created =
                AnnotationBuilder
                    .abilityInstanceCreated(501.iid, 500.iid, 31)
                    .toBuilder()
                    .setId(1)
                    .build()
            val duplicate = created.toBuilder().setId(2).build()
            val frame = gsm(gsId = 1, type = GameStateType.Full, annotations = listOf(created, duplicate))

            val sink =
                ValidatingMessageSink(
                    strict = true,
                    selection = InvariantSelection.only("annotation ordering check", InvariantCheck.AnnotationOrdering),
                )

            val failure = shouldThrow<AssertionError> { sink.send(listOf(greMessage(msgId = 1, gsm = frame))) }

            failure.message shouldContain
                "rules ability_creation_first form a cycle over rows 0, 1 of frame [0:AbilityInstanceCreated, 1:AbilityInstanceCreated]"
        }

        test("No violation when ObjectIdChanged precedes referencing annotation") {
            val sink = focusedSink("annotation ordering check", InvariantCheck.AnnotationOrdering)

            val oic =
                AnnotationInfo
                    .newBuilder()
                    .setId(1)
                    .addType(AnnotationType.ObjectIdChanged)
                    .addAffectedIds(100)
                    .addDetails(
                        KeyValuePairInfo
                            .newBuilder()
                            .setKey("new_id")
                            .addValueInt32(200),
                    ).build()
            val zt =
                AnnotationInfo
                    .newBuilder()
                    .setId(2)
                    .addType(AnnotationType.ZoneTransfer_af5a)
                    .addAffectedIds(200)
                    .build()

            val obj200 = GameObjectInfo.newBuilder().setInstanceId(200).build()
            val goodGsm =
                GameStateMessage
                    .newBuilder()
                    .setGameStateId(1)
                    .setType(GameStateType.Full)
                    .addAllAnnotations(listOf(oic, zt))
                    .addGameObjects(obj200)
                    .build()
            sink.send(listOf(greMessage(msgId = 1, gsm = goodGsm)))

            sink.violations.shouldBeEmpty()
        }

        // --- seedFull ---

        test("seedFull populates gsId tracking so subsequent diffs validate correctly") {
            val sink = lenientSink()

            val fullGsm = gsm(gsId = 10, type = GameStateType.Full)
            sink.seedFull(fullGsm)

            // Diff referencing prevGsId=10 should be fine
            val diffGsm = gsm(gsId = 11, prevGsId = 10)
            sink.send(listOf(greMessage(msgId = 1, gsm = diffGsm)))

            sink.violations.shouldBeEmpty()
        }
    })
