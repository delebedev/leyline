package leyline.game.annotations

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import leyline.game.eid
import leyline.game.grp
import leyline.game.iid
import leyline.game.mapping.ZoneIds

class ResolutionLifecycleTest :
    FunSpec({

        tags(UnitTag)

        test("a resolving permanent creates its layer after completion and before entry") {
            val start = AnnotationBuilder.resolutionStart(501.iid, 900.grp)
            val complete = AnnotationBuilder.resolutionComplete(501.iid, 900.grp)
            val entry = AnnotationBuilder.zoneTransfer(501.iid, ZoneIds.STACK, ZoneIds.BATTLEFIELD, "Resolve")
            val layer = AnnotationBuilder.layeredEffectCreated(7005.eid, 501.iid)
            val expected = listOf(start, complete, layer, entry)
            assertSoftly {
                AnnotationOrderEnforcer.enforce(listOf(start, layer, complete, entry)) shouldBe expected
                AnnotationOrderEnforcer.enforce(listOf(start, complete, entry, layer)) shouldBe expected
                AnnotationOrderEnforcer.enforce(expected) shouldBe expected
            }
        }

        test("a resolving Aura attaches after entering") {
            val start = AnnotationBuilder.resolutionStart(501.iid, 900.grp)
            val complete = AnnotationBuilder.resolutionComplete(501.iid, 900.grp)
            val entry = AnnotationBuilder.zoneTransfer(501.iid, ZoneIds.STACK, ZoneIds.BATTLEFIELD, "Resolve")
            val attach = AnnotationBuilder.attachmentCreated(501.iid, 502.iid)
            val expected = listOf(start, complete, entry, attach)
            AnnotationOrderEnforcer.enforce(listOf(start, attach, complete, entry)) shouldBe expected
            AnnotationOrderEnforcer.enforce(expected) shouldBe expected
        }

        test("a single permanent's layers and attachment keep their entry order across a split resolution") {
            val complete = AnnotationBuilder.resolutionComplete(501.iid, 900.grp)
            val entry = AnnotationBuilder.zoneTransfer(501.iid, ZoneIds.STACK, ZoneIds.BATTLEFIELD, "Resolve")
            val first = AnnotationBuilder.layeredEffectCreated(7005.eid, 501.iid)
            val second = AnnotationBuilder.layeredEffectCreated(7006.eid, 501.iid)
            val attachment = AnnotationBuilder.attachmentCreated(501.iid, 502.iid)
            val result = AnnotationOrderEnforcer.enforce(listOf(attachment, first, complete, second, entry))
            result shouldBe listOf(complete, first, second, entry, attachment)
        }

        test("ambiguous or unrelated entry evidence cannot move a resolution effect outside its bracket") {
            val start = AnnotationBuilder.resolutionStart(501.iid, 900.grp)
            val complete = AnnotationBuilder.resolutionComplete(501.iid, 900.grp)
            val entry = AnnotationBuilder.zoneTransfer(501.iid, ZoneIds.STACK, ZoneIds.BATTLEFIELD, "Resolve")
            val other = AnnotationBuilder.zoneTransfer(502.iid, ZoneIds.STACK, ZoneIds.BATTLEFIELD, "Resolve")
            val layer = AnnotationBuilder.layeredEffectCreated(7005.eid, 501.iid)
            val ordinary = listOf(start, layer, complete)
            for (extra in listOf(listOf(other), listOf(entry, entry), listOf(complete, entry))) {
                val rows = ordinary + extra
                AnnotationOrderEnforcer.enforce(rows) shouldBe rows
            }
        }
    })
