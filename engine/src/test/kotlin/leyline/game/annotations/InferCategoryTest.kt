package leyline.game.annotations

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import leyline.game.annotations.TransferCategory
import leyline.game.annotations.ZoneTransferDetector
import leyline.game.mapping.ZoneIds
import wotc.mtgo.gre.external.messaging.Messages.GameObjectInfo

/**
 * Unit tests for [leyline.game.annotations.ZoneTransferDetector.inferCategory] — the logic that maps
 * (srcZone, destZone) pairs to annotation categories.
 *
 * Each category drives a different annotation sequence in buildFromSnapshot:
 *   PlayLand → ObjectIdChanged + ZoneTransfer + UserActionTaken
 *   CastSpell → ObjectIdChanged + ZoneTransfer + mana cycle + UserActionTaken
 *   Resolve → ResolutionStart + ResolutionComplete + ZoneTransfer
 */
class InferCategoryTest :
    FunSpec({

        tags(UnitTag)

        fun dummyObj(): GameObjectInfo = GameObjectInfo.getDefaultInstance()

        test("handToBattlefieldIsPlayLand") {
            ZoneTransferDetector.inferCategory(dummyObj(), ZoneIds.P1_HAND, ZoneIds.BATTLEFIELD) shouldBe TransferCategory.PlayLand
            ZoneTransferDetector.inferCategory(dummyObj(), ZoneIds.P2_HAND, ZoneIds.BATTLEFIELD) shouldBe TransferCategory.PlayLand
        }

        test("handToStackIsCastSpell") {
            ZoneTransferDetector.inferCategory(dummyObj(), ZoneIds.P1_HAND, ZoneIds.STACK) shouldBe TransferCategory.CastSpell
            ZoneTransferDetector.inferCategory(dummyObj(), ZoneIds.P2_HAND, ZoneIds.STACK) shouldBe TransferCategory.CastSpell
        }

        test("stackToBattlefieldIsResolve") {
            ZoneTransferDetector.inferCategory(dummyObj(), ZoneIds.STACK, ZoneIds.BATTLEFIELD) shouldBe TransferCategory.Resolve
        }

        test("battlefieldToGraveyardIsDestroy") {
            ZoneTransferDetector.inferCategory(dummyObj(), ZoneIds.BATTLEFIELD, ZoneIds.P1_GRAVEYARD) shouldBe TransferCategory.Destroy
            ZoneTransferDetector.inferCategory(dummyObj(), ZoneIds.BATTLEFIELD, ZoneIds.P2_GRAVEYARD) shouldBe TransferCategory.Destroy
        }

        test("battlefieldToExileIsExile") {
            ZoneTransferDetector.inferCategory(dummyObj(), ZoneIds.BATTLEFIELD, ZoneIds.EXILE) shouldBe TransferCategory.Exile
        }

        test("handToUnknownZoneIsZoneTransfer") {
            ZoneTransferDetector.inferCategory(dummyObj(), ZoneIds.P1_HAND, ZoneIds.EXILE) shouldBe TransferCategory.ZoneTransfer
        }

        test("battlefieldToStackIsZoneTransfer") {
            ZoneTransferDetector.inferCategory(dummyObj(), ZoneIds.BATTLEFIELD, ZoneIds.STACK) shouldBe TransferCategory.ZoneTransfer
        }

        test("unknownZonePairIsZoneTransfer") {
            ZoneTransferDetector.inferCategory(dummyObj(), ZoneIds.EXILE, ZoneIds.P1_GRAVEYARD) shouldBe TransferCategory.ZoneTransfer
            ZoneTransferDetector.inferCategory(dummyObj(), ZoneIds.STACK, ZoneIds.P1_GRAVEYARD) shouldBe TransferCategory.ZoneTransfer
        }

        test("exileToStackIsCastSpell") {
            ZoneTransferDetector.inferCategory(dummyObj(), ZoneIds.EXILE, ZoneIds.STACK) shouldBe TransferCategory.CastSpell
        }

        test("libraryToBattlefieldIsPut") {
            ZoneTransferDetector.inferCategory(dummyObj(), ZoneIds.P1_LIBRARY, ZoneIds.BATTLEFIELD) shouldBe TransferCategory.Put
            ZoneTransferDetector.inferCategory(dummyObj(), ZoneIds.P2_LIBRARY, ZoneIds.BATTLEFIELD) shouldBe TransferCategory.Put
        }

        test("sideboardToHandIsPut") {
            ZoneTransferDetector.inferCategory(dummyObj(), ZoneIds.P1_SIDEBOARD, ZoneIds.P1_HAND) shouldBe TransferCategory.Put
            ZoneTransferDetector.inferCategory(dummyObj(), ZoneIds.P2_SIDEBOARD, ZoneIds.P2_HAND) shouldBe TransferCategory.Put
        }
    })
