package leyline.session.designations

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import leyline.bridge.types.SeatId
import leyline.game.annotations.AnnotationConstants
import leyline.game.codes.DetailKeys
import leyline.game.mapping.FrameIdResolver
import leyline.testkit.*
import leyline.testkit.SessionTest
import leyline.testkit.after
import leyline.testkit.gameStateMessages
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType

private const val SPEED_TRIGGER_GRP_ID = 355

/** Start your engines!: the speed trigger on the stack names the seat's speed holder as its source. */
// protocol: PlayerSpeed.stack-source
class PlayerSpeedStackSourceTest :
    SessionTest({

        session(
            "the speed trigger names the seat's TriggerHolder and speed then moves in place",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanspeed=3
                humanbattlefield=Mountain
                humanhand=Shock
                humanlibrary=Mountain
                ailibrary=Plains
                """.trimIndent(),
        ) {
            castSpellByName("Shock") shouldBe true
            val window =
                after {
                    selectTargets(listOf(2))
                    passUntilResolved()
                }
            val gsms = window.messages.gameStateMessages()
            val speedRows =
                gsms
                    .flatMap { it.persistentAnnotationsList }
                    .filter {
                        AnnotationType.Designation in it.typeList &&
                            it.detailInt(DetailKeys.DESIGNATION_TYPE) == AnnotationConstants.DESIGNATION_TYPE_PLAYER_SPEED
                    }
            val holderIid = FrameIdResolver.speedTriggerHolderIid(SeatId(1)).value
            val triggers =
                gsms
                    .flatMap { it.gameObjectsList }
                    .filter { it.type == GameObjectType.Ability && it.grpId == SPEED_TRIGGER_GRP_ID }
            val created =
                gsms
                    .flatMap { it.annotationsList }
                    .filter {
                        AnnotationType.AbilityInstanceCreated in it.typeList &&
                            it.affectedIdsList.any { id -> id in triggers.map { t -> t.instanceId } }
                    }
            assertSoftly {
                triggers.map { it.parentId }.toSet() shouldBe setOf(holderIid)
                triggers.map { it.objectSourceGrpId }.toSet() shouldBe setOf(5)
                created.map { it.affectorId }.toSet() shouldBe setOf(holderIid)
                created.map { it.detailInt(DetailKeys.SOURCE_ZONE) }.toSet() shouldBe setOf(30)
                triggers.shouldNotBeEmpty()
                speedRows.last().detailInt(DetailKeys.VALUE) shouldBe 4
                speedRows.last().affectedIdsList shouldBe listOf(1, holderIid)
                speedRows.map { it.id }.toSet() shouldHaveSize 1
            }
        }
    })
