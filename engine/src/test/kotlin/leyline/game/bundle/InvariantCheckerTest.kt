package leyline.game.bundle

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import leyline.UnitTag
import leyline.bridge.types.InstanceId
import leyline.bridge.types.SeatId
import leyline.game.annotations.AnnotationBuilder
import leyline.game.codes.DetailKeys
import leyline.game.mapping.ZoneIds
import leyline.game.sid
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.GameStateType
import wotc.mtgo.gre.external.messaging.Messages.GameStateUpdate
import wotc.mtgo.gre.external.messaging.Messages.KeyValuePairInfo
import wotc.mtgo.gre.external.messaging.Messages.KeyValuePairValueType
import wotc.mtgo.gre.external.messaging.Messages.Phase
import wotc.mtgo.gre.external.messaging.Messages.Step
import wotc.mtgo.gre.external.messaging.Messages.TurnInfo

/** Unit tests for single [InvariantChecker] checks, each selected with [InvariantSelection.only]. */
class InvariantCheckerTest :
    FunSpec({

        tags(UnitTag)

        // --- Helpers (copied locally; small and self-contained) ---

        fun annotation(
            id: Int,
            type: AnnotationType,
        ): AnnotationInfo =
            AnnotationInfo
                .newBuilder()
                .setId(id)
                .addType(type)
                .build()

        fun zoneTransferAnnotation(
            id: Int,
            category: String,
            affectedId: Int = 100,
            srcZoneId: Int = ZoneIds.STACK,
        ): AnnotationInfo =
            AnnotationInfo
                .newBuilder()
                .setId(id)
                .addType(AnnotationType.ZoneTransfer_af5a)
                .addAffectedIds(affectedId)
                .addDetails(
                    KeyValuePairInfo
                        .newBuilder()
                        .setKey(DetailKeys.CATEGORY)
                        .setType(KeyValuePairValueType.String)
                        .addValueString(category)
                        .build(),
                ).addDetails(
                    KeyValuePairInfo
                        .newBuilder()
                        .setKey(DetailKeys.ZONE_SRC)
                        .setType(KeyValuePairValueType.Int32)
                        .addValueInt32(srcZoneId)
                        .build(),
                ).build()

        fun aicAnnotation(
            id: Int,
            abilityIid: Int,
            affectorId: Int,
        ): AnnotationInfo =
            AnnotationInfo
                .newBuilder()
                .setId(id)
                .addType(AnnotationType.AbilityInstanceCreated)
                .setAffectorId(affectorId)
                .addAffectedIds(abilityIid)
                .build()

        fun aidAnnotation(
            id: Int,
            abilityIid: Int,
            affectorId: Int,
        ): AnnotationInfo =
            AnnotationInfo
                .newBuilder()
                .setId(id)
                .addType(AnnotationType.AbilityInstanceDeleted)
                .setAffectorId(affectorId)
                .addAffectedIds(abilityIid)
                .build()

        fun resolutionStartAnnotation(
            id: Int,
            abilityIid: Int,
        ): AnnotationInfo =
            AnnotationInfo
                .newBuilder()
                .setId(id)
                .addType(AnnotationType.ResolutionStart)
                .setAffectorId(abilityIid)
                .build()

        fun gsm(
            gsId: Int,
            annotations: List<AnnotationInfo>,
        ): GameStateMessage =
            GameStateMessage
                .newBuilder()
                .setGameStateId(gsId)
                .setType(GameStateType.Full)
                .addAllAnnotations(annotations)
                .build()

        fun greMessage(
            msgId: Int,
            gsm: GameStateMessage,
        ): GREToClientMessage =
            GREToClientMessage
                .newBuilder()
                .setType(GREMessageType.GameStateMessage_695e)
                .setMsgId(msgId)
                .setGameStateMessage(gsm)
                .build()

        fun checkerFor(
            reason: String,
            vararg checks: InvariantCheck,
        ) = InvariantChecker(InvariantSelection.only(reason, *checks))

        // protocol: ModifiedLife.affector
        test("a life change must name its source even beside a credited change") {
            val checker = checkerFor("life source", InvariantCheck.ModifiedLifeAffector)
            val gain = AnnotationBuilder.modifiedLife(SeatId(1), 1, InstanceId(101))
            val loss = AnnotationBuilder.modifiedLife(SeatId(2), -1, null)
            checker.process(greMessage(1, gsm(1, listOf(gain, loss))))
            checker.violations.single().check shouldBe "modified_life_affector"
        }

        // --- Persistent packet boundaries ---

        val persistentRow = annotation(42, AnnotationType.DamagedThisTurn)
        for ((name, rows, deletions) in listOf(
            Triple("duplicate persistent rows", listOf(persistentRow, persistentRow), emptyList()),
            Triple("duplicate persistent deletions", emptyList(), listOf(42, 42)),
            Triple("persistent emit and delete overlap", listOf(persistentRow), listOf(42)),
        )) {
            test("default checker rejects $name") {
                // protocol: Messages.persistent-id-once
                val checker = InvariantChecker()
                val packet =
                    gsm(1, emptyList())
                        .toBuilder()
                        .addAllPersistentAnnotations(rows)
                        .addAllDiffDeletedPersistentAnnotationIds(deletions)
                        .build()
                checker.process(greMessage(1, packet))
                checker.violations.single().check shouldBe "persistent_packet"
            }
        }

        test("persistent rows may rebroadcast and change membership affectors and details") {
            val checker =
                InvariantChecker(
                    InvariantSelection.protocolFactsExcept(
                        "the changed detail is a placeholder key its row's page does not list",
                        InvariantCheck.AnnotationDetailKeys,
                    ),
                )
            val updated =
                persistentRow
                    .toBuilder()
                    .setAffectorId(102)
                    .addAffectedIds(101)
                    .addAffectedIds(103)
                    .addDetails(
                        KeyValuePairInfo
                            .newBuilder()
                            .setKey("value")
                            .setType(KeyValuePairValueType.Int32)
                            .addValueInt32(2),
                    ).build()
            for ((index, row) in listOf(persistentRow, persistentRow, updated).withIndex()) {
                val packet =
                    gsm(index + 1, emptyList())
                        .toBuilder()
                        .setType(if (index == 0) GameStateType.Full else GameStateType.Diff)
                        .setPrevGameStateId(index)
                        .addPersistentAnnotations(row)
                        .build()
                checker.process(greMessage(index + 1, packet))
            }
            checker.violations.shouldBeEmpty()
        }

        test("a state must name the last one this recipient received since its opening") {
            // protocol: Messages.prev-last-received
            fun states(vararg links: Pair<Int, Int>) =
                checkerFor("state links", InvariantCheck.PrevStateReceived)
                    .apply {
                        for ((index, link) in links.withIndex()) {
                            val (id, previous) = link
                            val type = if (previous == 0) GameStateType.Full else GameStateType.Diff
                            process(
                                greMessage(
                                    index + 1,
                                    gsm(id, emptyList())
                                        .toBuilder()
                                        .setType(type)
                                        .setPrevGameStateId(previous)
                                        .build(),
                                ),
                            )
                        }
                    }.violations
                    .map { it.gsId }

            assertSoftly {
                states(1 to 0, 2 to 1, 5 to 2).shouldBeEmpty()
                states(1 to 0, 2 to 1, 5 to 4) shouldBe listOf(5)
                states(1 to 0, 2 to 1, 3 to 2, 4 to 1) shouldBe listOf(4)
                states(1 to 0, 2 to 1, 6 to 0, 7 to 6, 8 to 2) shouldBe listOf(8)
            }
        }

        test("Full seed and Undo baselines permit restored persistent rows") {
            val checker = InvariantChecker()
            checker.process(
                greMessage(
                    1,
                    gsm(1, emptyList())
                        .toBuilder()
                        .addPersistentAnnotations(persistentRow)
                        .build(),
                ),
            )
            checker.process(
                greMessage(
                    2,
                    gsm(2, emptyList())
                        .toBuilder()
                        .setType(GameStateType.Diff)
                        .setPrevGameStateId(1)
                        .addDiffDeletedPersistentAnnotationIds(42)
                        .build(),
                ),
            )
            checker.seedFull(
                gsm(3, emptyList())
                    .toBuilder()
                    .addPersistentAnnotations(persistentRow)
                    .build(),
            )
            checker.process(
                greMessage(
                    4,
                    gsm(4, emptyList())
                        .toBuilder()
                        .setUpdate(wotc.mtgo.gre.external.messaging.Messages.GameStateUpdate.Undo)
                        .addPersistentAnnotations(persistentRow)
                        .build(),
                ),
            )
            checker.process(
                greMessage(
                    5,
                    gsm(5, emptyList())
                        .toBuilder()
                        .setType(GameStateType.Diff)
                        .setPrevGameStateId(4)
                        .addPersistentAnnotations(persistentRow)
                        .build(),
                ),
            )
            checker.violations.shouldBeEmpty()
        }

        // --- Tests ---

        test("resumed Untap boundary is valid for both ordering checks") {
            for (check in listOf(InvariantCheck.PhaseFirst, InvariantCheck.AnnotationOrdering)) {
                for (nextStep in listOf(2, 3)) {
                    val checker = checkerFor("resumed step", check)
                    checker.seedFull(
                        gsm(1, emptyList())
                            .toBuilder()
                            .setTurnInfo(
                                wotc.mtgo.gre.external.messaging.Messages.TurnInfo
                                    .newBuilder()
                                    .setStep(wotc.mtgo.gre.external.messaging.Messages.Step.Untap),
                            ).build(),
                    )
                    val resumed =
                        gsm(
                            2,
                            listOf(
                                annotation(1, AnnotationType.TappedUntappedPermanent),
                                AnnotationBuilder
                                    .phaseOrStepModified(1.sid, 1, nextStep)
                                    .toBuilder()
                                    .setId(2)
                                    .build(),
                            ),
                        ).toBuilder().setType(GameStateType.Diff).build()
                    checker.process(greMessage(1, resumed))
                    checker.violations.shouldBeEmpty()
                }
            }
        }

        test("ordering checks retain turn info across Diff and replace it on Full or Undo") {
            for (check in listOf(InvariantCheck.PhaseFirst, InvariantCheck.AnnotationOrdering)) {
                for (reset in listOf(false, true)) {
                    val checker = checkerFor("step baseline", check)
                    checker.seedFull(
                        gsm(1, emptyList())
                            .toBuilder()
                            .setTurnInfo(
                                wotc.mtgo.gre.external.messaging.Messages.TurnInfo
                                    .newBuilder()
                                    .setStep(wotc.mtgo.gre.external.messaging.Messages.Step.Untap),
                            ).build(),
                    )
                    val emptyDiff = gsm(2, emptyList()).toBuilder().setType(GameStateType.Diff).build()
                    checker.process(greMessage(1, emptyDiff))
                    val resumed =
                        gsm(
                            3,
                            listOf(
                                annotation(1, AnnotationType.TappedUntappedPermanent),
                                AnnotationBuilder
                                    .phaseOrStepModified(1.sid, 1, 2)
                                    .toBuilder()
                                    .setId(2)
                                    .build(),
                            ),
                        ).toBuilder().setType(GameStateType.Diff).build()
                    checker.process(greMessage(2, resumed))
                    checker.violations.shouldBeEmpty()
                    val replacement =
                        if (reset) {
                            emptyDiff
                                .toBuilder()
                                .setUpdate(wotc.mtgo.gre.external.messaging.Messages.GameStateUpdate.Undo)
                                .build()
                        } else {
                            gsm(4, emptyList())
                                .toBuilder()
                                .setTurnInfo(
                                    wotc.mtgo.gre.external.messaging.Messages.TurnInfo
                                        .newBuilder()
                                        .setStep(wotc.mtgo.gre.external.messaging.Messages.Step.None_a2cb),
                                ).build()
                        }
                    checker.process(greMessage(3, replacement))
                    checker.process(greMessage(4, resumed.toBuilder().setGameStateId(5).build()))
                    checker.violations
                        .filter {
                            it.check ==
                                if (check ==
                                    InvariantCheck.PhaseFirst
                                ) {
                                    "phase_first"
                                } else {
                                    "annotation_ordering"
                                }
                        }.shouldNotBeEmpty()
                }
            }
        }

        fun stepRow(
            id: Int,
            step: Int,
        ) = AnnotationBuilder
            .phaseOrStepModified(SeatId(1), 1, step)
            .toBuilder()
            .setId(id)
            .build()

        fun stepGsm(
            gsId: Int,
            vararg rows: AnnotationInfo,
            update: GameStateUpdate = GameStateUpdate.SendHiFi,
        ) = gsm(gsId, rows.toList()).toBuilder().setUpdate(update).build()

        test("phase_step_once flags a step row repeated in one GSM") {
            // protocol: PhaseOrStepModified.one-row-per-step
            val checker = checkerFor("step rows", InvariantCheck.PhaseStepOnce)
            checker.process(greMessage(1, stepGsm(1, stepRow(1, step = 1), stepRow(2, step = 2), stepRow(3, step = 2))))

            checker.violations.map { it.gsId to it.check } shouldBe listOf(1 to "phase_step_once")
        }

        test("phase_step_once accepts a step entered again in a later GSM") {
            // protocol: PhaseOrStepModified.one-row-per-step
            val checker = checkerFor("step rows", InvariantCheck.PhaseStepOnce)
            checker.process(greMessage(1, stepGsm(1, stepRow(1, step = 1), stepRow(2, step = 2))))
            checker.process(greMessage(2, stepGsm(2, stepRow(3, step = 2))))
            checker.process(greMessage(3, stepGsm(3, stepRow(4, step = 2), update = GameStateUpdate.Undo)))

            checker.violations.shouldBeEmpty()
        }

        test("next_step flags turn information that leaves out what comes next") {
            // protocol: Messages.next-step
            fun at(
                gsId: Int,
                turn: TurnInfo.Builder.() -> Unit,
            ) = greMessage(gsId, gsm(gsId, emptyList()).toBuilder().setTurnInfo(TurnInfo.newBuilder().apply(turn)).build())
            val checker = checkerFor("next step", InvariantCheck.NextStep)
            checker.process(at(1) { setPhase(Phase.Main1_a549) })
            checker.process(at(2) { setPhase(Phase.Main1_a549).setNextPhase(Phase.Combat_a549) })
            checker.process(at(3) { setPhase(Phase.Main1_a549).setNextPhase(Phase.Combat_a549).setNextStep(Step.BeginCombat_a2cb) })
            checker.process(at(4) { setPhase(Phase.Combat_a549).setStep(Step.EndCombat_a2cb).setNextPhase(Phase.Main2_a549) })
            checker.process(at(5) { setPhase(Phase.Ending_a549).setStep(Step.Cleanup_a2cb) })

            checker.violations.map { it.gsId to it.check } shouldBe listOf(1 to "next_step", 2 to "next_step")
        }

        test("triggering_object_zone flags a source_zone that names no zone") {
            // protocol: TriggeringObject.source-zone
            fun triggering(
                id: Int,
                zone: Int,
            ) = AnnotationBuilder
                .triggeringObject(InstanceId(500), InstanceId(300), zone)
                .toBuilder()
                .setId(id)
                .build()
            val checker = checkerFor("triggering zone", InvariantCheck.TriggeringObjectZone)
            checker.process(
                greMessage(
                    1,
                    gsm(1, emptyList()).toBuilder().addPersistentAnnotations(triggering(1, ZoneIds.BATTLEFIELD)).build(),
                ),
            )
            checker.process(greMessage(2, gsm(2, emptyList()).toBuilder().addPersistentAnnotations(triggering(2, 0)).build()))

            checker.violations.map { it.gsId to it.check } shouldBe listOf(2 to "triggering_object_zone")
        }

        test("phase_first violation when PhaseOrStepModified is not at index 0") {
            val checker = checkerFor("phase ordering check", InvariantCheck.PhaseFirst)
            val g =
                gsm(
                    gsId = 1,
                    annotations =
                        listOf(
                            annotation(1, AnnotationType.AbilityInstanceCreated),
                            annotation(2, AnnotationType.CounterAdded),
                            annotation(3, AnnotationType.PhaseOrStepModified),
                        ),
                )

            checker.process(greMessage(msgId = 1, gsm = g))

            val phaseFirst = checker.violations.filter { it.check == "phase_first" }
            phaseFirst.shouldNotBeEmpty()
            phaseFirst.size shouldBe 1
        }

        test("no phase_first violation when PhaseOrStepModified is at index 0") {
            val checker = checkerFor("phase ordering check", InvariantCheck.PhaseFirst)
            val g =
                gsm(
                    gsId = 1,
                    annotations =
                        listOf(
                            annotation(1, AnnotationType.PhaseOrStepModified),
                            annotation(2, AnnotationType.AbilityInstanceCreated),
                        ),
                )

            checker.process(greMessage(msgId = 1, gsm = g))

            checker.violations.filter { it.check == "phase_first" }.shouldBeEmpty()
        }

        test("no phase_first violation when PhaseOrStepModified is absent") {
            val checker = checkerFor("phase ordering check", InvariantCheck.PhaseFirst)
            val g =
                gsm(
                    gsId = 1,
                    annotations =
                        listOf(
                            annotation(1, AnnotationType.AbilityInstanceCreated),
                            annotation(2, AnnotationType.CounterAdded),
                        ),
                )

            checker.process(greMessage(msgId = 1, gsm = g))

            checker.violations.filter { it.check == "phase_first" }.shouldBeEmpty()
        }

        test("no phase_first violation when multiple PhaseOrStepModified and first is at index 0") {
            val checker = checkerFor("phase ordering check", InvariantCheck.PhaseFirst)
            val g =
                gsm(
                    gsId = 1,
                    annotations =
                        listOf(
                            annotation(1, AnnotationType.PhaseOrStepModified),
                            annotation(2, AnnotationType.PhaseOrStepModified),
                            annotation(3, AnnotationType.AbilityInstanceCreated),
                        ),
                )

            checker.process(greMessage(msgId = 1, gsm = g))

            checker.violations.filter { it.check == "phase_first" }.shouldBeEmpty()
        }

        fun renamed(
            id: Int,
            origId: Int,
            newId: Int,
        ): AnnotationInfo =
            AnnotationInfo
                .newBuilder()
                .setId(id)
                .addType(AnnotationType.ObjectIdChanged)
                .addAffectedIds(origId)
                .addDetails(
                    KeyValuePairInfo
                        .newBuilder()
                        .setKey(DetailKeys.NEW_ID)
                        .setType(KeyValuePairValueType.Int32)
                        .addValueInt32(newId)
                        .build(),
                ).build()

        test("a draw-step draw orders the phase marker, then the rename, then the Draw transfer") {
            // protocol: AnnotationOrdering.draw-block
            val phase = annotation(1, AnnotationType.PhaseOrStepModified)
            val rename = renamed(2, origId = 30, newId = 31)
            val draw = zoneTransferAnnotation(3, "Draw", affectedId = 31, srcZoneId = ZoneIds.P1_LIBRARY)

            fun checked(vararg rows: AnnotationInfo): List<String> =
                checkerFor("draw block", InvariantCheck.PhaseFirst, InvariantCheck.AnnotationOrdering)
                    .apply { process(greMessage(msgId = 1, gsm = gsm(1, rows.toList()))) }
                    .violations
                    .map { it.check }
                    .distinct()

            assertSoftly {
                checked(phase, rename, draw).shouldBeEmpty()
                ("phase_first" in checked(rename, draw, phase)) shouldBe true
                checked(phase, draw, rename) shouldBe listOf("annotation_ordering")
            }
        }

        // --- aid_affector tests ---

        test("aid_affector violation when AID affectorId differs from prior AIC affectorId across GSMs") {
            // protocol: AbilityInstanceDeleted.matches-created
            val checker = InvariantChecker()
            val g1 = gsm(gsId = 1, annotations = listOf(aicAnnotation(id = 1, abilityIid = 416, affectorId = 372)))
            val g2 = gsm(gsId = 2, annotations = listOf(aidAnnotation(id = 1, abilityIid = 416, affectorId = 418)))

            checker.process(greMessage(msgId = 1, gsm = g1))
            checker.process(greMessage(msgId = 2, gsm = g2))

            val mismatches = checker.violations.filter { it.check == "aid_affector" }
            assertSoftly {
                mismatches.size shouldBe 1
                mismatches[0].gsId shouldBe 2
                mismatches[0].message shouldContain "372"
                mismatches[0].message shouldContain "418"
            }
        }

        test("no aid_affector violation when AID affectorId matches prior AIC across GSMs") {
            val checker = InvariantChecker()
            val g1 = gsm(gsId = 1, annotations = listOf(aicAnnotation(id = 1, abilityIid = 416, affectorId = 372)))
            val g2 = gsm(gsId = 2, annotations = listOf(aidAnnotation(id = 1, abilityIid = 416, affectorId = 372)))

            checker.process(greMessage(msgId = 1, gsm = g1))
            checker.process(greMessage(msgId = 2, gsm = g2))

            checker.violations.filter { it.check == "aid_affector" }.shouldBeEmpty()
        }

        test("no aid_affector violation when AID has no prior AIC for this ability iid") {
            val checker = InvariantChecker()
            val g = gsm(gsId = 1, annotations = listOf(aidAnnotation(id = 1, abilityIid = 416, affectorId = 999)))

            checker.process(greMessage(msgId = 1, gsm = g))

            checker.violations.filter { it.check == "aid_affector" }.shouldBeEmpty()
        }

        test("no aid_affector violation for same-GSM AIC+AID pair (mana bracket)") {
            val checker = InvariantChecker()
            val g =
                gsm(
                    gsId = 1,
                    annotations =
                        listOf(
                            aicAnnotation(id = 1, abilityIid = 100, affectorId = 200),
                            aidAnnotation(id = 2, abilityIid = 100, affectorId = 200),
                        ),
                )

            checker.process(greMessage(msgId = 1, gsm = g))

            checker.violations.filter { it.check == "aid_affector" }.shouldBeEmpty()
        }

        test("aid_affector tracks multiple ability iids independently") {
            val checker = InvariantChecker()
            val g1 =
                gsm(
                    gsId = 1,
                    annotations =
                        listOf(
                            aicAnnotation(id = 1, abilityIid = 10, affectorId = 20),
                            aicAnnotation(id = 2, abilityIid = 30, affectorId = 40),
                        ),
                )
            val g2 =
                gsm(
                    gsId = 2,
                    annotations =
                        listOf(
                            aidAnnotation(id = 1, abilityIid = 10, affectorId = 999),
                            aidAnnotation(id = 2, abilityIid = 30, affectorId = 40),
                        ),
                )

            checker.process(greMessage(msgId = 1, gsm = g1))
            checker.process(greMessage(msgId = 2, gsm = g2))

            val mismatches = checker.violations.filter { it.check == "aid_affector" }
            assertSoftly {
                mismatches.size shouldBe 1
                mismatches[0].message shouldContain "ability=10"
            }
        }

        test("aid_affector entry is pruned after AID fires") {
            val checker = InvariantChecker()
            val g1 = gsm(gsId = 1, annotations = listOf(aicAnnotation(id = 1, abilityIid = 50, affectorId = 60)))
            val g2 = gsm(gsId = 2, annotations = listOf(aidAnnotation(id = 1, abilityIid = 50, affectorId = 60)))
            val g3 = gsm(gsId = 3, annotations = listOf(aidAnnotation(id = 1, abilityIid = 50, affectorId = 999)))

            checker.process(greMessage(msgId = 1, gsm = g1))
            checker.process(greMessage(msgId = 2, gsm = g2))
            checker.process(greMessage(msgId = 3, gsm = g3))

            checker.violations.filter { it.check == "aid_affector" }.shouldBeEmpty()
        }

        test("aid_affector — same-GSM AIC+AID does not leak entry into history") {
            val checker = InvariantChecker()
            // GSM 1: AIC and AID for ability 100 in the same GSM (mana bracket).
            val g1 =
                gsm(
                    gsId = 1,
                    annotations =
                        listOf(
                            aicAnnotation(id = 1, abilityIid = 100, affectorId = 200),
                            aidAnnotation(id = 2, abilityIid = 100, affectorId = 200),
                        ),
                )
            // GSM 2: standalone AID with wrong affector for ability 100 — should NOT
            // trip a violation, because the same-GSM AIC was pruned, not stored.
            val g2 =
                gsm(
                    gsId = 2,
                    annotations =
                        listOf(
                            aidAnnotation(id = 1, abilityIid = 100, affectorId = 999),
                        ),
                )

            checker.process(greMessage(msgId = 1, gsm = g1))
            checker.process(greMessage(msgId = 2, gsm = g2))

            checker.violations.filter { it.check == "aid_affector" }.shouldBeEmpty()
        }
    })
