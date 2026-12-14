package leyline.behavior.mechanics.classenchantment

import forge.game.zone.ZoneType
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import leyline.testkit.after
import leyline.testkit.deletedPersistentAnnotationIds
import leyline.testkit.detailInt
import leyline.testkit.persistentAnnotationsOfType
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

@Suppress("MissingAssertSoftly") // Each level check gates the next game action.
class ClassLevelTest :
    SessionTest({
        // protocol: ClassLevel.permanent-level
        session(
            "Druid Class publishes each reached level and retires the row when it leaves",
            puzzleFile = "data/puzzles/druid-class-levels.pzl",
            forgeCatalog = false,
        ) {
            val classCard = human.getZone(ZoneType.Battlefield).cards.single { it.name == "Druid Class" }
            val classIid = instanceIdOf("Druid Class")

            fun levelUp() {
                val offered =
                    allMessages
                        .last { it.hasActionsAvailableReq() }
                        .actionsAvailableReq.actionsList
                        .single { it.instanceId == classIid && it.actionType == ActionType.Activate_add3 }
                submitAction(offered)
            }

            allMessages.persistentAnnotationsOfType(AnnotationType.ClassLevel).shouldBeEmpty()
            val level2Messages =
                after {
                    levelUp()
                    passUntilResolved()
                }.messages
            val level2 = level2Messages.persistentAnnotationsOfType(AnnotationType.ClassLevel).single()
            level2.detailInt("Level") shouldBe 2
            level2.affectorId shouldBe classIid
            level2.affectedIdsList shouldBe listOf(classIid)
            classCard.classLevel shouldBe 2

            val level3Messages =
                after {
                    levelUp()
                    passUntil(maxPasses = 15) { bridge.cutCoordinator.targeting.current() != null }.shouldBeTrue()
                }.messages
            val level3 = level3Messages.persistentAnnotationsOfType(AnnotationType.ClassLevel).single()
            level3.detailInt("Level") shouldBe 3
            level3.affectorId shouldBe classIid
            level3.affectedIdsList shouldBe listOf(classIid)
            level3Messages.deletedPersistentAnnotationIds() shouldContain level2.id
            classCard.classLevel shouldBe 3

            val forest = human.getZone(ZoneType.Battlefield).cards.first { it.name == "Forest" && !it.isTapped }
            selectTargets(listOf(bridge.instanceId(forest)))
            passUntilResolved()

            val removal =
                after {
                    castSpellByName("Naturalize").shouldBeTrue()
                    selectTargets(listOf(classIid))
                    passUntilResolved()
                }.messages
            removal.deletedPersistentAnnotationIds() shouldContain level3.id
        }
    })
