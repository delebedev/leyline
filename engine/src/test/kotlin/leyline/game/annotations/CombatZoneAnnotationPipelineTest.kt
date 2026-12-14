package leyline.game.annotations

import forge.card.MagicColor
import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import leyline.bridge.bootstrap.GameBootstrap
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.GrpId
import leyline.game.annotations.AppliedTransfer
import leyline.game.annotations.TransferAnnotations
import leyline.game.annotations.TransferCategory
import leyline.game.codes.DetailKeys
import leyline.game.event.GameEvent
import leyline.game.iid
import leyline.game.mapping.ZoneIds
import leyline.game.sid
import leyline.testkit.detailInt
import leyline.testkit.detailString
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

/**
 * Combat/zone-category annotation pipeline tests — destroy, sacrifice, bounce,
 * exile, discard, draw, mill, surveil (transfer), countered, return, search, put.
 */
class CombatZoneAnnotationPipelineTest :
    FunSpec({

        tags(UnitTag)

        beforeSpec {
            GameBootstrap.initializeCardDatabase(quiet = true)
        }

        test("destroyProducesAnnotations") {
            val transfer =
                AppliedTransfer(
                    origId = 100,
                    newId = 200,
                    category = TransferCategory.Destroy,
                    srcZoneId = ZoneIds.BATTLEFIELD,
                    destZoneId = ZoneIds.P1_GRAVEYARD,
                    grpId = 0,
                    ownerSeatId = 1,
                )
            val (annotations, persistent) = TransferAnnotations.annotationsForTransfer(transfer, actingSeat = 1.sid)

            assertSoftly {
                annotations.size shouldBe 2
                annotations[0].typeList.first() shouldBe AnnotationType.ObjectIdChanged
                annotations[1].typeList.first() shouldBe AnnotationType.ZoneTransfer_af5a
                annotations[1].detailString("category") shouldBe "Destroy"
                persistent.size shouldBe 1
                persistent[0].typeList.first() shouldBe AnnotationType.EnteredZoneThisTurn
                persistent[0].affectorId shouldBe ZoneIds.P1_GRAVEYARD
                persistent[0].affectedIdsList shouldContain 200
            }
        }

        test("sacrificeProducesAnnotations") {
            val transfer =
                AppliedTransfer(
                    origId = 100,
                    newId = 200,
                    category = TransferCategory.Sacrifice,
                    srcZoneId = ZoneIds.BATTLEFIELD,
                    destZoneId = ZoneIds.P1_GRAVEYARD,
                    grpId = 0,
                    ownerSeatId = 1,
                )
            val (annotations, _) = TransferAnnotations.annotationsForTransfer(transfer, actingSeat = 1.sid)
            annotations.last().detailString("category") shouldBe "Sacrifice"
        }

        test("a self-sacrificing source spending two mana gets one bracket with two payments") {
            val transfer =
                AppliedTransfer(
                    origId = 100,
                    newId = 200,
                    category = TransferCategory.Sacrifice,
                    srcZoneId = ZoneIds.BATTLEFIELD,
                    destZoneId = ZoneIds.P1_GRAVEYARD,
                    grpId = 95104, // Treasure token
                    ownerSeatId = 1,
                )
            val mana =
                TransferAnnotations.SacrificeManaBracket(
                    abilityIid = 200100.iid,
                    seatId = 1.sid,
                    abilityGrpIds = listOf(GrpId(183)),
                    tapsSource = true,
                    payment =
                        TransferAnnotations.SacrificeManaPayment(
                            consumerIid = 300.iid,
                            units =
                                listOf(
                                    IndexedValue(1, GameEvent.ManaPayment(ForgeCardId(7), MagicColor.RED.toInt())),
                                    IndexedValue(2, GameEvent.ManaPayment(ForgeCardId(7), MagicColor.GREEN.toInt())),
                                ),
                        ),
                )
            val (annotations, _) = TransferAnnotations.annotationsForTransfer(transfer, actingSeat = 1.sid, sacrificeMana = mana)

            assertSoftly {
                annotations.size shouldBe 8
                annotations.map { it.typeList.first() } shouldBe
                    listOf(
                        AnnotationType.AbilityInstanceCreated,
                        AnnotationType.TappedUntappedPermanent,
                        AnnotationType.ObjectIdChanged,
                        AnnotationType.ZoneTransfer_af5a,
                        AnnotationType.UserActionTaken,
                        AnnotationType.ManaPaid,
                        AnnotationType.ManaPaid,
                        AnnotationType.AbilityInstanceDeleted,
                    )
                annotations[5].affectorId shouldBe 100
                annotations[5].affectedIdsList shouldContain 300
                annotations[5].detailInt(DetailKeys.COLOR) shouldBe ManaColor.Red_afc9.number
                annotations[6].detailInt(DetailKeys.COLOR) shouldBe ManaColor.Green_afc9.number
            }
        }

        test("Sacrifice without mana payment emits standard annotations") {
            val transfer =
                AppliedTransfer(
                    origId = 100,
                    newId = 200,
                    category = TransferCategory.Sacrifice,
                    srcZoneId = ZoneIds.BATTLEFIELD,
                    destZoneId = ZoneIds.P1_GRAVEYARD,
                    grpId = 95104,
                    ownerSeatId = 1,
                )
            val (annotations, _) = TransferAnnotations.annotationsForTransfer(transfer, actingSeat = 1.sid)

            assertSoftly {
                annotations.size shouldBe 2
                annotations[0].typeList.first() shouldBe AnnotationType.ObjectIdChanged
                annotations[1].typeList.first() shouldBe AnnotationType.ZoneTransfer_af5a
            }
        }

        test("Sacrifice with mana payment has correct UserActionTaken fields") {
            val transfer =
                AppliedTransfer(
                    origId = 100,
                    newId = 200,
                    category = TransferCategory.Sacrifice,
                    srcZoneId = ZoneIds.BATTLEFIELD,
                    destZoneId = ZoneIds.P1_GRAVEYARD,
                    grpId = 95104,
                    ownerSeatId = 1,
                )
            val mana =
                TransferAnnotations.SacrificeManaBracket(
                    abilityIid = 200100.iid,
                    seatId = 1.sid,
                    abilityGrpIds = listOf(GrpId(183)),
                    tapsSource = true,
                    payment =
                        TransferAnnotations.SacrificeManaPayment(
                            consumerIid = 300.iid,
                            units = listOf(IndexedValue(0, GameEvent.ManaPayment(ForgeCardId(7), color = 8))),
                        ),
                )
            val (annotations, _) = TransferAnnotations.annotationsForTransfer(transfer, actingSeat = 1.sid, sacrificeMana = mana)

            val uat = annotations[4]
            assertSoftly {
                uat.typeList.first() shouldBe AnnotationType.UserActionTaken
                uat.detailInt("actionType") shouldBe 4
                uat.detailInt("abilityGrpId") shouldBe 183
            }
        }

        test("bounceProducesAnnotations") {
            val transfer =
                AppliedTransfer(
                    origId = 100,
                    newId = 200,
                    category = TransferCategory.Bounce,
                    srcZoneId = ZoneIds.BATTLEFIELD,
                    destZoneId = ZoneIds.P1_HAND,
                    grpId = 0,
                    ownerSeatId = 1,
                )
            val (annotations, _) = TransferAnnotations.annotationsForTransfer(transfer, actingSeat = 1.sid)
            annotations.last().detailString("category") shouldBe "Bounce"
        }

        test("exileProducesAnnotations") {
            val transfer =
                AppliedTransfer(
                    origId = 100,
                    newId = 200,
                    category = TransferCategory.Exile,
                    srcZoneId = ZoneIds.BATTLEFIELD,
                    destZoneId = ZoneIds.EXILE,
                    grpId = 0,
                    ownerSeatId = 1,
                )
            val (annotations, _) = TransferAnnotations.annotationsForTransfer(transfer, actingSeat = 1.sid)
            annotations.last().detailString("category") shouldBe "Exile"
        }

        test("discardProducesAnnotations") {
            val transfer =
                AppliedTransfer(
                    origId = 100,
                    newId = 200,
                    category = TransferCategory.Discard,
                    srcZoneId = ZoneIds.P1_HAND,
                    destZoneId = ZoneIds.P1_GRAVEYARD,
                    grpId = 0,
                    ownerSeatId = 1,
                )
            val (annotations, _) = TransferAnnotations.annotationsForTransfer(transfer, actingSeat = 1.sid)
            annotations.last().detailString("category") shouldBe "Discard"
        }

        test("drawProducesAnnotations") {
            val transfer =
                AppliedTransfer(
                    origId = 100,
                    newId = 200,
                    category = TransferCategory.Draw,
                    srcZoneId = ZoneIds.P1_LIBRARY,
                    destZoneId = ZoneIds.P1_HAND,
                    grpId = 0,
                    ownerSeatId = 1,
                )
            val (annotations, _) = TransferAnnotations.annotationsForTransfer(transfer, actingSeat = 1.sid)
            annotations.last().detailString("category") shouldBe "Draw"
        }

        test("millProducesAnnotations") {
            val transfer =
                AppliedTransfer(
                    origId = 100,
                    newId = 200,
                    category = TransferCategory.Mill,
                    srcZoneId = ZoneIds.P1_LIBRARY,
                    destZoneId = ZoneIds.P1_GRAVEYARD,
                    grpId = 0,
                    ownerSeatId = 1,
                )
            val (annotations, _) = TransferAnnotations.annotationsForTransfer(transfer, actingSeat = 1.sid)
            annotations.last().detailString("category") shouldBe "Mill"
        }

        test("surveilProducesAnnotationsWithAffectorId") {
            val abilityInstanceId = 500.iid
            val transfer =
                AppliedTransfer(
                    origId = 100,
                    newId = 200,
                    category = TransferCategory.Surveil,
                    srcZoneId = ZoneIds.P1_LIBRARY,
                    destZoneId = ZoneIds.P1_GRAVEYARD,
                    grpId = 0,
                    ownerSeatId = 1,
                    affectorId = abilityInstanceId.value,
                )
            val (annotations, _) = TransferAnnotations.annotationsForTransfer(transfer, actingSeat = 1.sid)
            annotations.size shouldBe 2

            // ObjectIdChanged carries affectorId
            val oidChanged = annotations[0]
            assertSoftly {
                oidChanged.typeList.first() shouldBe AnnotationType.ObjectIdChanged
                oidChanged.affectorId shouldBe abilityInstanceId.value
                oidChanged.affectedIdsList shouldContain 100
            }

            // ZoneTransfer carries affectorId and category
            val zt = annotations[1]
            assertSoftly {
                zt.typeList.first() shouldBe AnnotationType.ZoneTransfer_af5a
                zt.affectorId shouldBe abilityInstanceId.value
                zt.affectedIdsList shouldContain 200
                zt.detailString("category") shouldBe "Surveil"
            }
        }

        test("surveilWithoutAffectorIdHasZeroAffector") {
            val transfer =
                AppliedTransfer(
                    origId = 100,
                    newId = 200,
                    category = TransferCategory.Surveil,
                    srcZoneId = ZoneIds.P1_LIBRARY,
                    destZoneId = ZoneIds.P1_GRAVEYARD,
                    grpId = 0,
                    ownerSeatId = 1,
                    // no affectorId
                )
            val (annotations, _) = TransferAnnotations.annotationsForTransfer(transfer, actingSeat = 1.sid)
            // Without affectorId, annotations should still work but have 0 affector
            annotations[0].affectorId shouldBe 0
            annotations[1].affectorId shouldBe 0
        }

        test("counteredProducesAnnotations") {
            val transfer =
                AppliedTransfer(
                    origId = 100,
                    newId = 200,
                    category = TransferCategory.Countered,
                    srcZoneId = ZoneIds.STACK,
                    destZoneId = ZoneIds.P1_GRAVEYARD,
                    grpId = 0,
                    ownerSeatId = 1,
                )
            val (annotations, _) = TransferAnnotations.annotationsForTransfer(transfer, actingSeat = 1.sid)
            annotations.last().detailString("category") shouldBe "Countered"
        }

        // --- annotationsForTransfer: Return ---

        test("returnFromGraveyardProducesAnnotations") {
            val transfer =
                AppliedTransfer(
                    origId = 100,
                    newId = 200,
                    category = TransferCategory.Return,
                    srcZoneId = ZoneIds.P1_GRAVEYARD,
                    destZoneId = ZoneIds.BATTLEFIELD,
                    grpId = 0,
                    ownerSeatId = 1,
                )
            val (annotations, persistent) = TransferAnnotations.annotationsForTransfer(transfer, actingSeat = 1.sid)

            assertSoftly {
                annotations.size shouldBe 2
                annotations[0].typeList.first() shouldBe AnnotationType.ObjectIdChanged
                annotations[1].typeList.first() shouldBe AnnotationType.ZoneTransfer_af5a
                annotations[1].detailString("category") shouldBe "Return"
                persistent.size shouldBe 1
            }
        }

        test("returnToHandGetsPersistentAnnotation") {
            val transfer =
                AppliedTransfer(
                    origId = 100,
                    newId = 200,
                    category = TransferCategory.Return,
                    srcZoneId = ZoneIds.P1_GRAVEYARD,
                    destZoneId = ZoneIds.P1_HAND,
                    grpId = 0,
                    ownerSeatId = 1,
                )
            val (annotations, persistent) = TransferAnnotations.annotationsForTransfer(transfer, actingSeat = 1.sid)

            assertSoftly {
                annotations.last().detailString("category") shouldBe "Return"
                persistent.size shouldBe 1
                persistent[0].typeList.first() shouldBe AnnotationType.EnteredZoneThisTurn
                persistent[0].affectorId shouldBe ZoneIds.P1_HAND
                persistent[0].affectedIdsList shouldContain 200
            }
        }

        // --- annotationsForTransfer: Search ---

        test("searchProducesAnnotations") {
            val transfer =
                AppliedTransfer(
                    origId = 100,
                    newId = 200,
                    category = TransferCategory.Search,
                    srcZoneId = ZoneIds.P1_LIBRARY,
                    destZoneId = ZoneIds.BATTLEFIELD,
                    grpId = 0,
                    ownerSeatId = 1,
                )
            val (annotations, persistent) = TransferAnnotations.annotationsForTransfer(transfer, actingSeat = 1.sid)

            assertSoftly {
                annotations.size shouldBe 2
                annotations[1].detailString("category") shouldBe "Search"
                persistent.size shouldBe 1
            }
        }

        // --- annotationsForTransfer: Put ---

        test("putProducesAnnotations") {
            val transfer =
                AppliedTransfer(
                    origId = 100,
                    newId = 200,
                    category = TransferCategory.Put,
                    srcZoneId = ZoneIds.EXILE,
                    destZoneId = ZoneIds.P1_GRAVEYARD,
                    grpId = 0,
                    ownerSeatId = 1,
                )
            val (annotations, persistent) = TransferAnnotations.annotationsForTransfer(transfer, actingSeat = 1.sid)

            assertSoftly {
                annotations.size shouldBe 2
                annotations[1].detailString("category") shouldBe "Put"
                persistent.size shouldBe 1
                persistent[0].typeList.first() shouldBe AnnotationType.EnteredZoneThisTurn
                persistent[0].affectorId shouldBe ZoneIds.P1_GRAVEYARD
                persistent[0].affectedIdsList shouldContain 200
            }
        }
    })
