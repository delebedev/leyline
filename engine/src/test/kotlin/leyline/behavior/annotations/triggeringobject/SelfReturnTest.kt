package leyline.behavior.annotations.triggeringobject

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import leyline.game.mapping.ZoneIds
import leyline.testkit.*
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

@FixturePinned
class SelfReturnTest :
    SessionTest({
        for (creature in listOf("Kitchen Finks", "Infernal Vessel", "Ministrant of Obligation")) {
            session(
                "death of $creature keeps the battlefield cause on both triggers",
                puzzle = """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanbattlefield=Mountain;Malakir Cullblade
                    humanhand=Shock
                    humanlibrary=Mountain;Mountain;Mountain
                    aibattlefield=$creature
                    ailibrary=Forest;Forest;Forest
                    """,
            ) {
                val old = instanceIdOf(creature, ai)
                val watcher = instanceIdOf("Malakir Cullblade")
                val messages =
                    after {
                        castSpellByName("Shock") shouldBe true
                        selectTargetsIterative(listOf(old))
                        submitTargets()
                        passUntilResolved(maxPasses = 20)
                    }.messages
                val grave =
                    messages
                        .annotationsOfType(
                            AnnotationType.ObjectIdChanged,
                        ).single { it.detailInt("orig_id") == old }
                        .detailInt("new_id")
                val created = messages.annotationsOfType(AnnotationType.AbilityInstanceCreated)
                val graveObject = messages.allGameObjects().first { it.instanceId == grave }
                // protocol: TriggeringObject.self-return
                for (source in listOf(old, watcher)) {
                    val birth = created.first { it.affectorId == source }
                    val ability = birth.affectedIdsList.single()
                    val frame = messages.gameStateMessages().first { birth in it.annotationsList }
                    val row =
                        frame.persistentAnnotationsList.single {
                            it.affectorId == ability &&
                                AnnotationType.TriggeringObject in it.typeList
                        }
                    if (source == old && creature != "Ministrant of Obligation") {
                        assertSoftly {
                            birth.detailInt("source_zone") shouldBe ZoneIds.BATTLEFIELD
                            frame.gameObjectsList.single { it.instanceId == ability }.parentId shouldBe source
                            row.affectedIdsList shouldBe listOf(old)
                            row.detailInt("source_zone") shouldBe ZoneIds.BATTLEFIELD
                            row.detailInt("NEW_OBJECT_ID") shouldBe graveObject.instanceId
                            frame.gameObjectsList.singleOrNull { it.instanceId == grave }?.zoneId shouldBe graveObject.zoneId
                        }
                        val returned =
                            messages
                                .annotationsOfType(
                                    AnnotationType.ObjectIdChanged,
                                ).single { it.detailInt("orig_id") == grave }
                                .detailInt("new_id")
                        messages.allGameObjects().first { it.instanceId == returned }.zoneId shouldBe ZoneIds.BATTLEFIELD
                    } else {
                        assertSoftly {
                            birth.detailInt("source_zone") shouldBe ZoneIds.BATTLEFIELD
                            frame.gameObjectsList.single { it.instanceId == ability }.parentId shouldBe source
                            row.affectedIdsList shouldBe listOf(old)
                            row.detailInt("source_zone") shouldBe ZoneIds.BATTLEFIELD
                            row.detailsList.any { it.key == "NEW_OBJECT_ID" } shouldBe false
                        }
                    }
                }
            }
        }

        session(
            "a land played and sacrificed in one update triggers from the battlefield",
            forgeCatalog = true,
            turns = 4,
            puzzle = """
                ActivePlayer=AI
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanlibrary=Plains;Plains;Plains
                aihand=Flagstones of Trokair;Harrow
                aibattlefield=Breeding Pool;Overgrown Tomb
                ailibrary=Plains;Forest;Island;Swamp;Plains;Plains;Forest
                """,
        ) {
            // The opponent plays Flagstones, then sacrifices it to Harrow before anyone gets priority.
            val frame =
                allMessages.gameStateMessages().first { state ->
                    state.annotationsList.any {
                        AnnotationType.ZoneTransfer_af5a in it.typeList &&
                            it.detailString("category") == "Sacrifice"
                    }
                }
            val moves = frame.annotationsList.filter { AnnotationType.ZoneTransfer_af5a in it.typeList }
            val played = moves.single { it.detailString("category") == "PlayLand" }.affectedIdsList.single()
            val row = frame.persistentAnnotationsList.single { AnnotationType.TriggeringObject in it.typeList }
            val birth =
                frame.annotationsList.single {
                    AnnotationType.AbilityInstanceCreated in it.typeList && row.affectorId in it.affectedIdsList
                }
            assertSoftly {
                birth.affectorId shouldBe played
                birth.detailInt("source_zone") shouldBe ZoneIds.BATTLEFIELD
                frame.gameObjectsList.single { it.instanceId == row.affectorId }.parentId shouldBe played
                row.affectedIdsList shouldBe listOf(played)
                row.detailInt("source_zone") shouldBe ZoneIds.BATTLEFIELD
            }
        }

        session(
            "persist from a sacrificed token does not publish a graveyard successor",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Kitchen Finks;Viscera Seer;Island;Island;Island
                humanhand=Quasiduplicate
                humanlibrary=Island;Island;Island
                ailibrary=Forest;Forest;Forest
                """,
            fullControl = true,
        ) {
            castSpellUntilSelectTargetsReq("Quasiduplicate")
            selectTargets(listOf(human.battlefield.iid("Kitchen Finks")))
            passUntilResolved()
            val token = human.creaturesInPlay.single { it.isToken }
            token.name shouldBe "Kitchen Finks"
            val old = human.battlefield.iid(token)

            val messages =
                after {
                    activateAbility("Viscera Seer") shouldBe true
                    respondToEffectCost(listOf(old))
                }.messages
            val handoff = messages.annotationsOfType(AnnotationType.ObjectIdChanged).single { it.detailInt("orig_id") == old }
            val birth = messages.annotationsOfType(AnnotationType.AbilityInstanceCreated).single { it.affectorId == old }
            val ability = birth.affectedIdsList.single()
            val frame = messages.gameStateMessages().single { birth in it.annotationsList }
            val row = frame.persistentAnnotationsList.single { it.affectorId == ability && AnnotationType.TriggeringObject in it.typeList }
            assertSoftly {
                messages.allGameObjects().none { it.instanceId == handoff.detailInt("new_id") } shouldBe true
                frame.gameObjectsList.single { it.instanceId == ability }.parentId shouldBe old
                row.affectedIdsList shouldBe listOf(handoff.detailInt("new_id"))
                row.detailInt("source_zone") shouldBe ZoneIds.BATTLEFIELD
                row.detailsList.none { it.key == "NEW_OBJECT_ID" } shouldBe true
            }
        }
    })
