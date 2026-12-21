package leyline.mechanics.omen

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.bridge.types.InstanceId
import leyline.game.mapping.ZoneIds
import leyline.testkit.FixturePinned
import leyline.testkit.SessionTest
import leyline.testkit.allAnnotations
import leyline.testkit.allGameObjects
import leyline.testkit.detail
import leyline.testkit.detailInt
import leyline.testkit.detailIntList
import leyline.testkit.detailString
import leyline.testkit.gameStateMessages
import leyline.testkit.performAction
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType

@FixturePinned
class OmenLifecycleTest :
    SessionTest({
        fun AnnotationInfo.isType(type: AnnotationType): Boolean = type in typeList

        session(
            "Riling Dawnbreaker Omen face follows hand stack library lifecycle",
            puzzleFile = "data/puzzles/omen-riling-dawnbreaker.pzl",
        ) {
            val handParentIid = human.hand.iid("Riling Dawnbreaker")
            val handCompanion =
                accumulator.objects.values.single {
                    it.type == GameObjectType.Omen_a4aa && it.zoneId == ZoneIds.P1_HAND
                }
            accumulator.zones
                .getValue(ZoneIds.P1_HAND)
                .objectInstanceIdsList shouldNotContain handCompanion.instanceId
            val omenAction =
                allMessages
                    .asReversed()
                    .first { it.hasActionsAvailableReq() }
                    .actionsAvailableReq.actionsList
                    .single { it.actionType == ActionType.CastOmen && it.instanceId == handParentIid }

            val lifecycleStart = messageSnapshot()
            send(
                submitWithGsId(
                    performAction {
                        actionType = ActionType.CastOmen
                        instanceId = omenAction.instanceId
                    },
                ),
            )
            drainSink()

            val castMessages = messagesSince(lifecycleStart)
            val stackCard =
                castMessages.allGameObjects().single {
                    it.type == GameObjectType.Card && it.zoneId == ZoneIds.STACK && it.grpId == 95537
                }
            val stackCompanion =
                castMessages.allGameObjects().single {
                    it.type == GameObjectType.Omen_a4aa && it.zoneId == ZoneIds.STACK
                }
            val castAnnotations = castMessages.allAnnotations()
            val castObjectIdChanged =
                castAnnotations.single {
                    it.isType(AnnotationType.ObjectIdChanged) && it.detailInt("orig_id") == handParentIid
                }
            val acceptedOmen =
                castAnnotations.single {
                    it.isType(AnnotationType.UserActionTaken) && it.detailInt("actionType") == ActionType.CastOmen.number
                }

            // protocol: CastOmen.accepted, Omen.face-identity, Omen.stack-face, Omen.remap
            assertSoftly {
                stackCompanion.parentId shouldBe stackCard.instanceId
                stackCompanion.grpId shouldBe 95537
                stackCompanion.instanceId shouldNotBe handCompanion.instanceId
                castMessages.gameStateMessages().flatMap { it.diffDeletedInstanceIdsList } shouldContain handCompanion.instanceId
                castMessages
                    .gameStateMessages()
                    .flatMap { it.zonesList }
                    .first { it.zoneId == ZoneIds.STACK }
                    .objectInstanceIdsList shouldNotContain stackCompanion.instanceId
                castAnnotations.indexOf(castObjectIdChanged) shouldBe 0
                acceptedOmen.detailInt("abilityGrpId") shouldBe 0
            }

            passUntil(maxPasses = 15) {
                human.getZone(ZoneType.Library).cards.any { it.name == "Riling Dawnbreaker" } &&
                    human.getZone(ZoneType.Battlefield).cards.any { it.isToken && "Soldier" in it.name }
            }.shouldBeTrue()

            val lifecycleMessages = messagesSince(lifecycleStart)
            val lifecycleObjects = lifecycleMessages.allGameObjects()
            val libraryParent =
                lifecycleObjects.singleOrNull {
                    it.type == GameObjectType.Card && it.zoneId == ZoneIds.P1_LIBRARY && it.grpId == 95536
                } ?: error("No library parent; objects=${lifecycleObjects.map { Triple(it.instanceId, it.grpId, it.zoneId) }}")
            val libraryCompanion =
                lifecycleObjects.singleOrNull {
                    it.type == GameObjectType.Omen_a4aa && it.zoneId == ZoneIds.P1_LIBRARY
                } ?: error("No library companion; objects=${lifecycleObjects.map { Triple(it.instanceId, it.type, it.zoneId) }}")
            val annotations = lifecycleMessages.allAnnotations()
            val shuffle =
                annotations.singleOrNull { it.isType(AnnotationType.Shuffle) }
                    ?: error("No Shuffle; types=${annotations.flatMap { it.typeList }}")
            val resolutionComplete =
                annotations.singleOrNull {
                    it.isType(AnnotationType.ResolutionComplete) && it.detailInt("grpid") == 95537
                } ?: error("No Omen ResolutionComplete; types=${annotations.flatMap { it.typeList }}")
            val resolveObjectIdChanged =
                annotations.singleOrNull {
                    it.isType(AnnotationType.ObjectIdChanged) && it.detailInt("orig_id") == stackCard.instanceId
                } ?: error(
                    "No resolve ObjectIdChanged; stack=${stackCard.instanceId}, changes=${annotations.filter {
                        it.isType(AnnotationType.ObjectIdChanged)
                    }.map { it.detailsList.associate { detail -> detail.key to detail.valueInt32List } }}",
                )
            val shuffleMessage = lifecycleMessages.gameStateMessages().single { gsm -> shuffle in gsm.annotationsList }
            val libraryZone = shuffleMessage.zonesList.single { it.zoneId == ZoneIds.P1_LIBRARY }
            val deletedIds = lifecycleMessages.gameStateMessages().flatMap { it.diffDeletedInstanceIdsList }
            val parentTransfers =
                annotations.filter {
                    it.isType(AnnotationType.ZoneTransfer_af5a) && libraryParent.instanceId in it.affectedIdsList
                }

            // protocol: CastOmen.library-return
            assertSoftly {
                parentTransfers.size shouldBe 1
                parentTransfers.single().detailInt("zone_src") shouldBe ZoneIds.STACK
                parentTransfers.single().detailInt("zone_dest") shouldBe ZoneIds.P1_LIBRARY
                parentTransfers.single().detailString("category") shouldBe "Resolve"
                annotations.none {
                    it.isType(AnnotationType.ZoneTransfer_af5a) &&
                        it.detail("zone_dest")?.getValueInt32(0) == ZoneIds.P1_GRAVEYARD
                } shouldBe true
                libraryParent.instanceId shouldBe resolveObjectIdChanged.detailInt("new_id")
                libraryCompanion.parentId shouldBe libraryParent.instanceId
                libraryCompanion.grpId shouldBe 95537
                libraryCompanion.instanceId shouldNotBe stackCompanion.instanceId
                libraryZone.objectInstanceIdsList shouldNotContain libraryCompanion.instanceId
                deletedIds shouldContain stackCompanion.instanceId
                deletedIds shouldContain libraryParent.instanceId
                deletedIds shouldContain libraryCompanion.instanceId
                deletedIds.count { it == libraryParent.instanceId } shouldBe 1
                deletedIds.count { it == libraryCompanion.instanceId } shouldBe 1
                shuffle.affectorId shouldBe stackCard.instanceId
                shuffle.detailIntList("OldIds").size shouldBe 5
                shuffle.detailIntList("NewIds") shouldBe libraryZone.objectInstanceIdsList
                shuffle.detailIntList("OldIds").toSet().intersect(shuffle.detailIntList("NewIds").toSet()) shouldBe emptySet()
                // protocol: Shuffle.arrival-retired
                shuffle.detailIntList("OldIds") shouldContain libraryParent.instanceId
                libraryZone.objectInstanceIdsList shouldNotContain libraryParent.instanceId
                shuffleMessage.gameObjectsList.filter { it.zoneId == ZoneIds.P1_LIBRARY }.map { it.instanceId }.forEach {
                    shuffle.detailIntList("NewIds") shouldNotContain it
                }
                annotations.indexOf(resolutionComplete) shouldBeLessThan annotations.indexOf(shuffle)
                annotations.indexOf(parentTransfers.single()) shouldBeLessThan annotations.indexOf(shuffle)
                // protocol: Shuffle.separate-gsm
                val states = lifecycleMessages.gameStateMessages()
                val arrivalMessage = states[states.indexOf(shuffleMessage) - 1]
                arrivalMessage.annotationsList shouldContain parentTransfers.single()
                arrivalMessage.zonesList.single { it.zoneId == ZoneIds.P1_LIBRARY }.objectInstanceIdsList shouldContain
                    libraryParent.instanceId
                shuffleMessage.diffDeletedInstanceIdsList shouldContain libraryParent.instanceId
            }
        }

        session(
            "Riling Dawnbreaker main face preserves its Omen companion through resolution",
            puzzleFile = "data/puzzles/omen-riling-dawnbreaker.pzl",
        ) {
            val handParentIid = human.hand.iid("Riling Dawnbreaker")
            val handCardId = checkNotNull(bridge.getForgeCardId(InstanceId(handParentIid)))
            bridge.setSelectedSpellGrpId(handCardId, 95537)
            val castAction =
                allMessages
                    .asReversed()
                    .first { it.hasActionsAvailableReq() }
                    .actionsAvailableReq.actionsList
                    .single { it.actionType == ActionType.Cast && it.instanceId == handParentIid }

            val lifecycleStart = messageSnapshot()
            send(
                submitWithGsId(
                    performAction {
                        actionType = ActionType.Cast
                        instanceId = castAction.instanceId
                    },
                ),
            )
            drainSink()
            val castMessages = messagesSince(lifecycleStart)
            val stackParent =
                castMessages.allGameObjects().single {
                    it.type == GameObjectType.Card && it.zoneId == ZoneIds.STACK && it.grpId == 95536
                }
            val stackCompanion =
                castMessages.allGameObjects().single {
                    it.type == GameObjectType.Omen_a4aa && it.zoneId == ZoneIds.STACK
                }

            passUntil(maxPasses = 15) {
                human.getZone(ZoneType.Battlefield).cards.any { it.name == "Riling Dawnbreaker" }
            }.shouldBeTrue()

            val battlefieldParent =
                accumulator.objects.values.single {
                    it.type == GameObjectType.Card && it.zoneId == ZoneIds.BATTLEFIELD && it.grpId == 95536
                }
            val battlefieldCompanion =
                accumulator.objects.values.single {
                    it.type == GameObjectType.Omen_a4aa && it.zoneId == ZoneIds.BATTLEFIELD
                }
            assertSoftly {
                stackCompanion.parentId shouldBe stackParent.instanceId
                battlefieldParent.instanceId shouldBe stackParent.instanceId
                battlefieldCompanion.instanceId shouldBe stackCompanion.instanceId
                battlefieldCompanion.parentId shouldBe battlefieldParent.instanceId
                accumulator.zones
                    .getValue(ZoneIds.BATTLEFIELD)
                    .objectInstanceIdsList shouldNotContain battlefieldCompanion.instanceId
            }
        }
    })
