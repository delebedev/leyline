package leyline.mechanics.ring

import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import leyline.game.mapping.ZoneIds
import leyline.testkit.SessionTest
import leyline.testkit.allGameObjects
import leyline.testkit.annotationsOfType
import leyline.testkit.deletedPersistentAnnotationIds
import leyline.testkit.detailInt
import leyline.testkit.persistentAnnotationsOfType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType

class RingLifecycleTest :
    SessionTest({
        session(
            "the Ring grows on the same object while the bearer is retained, changed, and removed",
            puzzleFile = "data/puzzles/ring-bearer-lifecycle.pzl",
        ) {
            val bear = human.battlefield.iid("Grizzly Bears")
            val elf = human.battlefield.iid("Llanowar Elves")

            castSpellByName("Claim the Precious").shouldBeTrue()
            selectTargets(listOf(ai.battlefield.iid("Centaur Courser")))
            passUntil(maxPasses = 8) { pendingPrompt()?.hasSelectNReq() == true }.shouldBeTrue()
            respondToSelectN(listOf(bear))
            passUntilResolved()

            val ring = allMessages.allGameObjects().last { it.type == GameObjectType.Emblem }
            ring.objectSourceGrpId shouldBe 87496
            ring.uniqueAbilitiesList.map { it.grpId } shouldBe listOf(169427)
            val first =
                allMessages
                    .persistentAnnotationsOfType(AnnotationType.Designation)
                    .single { it.detailInt("DesignationType") == 14 }
            first.affectorId shouldBe 1
            first.affectedIdsList shouldBe listOf(bear)

            val second = messageSnapshot()
            castSpellByName("Birthday Escape").shouldBeTrue()
            passUntil(maxPasses = 8) { pendingPrompt()?.hasSelectNReq() == true }.shouldBeTrue()
            respondToSelectN(listOf(bear))
            passUntilResolved()
            val grew = messagesSince(second).allGameObjects().last { it.type == GameObjectType.Emblem }
            grew.instanceId shouldBe ring.instanceId
            grew.parentId shouldBe ring.parentId
            grew.uniqueAbilitiesList.map { it.grpId } shouldBe listOf(169427, 169428)
            messagesSince(second).persistentAnnotationsOfType(AnnotationType.Designation).size shouldBe 0

            val third = messageSnapshot()
            castSpellByName("Birthday Escape").shouldBeTrue()
            passUntil(maxPasses = 8) { pendingPrompt()?.hasSelectNReq() == true }.shouldBeTrue()
            respondToSelectN(listOf(elf))
            passUntilResolved()
            val newBearer =
                messagesSince(third)
                    .persistentAnnotationsOfType(AnnotationType.Designation)
                    .single { it.detailInt("DesignationType") == 14 }
            newBearer.affectorId shouldBe 1
            newBearer.affectedIdsList shouldBe listOf(elf)
            messagesSince(third).deletedPersistentAnnotationIds() shouldContain first.id

            val remove = messageSnapshot()
            castSpellByName("Shock").shouldBeTrue()
            selectTargets(listOf(elf))
            passUntilResolved()
            messagesSince(remove).deletedPersistentAnnotationIds() shouldContain newBearer.id
        }

        session(
            "an attack by the only eligible bearer fires the Ring's second ability from Command",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Birthday Escape;Birthday Escape
                humanbattlefield=Island;Island;Grizzly Bears
                humanlibrary=Island;Swamp;Mountain
                ailibrary=Forest;Forest;Forest
            """,
        ) {
            val bearer = human.battlefield.iid("Grizzly Bears")
            repeat(2) {
                castSpellByName("Birthday Escape").shouldBeTrue()
                passUntilResolved()
            }
            val ring = allMessages.allGameObjects().last { it.type == GameObjectType.Emblem }
            ring.uniqueAbilitiesList.map { it.grpId } shouldBe listOf(169427, 169428)
            ring.parentId shouldBe
                allMessages
                    .annotationsOfType(AnnotationType.ZoneTransfer_af5a)
                    .first { it.detailsList.any { detail -> detail.key == "category" && "CastSpell" in detail.valueStringList } }
                    .affectedIdsList
                    .single()
            allMessages
                .persistentAnnotationsOfType(AnnotationType.Designation)
                .single { it.detailInt("DesignationType") == 14 }
                .affectedIdsList shouldBe listOf(bearer)

            passUntil(maxPasses = 12) { allMessages.any { it.hasDeclareAttackersReq() } }.shouldBeTrue()
            val attack = messageSnapshot()
            declareAttackers(listOf(bearer))
            passUntil(maxPasses = 8) {
                messagesSince(attack).allGameObjects().any { it.type == GameObjectType.Ability && it.parentId == ring.instanceId }
            }.shouldBeTrue()
            val messages = messagesSince(attack)
            val trigger = messages.allGameObjects().first { it.type == GameObjectType.Ability && it.parentId == ring.instanceId }
            trigger.grpId shouldBe 169428
            trigger.objectSourceGrpId shouldBe 87496
            messages
                .annotationsOfType(AnnotationType.AbilityInstanceCreated)
                .single { trigger.instanceId in it.affectedIdsList }
                .detailInt("source_zone") shouldBe ZoneIds.COMMAND
        }
    })
