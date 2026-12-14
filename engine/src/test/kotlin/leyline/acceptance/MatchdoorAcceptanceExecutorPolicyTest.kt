package leyline.acceptance

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import leyline.bridge.handoff.PendingActionKind
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType

class MatchdoorAcceptanceExecutorPolicyTest :
    FunSpec({
        tags(UnitTag)

        val printedCast =
            Action
                .newBuilder()
                .setActionType(ActionType.Cast)
                .setInstanceId(100)
                .build()
        val alternativeCast = printedCast.toBuilder().setAlternativeGrpId(123).build()
        val alternativeFirst = listOf(alternativeCast, printedCast)
        val handCast = CastStep("Force of Negation")

        test("an unspecified hand cast chooses the printed price even when offered second") {
            handCast.selectCastOffer(alternativeFirst) shouldBe printedCast
        }

        test("an unspecified hand cast falls back to its only alternative offer") {
            handCast.selectCastOffer(listOf(alternativeCast)) shouldBe alternativeCast
        }

        test("explicit alternate prices and non-hand casts preserve their matching offer order") {
            assertSoftly {
                handCast.copy(altCost = AcceptanceAltCost.Generic).selectCastOffer(alternativeFirst) shouldBe alternativeCast
                handCast.copy(zone = AcceptanceZone.Graveyard).selectCastOffer(alternativeFirst) shouldBe alternativeCast
            }
        }

        test("a published post-action priority horizon needs no further pass") {
            stackResolutionNeedsAdvance(
                passCount = 0,
                stackEmpty = true,
                pendingKind = PendingActionKind.PRIORITY,
                postActionHorizonPublished = true,
            ) shouldBe false
        }

        test("a stale priority horizon still advances an empty stack once") {
            stackResolutionNeedsAdvance(
                passCount = 0,
                stackEmpty = true,
                pendingKind = PendingActionKind.PRIORITY,
            ) shouldBe true
        }

        test("an entry-empty stack without a published horizon still advances once") {
            assertSoftly {
                stackResolutionNeedsAdvance(passCount = 0, stackEmpty = true, pendingKind = null) shouldBe true
                stackResolutionNeedsAdvance(
                    passCount = 0,
                    stackEmpty = true,
                    pendingKind = PendingActionKind.SYNC_ONLY,
                ) shouldBe true
                stackResolutionNeedsAdvance(passCount = 1, stackEmpty = true, pendingKind = null) shouldBe false
            }
        }

        test("stack resolution stops at a client combat decision") {
            assertSoftly {
                stackResolutionNeedsAdvance(0, stackEmpty = false, PendingActionKind.DECLARE_ATTACKERS) shouldBe false
                stackResolutionNeedsAdvance(0, stackEmpty = false, PendingActionKind.DECLARE_BLOCKERS) shouldBe false
            }
        }
    })
