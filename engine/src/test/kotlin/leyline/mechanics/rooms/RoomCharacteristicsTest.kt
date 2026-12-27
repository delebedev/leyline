package leyline.mechanics.rooms

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import leyline.testkit.*
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.CardColor

class RoomCharacteristicsTest :
    SessionTest({
        session(
            "unlocking Steaming Sauna restores both abilities and removes the hand limit",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Roaring Furnace // Steaming Sauna
                humanbattlefield=Mountain;Mountain;Island;Island;Island;Island;Island
                humanlibrary=Mountain;Mountain;Mountain
                ailibrary=Forest;Forest;Forest
                """,
            fullControl = true,
        ) {
            fun door(action: ActionType) =
                allMessages
                    .last { it.hasActionsAvailableReq() }
                    .actionsAvailableReq.actionsList
                    .single { it.actionType == action }
            val cast =
                after {
                    submitAction(door(ActionType.CastLeftRoom))
                    passUntil(maxPasses = 12) { game().stack.isEmpty }
                }.messages
            val iid = instanceIdOf("Roaring Furnace")
            val lock = cast.persistentAnnotationsOfType(AnnotationType.ModifiedCost).single()
            val hidden = lock.detailIntList(iid.toString())
            val furnace = cast.allGameObjects().last { it.instanceId == iid }
            assertSoftly {
                hidden.size shouldBe 2
                furnace.colorList.size shouldBe 1
                cast.persistentAnnotationsOfType(AnnotationType.MiscContinuousEffect).size shouldBe 0
            }
            val opened = after { submitAction(door(ActionType.CastRightRoom)) }.messages
            val frame = opened.gameStateMessages().single { lock.id in it.diffDeletedPersistentAnnotationIdsList }
            val whole = frame.gameObjectsList.single { it.instanceId == iid }
            val limit = frame.persistentAnnotationsList.single { AnnotationType.MiscContinuousEffect in it.typeList }
            assertSoftly {
                whole.colorList.size shouldBe 2
                whole.uniqueAbilitiesList.map { it.grpId } shouldBe furnace.uniqueAbilitiesList.map { it.grpId } + hidden
                limit.affectorId shouldBe iid
                limit.detailInt("MaxHandSize") shouldBe Int.MAX_VALUE
                frame.playersList.single { it.systemSeatNumber == 1 }.maxHandSize shouldBe Int.MAX_VALUE
            }
        }

        for (side in listOf(ActionType.CastLeftRoom, ActionType.CastRightRoom)) {
            session(
                "casting $side exposes just that half until the other door opens",
                puzzle = """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanhand=Unholy Annex // Ritual Chamber
                    humanbattlefield=Swamp;Swamp;Swamp;Swamp;Swamp;Swamp;Swamp;Swamp;Swamp
                    humanlibrary=Swamp;Swamp;Swamp
                    ailibrary=Forest;Forest;Forest
                    """,
                fullControl = true,
            ) {
                val offer =
                    allMessages
                        .last { it.hasActionsAvailableReq() }
                        .actionsAvailableReq.actionsList
                        .single { it.actionType == side }
                val cast =
                    after {
                        submitAction(offer)
                        passUntil(maxPasses = 12) { game().stack.isEmpty }
                    }.messages
                val (openFace, lockedFace) =
                    if (side == ActionType.CastLeftRoom) "Unholy Annex" to "Ritual Chamber" else "Ritual Chamber" to "Unholy Annex"
                val room = human.battlefield.card(openFace)
                val iid = human.battlefield.iid(room)
                val frame =
                    cast.gameStateMessages().single { msg ->
                        msg.persistentAnnotationsList.any {
                            AnnotationType.ModifiedCost in
                                it.typeList
                        }
                    }
                val row = frame.persistentAnnotationsList.single { AnnotationType.ModifiedCost in it.typeList }
                val half = frame.gameObjectsList.single { it.instanceId == iid }
                val cards = bridge.cardRepository
                val parent = cards.findByGrpId(half.grpId)!!
                val open = cards.findByGrpId(cards.findLinkedFaceByName(parent.grpId, openFace)!!)!!
                val locked = cards.findByGrpId(cards.findLinkedFaceByName(parent.grpId, lockedFace)!!)!!
                val parentAbilityIds = parent.abilityIds.map { it.first }
                val hidden = row.detailIntList(iid.toString())
                val visible = half.uniqueAbilitiesList.map { it.grpId }
                // protocol: ModifiedCost.self-envelope, ModifiedCost.removed-absent
                assertSoftly {
                    row.affectorId shouldBe iid
                    row.affectedIdsList shouldBe listOf(iid)
                    half.name shouldBe open.titleId
                    half.colorList shouldBe listOf(CardColor.Black_a3b0)
                    visible.filter { it in parentAbilityIds } shouldBe open.abilityIds.map { it.first }
                    hidden shouldBe locked.abilityIds.map { it.first }
                    row.typeList.toSet() shouldBe
                        setOf(
                            AnnotationType.ModifiedCost,
                            AnnotationType.ModifiedName,
                            AnnotationType.TextChange,
                            AnnotationType.RemoveAbility,
                            AnnotationType.LayeredEffect,
                        )
                    frame.annotationsList
                        .single {
                            AnnotationType.LayeredEffectCreated in it.typeList &&
                                it.affectedIdsList == listOf(row.detailInt("effect_id"))
                        }.affectorId shouldBe
                        iid
                    hidden.intersect(visible.toSet()) shouldBe emptySet()
                }
                val opened =
                    after {
                        submitAction(
                            allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq.actionsList.single {
                                it.instanceId ==
                                    iid &&
                                    it.actionType != side
                            },
                        )
                    }.messages
                val unlockFrame = opened.gameStateMessages().single { row.id in it.diffDeletedPersistentAnnotationIdsList }
                val whole = unlockFrame.gameObjectsList.single { it.instanceId == iid }
                val printed = whole.uniqueAbilitiesList.map { it.grpId }
                assertSoftly {
                    whole.grpId shouldBe half.grpId
                    whole.overlayGrpId shouldBe half.overlayGrpId
                    whole.name shouldBe parent.titleId
                    printed.filter { it in parentAbilityIds } shouldBe parentAbilityIds
                    printed.filterNot { it in parentAbilityIds } shouldBe visible.filterNot { it in parentAbilityIds }
                }
            }
        }
    })
