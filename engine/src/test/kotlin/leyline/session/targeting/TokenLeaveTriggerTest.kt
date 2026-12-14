package leyline.session.targeting

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import leyline.game.mapping.ZoneIds
import leyline.testkit.SessionTest
import leyline.testkit.after
import leyline.testkit.allAnnotations
import leyline.testkit.annotation
import leyline.testkit.detailInt
import leyline.testkit.gameStateMessages
import wotc.mtgo.gre.external.messaging.Messages.AllowCancel
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType

class TokenLeaveTriggerTest :
    SessionTest({
        // protocol: SelectTargetsReq.trigger-initial, AbilityInstanceDeleted.matches-created
        session(
            "A Munitions token stays deleted while its leave trigger chooses a target",
            fullControl = true,
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Ornithopter;Shatter
                humanbattlefield=Weapons Manufacturing;Mountain;Mountain
                humanlibrary=Mountain
                ailibrary=Forest
                """.trimIndent(),
        ) {
            castSpellByName("Ornithopter").shouldBeTrue()
            passUntil(maxPasses = 10) {
                allMessages.allAnnotations().any { AnnotationType.TokenCreated in it.typeList }
            }.shouldBeTrue()
            val munitionsId = human.battlefield.iid("Munitions")

            val shatter = after { castSpellByName("Shatter").shouldBeTrue() }.expectOneSelectTargetsReq()
            val triggerWindow =
                after {
                    selectTargets(listOf(munitionsId))
                    passUntil(maxPasses = 10) {
                        allMessages.any { it.hasSelectTargetsReq() && it.selectTargetsReq.sourceId != shatter.sourceId }
                    }.shouldBeTrue()
                }
            val trigger = triggerWindow.messages.single { it.hasSelectTargetsReq() && it.selectTargetsReq.sourceId != shatter.sourceId }
            val triggerId = trigger.selectTargetsReq.sourceId
            val frames = triggerWindow.messages.gameStateMessages()
            val objects = frames.flatMap { it.gameObjectsList }
            val triggerObject = objects.last { it.instanceId == triggerId && it.zoneId == ZoneIds.STACK }
            assertSoftly {
                frames.flatMap { it.diffDeletedInstanceIdsList } shouldContain munitionsId
                objects.filter { it.type == GameObjectType.Token && it.zoneId == ZoneIds.STACK }.shouldBeEmpty()
                triggerObject.type shouldBe GameObjectType.Ability
                triggerObject.parentId shouldBe munitionsId
                trigger.allowCancel shouldBe AllowCancel.No_a526
            }

            val resolution =
                after {
                    selectTargets(listOf(OPPONENT_SEAT))
                    passUntil(maxPasses = 10) { ai.life == 18 }.shouldBeTrue()
                }
            val annotations = resolution.messages.allAnnotations()
            val damage = annotations.annotation(AnnotationType.DamageDealt_af5a)
            val retired = annotations.annotation(AnnotationType.AbilityInstanceDeleted)
            assertSoftly {
                damage.affectorId shouldBe munitionsId
                damage.affectedIdsList shouldBe listOf(OPPONENT_SEAT)
                damage.detailInt("damage") shouldBe 2
                ai.life shouldBe 18
                retired.affectorId shouldBe munitionsId
                retired.affectedIdsList shouldBe listOf(triggerId)
            }
        }
    })
