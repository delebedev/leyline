package leyline.game.bundle

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import leyline.UnitTag
import leyline.game.codes.DetailKeys
import leyline.game.mapping.ZoneIds
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.GameStateType
import wotc.mtgo.gre.external.messaging.Messages.KeyValuePairInfo
import wotc.mtgo.gre.external.messaging.Messages.KeyValuePairValueType

/** Unit tests for the `resolution_transfer_ordering` check of [InvariantChecker]. */
class InvariantCheckerResolutionTest :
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

        // --- resolution_transfer_ordering tests ---

        fun resolutionChecker() = checkerFor("resolution ordering check", InvariantCheck.ResolutionTransferOrdering)

        test("resolution_transfer_ordering violation when stack Resolve ZT lands before ResolutionStart") {
            // protocol: AnnotationOrdering.resolution-bracket, ResolutionComplete.before-resolve-transfer
            val checker = resolutionChecker()
            val g =
                gsm(
                    gsId = 1,
                    annotations =
                        listOf(
                            annotation(1, AnnotationType.ObjectIdChanged),
                            zoneTransferAnnotation(2, "Resolve"),
                            annotation(3, AnnotationType.ResolutionStart),
                            annotation(4, AnnotationType.ResolutionComplete),
                        ),
                )

            checker.process(greMessage(msgId = 1, gsm = g))

            val ordering = checker.violations.filter { it.check == "resolution_transfer_ordering" }
            ordering.shouldNotBeEmpty()
            ordering.size shouldBe 1
        }

        test("resolution_transfer_ordering violation when stack Resolve ZT lands between ResolutionStart and ResolutionComplete") {
            val checker = resolutionChecker()
            val g =
                gsm(
                    gsId = 1,
                    annotations =
                        listOf(
                            annotation(1, AnnotationType.ResolutionStart),
                            zoneTransferAnnotation(2, "Resolve"),
                            annotation(3, AnnotationType.ResolutionComplete),
                        ),
                )

            checker.process(greMessage(msgId = 1, gsm = g))

            val ordering = checker.violations.filter { it.check == "resolution_transfer_ordering" }
            ordering.shouldNotBeEmpty()
            ordering.size shouldBe 1
        }

        test("resolution_transfer_ordering records two violations when stack Resolve ZTs precede ResolutionComplete") {
            val checker = resolutionChecker()
            val g =
                gsm(
                    gsId = 1,
                    annotations =
                        listOf(
                            zoneTransferAnnotation(1, "Resolve", affectedId = 100),
                            annotation(2, AnnotationType.ResolutionStart),
                            zoneTransferAnnotation(3, "Resolve", affectedId = 200),
                            annotation(4, AnnotationType.ResolutionComplete),
                        ),
                )

            checker.process(greMessage(msgId = 1, gsm = g))

            checker.violations.count { it.check == "resolution_transfer_ordering" } shouldBe 2
        }

        test("no resolution_transfer_ordering violation when stack Resolve ZT follows ResolutionComplete") {
            val checker = resolutionChecker()
            val g =
                gsm(
                    gsId = 1,
                    annotations =
                        listOf(
                            annotation(1, AnnotationType.ResolutionStart),
                            annotation(2, AnnotationType.ResolutionComplete),
                            zoneTransferAnnotation(3, "Resolve"),
                        ),
                )

            checker.process(greMessage(msgId = 1, gsm = g))

            checker.violations.filter { it.check == "resolution_transfer_ordering" }.shouldBeEmpty()
        }

        test("no resolution_transfer_ordering violation when RS and RC are absent") {
            val checker = resolutionChecker()
            val g = gsm(gsId = 1, annotations = listOf(zoneTransferAnnotation(1, "Resolve")))

            checker.process(greMessage(msgId = 1, gsm = g))

            checker.violations.filter { it.check == "resolution_transfer_ordering" }.shouldBeEmpty()
        }

        test("no resolution_transfer_ordering violation when non-Resolve ZT sits before ResolutionComplete") {
            val checker = resolutionChecker()
            val g =
                gsm(
                    gsId = 1,
                    annotations =
                        listOf(
                            zoneTransferAnnotation(1, "CastSpell"),
                            annotation(2, AnnotationType.ResolutionStart),
                            annotation(3, AnnotationType.ResolutionComplete),
                        ),
                )

            checker.process(greMessage(msgId = 1, gsm = g))

            checker.violations.filter { it.check == "resolution_transfer_ordering" }.shouldBeEmpty()
        }

        test("no resolution_transfer_ordering violation when multiple stack Resolve ZTs follow ResolutionComplete") {
            val checker = resolutionChecker()
            val g =
                gsm(
                    gsId = 1,
                    annotations =
                        listOf(
                            annotation(1, AnnotationType.ResolutionStart),
                            annotation(2, AnnotationType.ResolutionComplete),
                            zoneTransferAnnotation(3, "Resolve", affectedId = 100),
                            zoneTransferAnnotation(4, "Resolve", affectedId = 200),
                        ),
                )

            checker.process(greMessage(msgId = 1, gsm = g))

            checker.violations.filter { it.check == "resolution_transfer_ordering" }.shouldBeEmpty()
        }

        test(
            "no resolution_transfer_ordering violation when non-stack Resolve ZT sits inside ResolutionStart and ResolutionComplete",
        ) {
            val checker = resolutionChecker()
            val g =
                gsm(
                    gsId = 1,
                    annotations =
                        listOf(
                            annotation(1, AnnotationType.ResolutionStart),
                            zoneTransferAnnotation(2, "Resolve", srcZoneId = ZoneIds.P1_LIBRARY),
                            annotation(3, AnnotationType.ResolutionComplete),
                        ),
                )

            checker.process(greMessage(msgId = 1, gsm = g))

            checker.violations.filter { it.check == "resolution_transfer_ordering" }.shouldBeEmpty()
        }

        test("resolution_transfer_ordering violation when non-stack Resolve ZT lands before ResolutionStart") {
            val checker = resolutionChecker()
            val g =
                gsm(
                    gsId = 1,
                    annotations =
                        listOf(
                            zoneTransferAnnotation(1, "Resolve", srcZoneId = ZoneIds.P1_LIBRARY),
                            annotation(2, AnnotationType.ResolutionStart),
                            annotation(3, AnnotationType.ResolutionComplete),
                        ),
                )

            checker.process(greMessage(msgId = 1, gsm = g))
            checker.violations.count { it.check == "resolution_transfer_ordering" } shouldBe 1
        }

        fun bracketRow(
            id: Int,
            type: AnnotationType,
            sourceId: Int,
        ): AnnotationInfo =
            AnnotationInfo
                .newBuilder()
                .setId(id)
                .addType(type)
                .setAffectorId(sourceId)
                .addAffectedIds(sourceId)
                .build()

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

        fun resolution(
            firstId: Int,
            sourceId: Int,
            exitBeforeComplete: Boolean = false,
        ): List<AnnotationInfo> {
            val start = bracketRow(firstId, AnnotationType.ResolutionStart, sourceId)
            val complete = bracketRow(firstId + 1, AnnotationType.ResolutionComplete, sourceId)
            val exit =
                listOf(renamed(firstId + 2, sourceId, sourceId + 100), zoneTransferAnnotation(firstId + 3, "Resolve", sourceId + 100))
            return if (exitBeforeComplete) listOf(start) + exit + complete else listOf(start, complete) + exit
        }

        test("two resolutions in one GSM each leave the stack after their own ResolutionComplete") {
            // protocol: ResolutionComplete.before-resolve-transfer
            val checker = resolutionChecker()

            checker.process(greMessage(msgId = 1, gsm = gsm(1, resolution(1, 10) + resolution(5, 20))))

            checker.violations.filter { it.check == "resolution_transfer_ordering" }.shouldBeEmpty()
        }

        test("the second of two resolutions leaving the stack before its own ResolutionComplete fails") {
            // protocol: ResolutionComplete.before-resolve-transfer
            val checker = resolutionChecker()
            val g = gsm(1, resolution(1, 10) + resolution(5, 20, exitBeforeComplete = true))

            checker.process(greMessage(msgId = 1, gsm = g))

            val found = checker.violations.filter { it.check == "resolution_transfer_ordering" }.map { it.message }
            found shouldHaveSize 1
            found.single() shouldContain "affected=120"
        }
    })
