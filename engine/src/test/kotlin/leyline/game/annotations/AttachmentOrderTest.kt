package leyline.game.annotations

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.types.shouldBeSameInstanceAs
import leyline.UnitTag
import leyline.game.eid
import leyline.game.grp
import leyline.game.iid

class AttachmentOrderTest :
    FunSpec({

        tags(UnitTag)

        // protocol: AnnotationOrdering.attach-before-effect
        test("an ability that attaches its source keeps the attachment first when its resolution started in an earlier frame") {
            val attached = AnnotationBuilder.attachmentCreated(298.iid, 354.iid)
            val effect = AnnotationBuilder.layeredEffectCreated(7008.eid, 298.iid)
            val complete = AnnotationBuilder.resolutionComplete(353.iid, 188803.grp)
            val deleted = AnnotationBuilder.abilityInstanceDeleted(353.iid, 298.iid)
            val input = listOf(attached, effect, complete, deleted)

            assertSoftly {
                AnnotationOrderEnforcer.cycle(input).shouldBeNull()
                AnnotationOrderEnforcer.enforce(input) shouldBeSameInstanceAs input
            }
        }
    })
