package leyline.game.annotations

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.GrpId
import leyline.bridge.types.InstanceId
import leyline.bridge.types.ProjectionKey
import leyline.bridge.types.SeatId
import leyline.bridge.types.StackAbilityKey
import leyline.game.event.GameEvent
import leyline.game.iid
import leyline.game.mapping.ZoneIds
import leyline.game.state.InstanceIdRegistry
import leyline.testkit.detailInt
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GameObjectInfo
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.ZoneInfo
import wotc.mtgo.gre.external.messaging.Messages.ZoneType

private fun stackZone(
    zoneId: Int,
    type: ZoneType,
    vararg objectInstanceIds: Int,
): ZoneInfo =
    ZoneInfo
        .newBuilder()
        .setZoneId(zoneId)
        .setType(type)
        .also { b -> objectInstanceIds.forEach { b.addObjectInstanceIds(it) } }
        .build()

private fun stackContext(
    previousZones: Map<Int, Int>,
    keyLookup: (InstanceId) -> ProjectionKey?,
    idAllocator: (ForgeCardId) -> InstanceIdRegistry.IdReallocation,
    idLookup: (ProjectionKey) -> InstanceId,
    grpIdResolver: (ForgeCardId) -> GrpId = { GrpId(0) },
): ZoneTransferContext =
    ZoneTransferContext(
        previousZones = previousZones,
        keyLookup = keyLookup,
        idAllocator = idAllocator,
        idLookup = idLookup,
        grpIdResolver = grpIdResolver,
    )

class StackAbilityZoneTransferDetectorTest :
    FunSpec({
        tags(UnitTag)

        val sourceForgeId = ForgeCardId(42)
        val abilityForgeId = StackAbilityKey.FromCard(sourceForgeId)
        val sourceCardIid = 300
        val abilityIid = 500
        val cardGrpId = 12345

        fun abilityObject(
            instanceId: Int = abilityIid,
            grpId: Int = cardGrpId,
        ): GameObjectInfo =
            GameObjectInfo
                .newBuilder()
                .setInstanceId(instanceId)
                .setGrpId(grpId)
                .setZoneId(ZoneIds.STACK)
                .setOwnerSeatId(1)
                .setType(GameObjectType.Ability)
                .build()

        val keyLookup: (InstanceId) -> ProjectionKey? = { iid ->
            when (iid.value) {
                abilityIid -> abilityForgeId
                sourceCardIid -> sourceForgeId
                else -> null
            }
        }
        val idLookup: (ProjectionKey) -> InstanceId = { fid ->
            when {
                fid == sourceForgeId -> InstanceId(sourceCardIid)
                fid == abilityForgeId -> InstanceId(abilityIid)
                else -> InstanceId((fid as ForgeCardId).value + 1000)
            }
        }
        val noOpAllocator: (ForgeCardId) -> InstanceIdRegistry.IdReallocation = { fid ->
            InstanceIdRegistry.IdReallocation(InstanceId(fid.value), InstanceId(fid.value))
        }

        test("detectZoneTransfers finds new stack ability appearance") {
            val result =
                ZoneTransferDetector.detectZoneTransfers(
                    gameObjects = listOf(abilityObject()),
                    zones = listOf(stackZone(ZoneIds.STACK, ZoneType.Stack, abilityIid), stackZone(ZoneIds.LIMBO, ZoneType.Limbo)),
                    events = emptyList(),
                    context =
                        stackContext(
                            previousZones = mapOf(sourceCardIid to ZoneIds.BATTLEFIELD),
                            keyLookup = keyLookup,
                            idAllocator = noOpAllocator,
                            idLookup = idLookup,
                        ),
                )

            result.transfers.shouldBeEmpty()
            result.stackAbilityAppearances shouldHaveSize 1
            val appearance = result.stackAbilityAppearances[0]
            assertSoftly {
                appearance.abilityInstanceId shouldBe abilityIid
                appearance.sourceCardInstanceId shouldBe sourceCardIid
                appearance.sourceZoneId shouldBe ZoneIds.BATTLEFIELD
                appearance.grpId shouldBe cardGrpId
            }
        }

        test("entry trigger observes the source current zone before its cast event exists") {
            val source =
                GameObjectInfo
                    .newBuilder()
                    .setInstanceId(
                        sourceCardIid,
                    ).setZoneId(ZoneIds.BATTLEFIELD)
                    .setType(GameObjectType.Card)
                    .build()
            val result =
                ZoneTransferDetector.detectZoneTransfers(
                    gameObjects = listOf(abilityObject(), source),
                    zones = listOf(stackZone(ZoneIds.STACK, ZoneType.Stack, abilityIid), stackZone(ZoneIds.LIMBO, ZoneType.Limbo)),
                    events = emptyList(),
                    context =
                        stackContext(
                            previousZones = mapOf(sourceCardIid to ZoneIds.STACK),
                            keyLookup = keyLookup,
                            idAllocator = noOpAllocator,
                            idLookup = idLookup,
                        ).copy(stackAbilityLookup = { StackAbilitySourceFacts(sourceForgeId, false) }),
                )

            result.stackAbilityAppearances.single().sourceZoneId shouldBe ZoneIds.BATTLEFIELD
        }

        test("entry trigger of a source first seen in this frame names the source's zone") {
            // protocol: TriggeringObject.source-zone
            val source =
                GameObjectInfo
                    .newBuilder()
                    .setInstanceId(sourceCardIid)
                    .setZoneId(ZoneIds.BATTLEFIELD)
                    .setType(GameObjectType.Card)
                    .build()
            val result =
                ZoneTransferDetector.detectZoneTransfers(
                    gameObjects = listOf(abilityObject().toBuilder().setZoneId(ZoneIds.PENDING).build(), source),
                    zones = listOf(stackZone(ZoneIds.STACK, ZoneType.Stack), stackZone(ZoneIds.LIMBO, ZoneType.Limbo)),
                    events = emptyList(),
                    context =
                        stackContext(
                            previousZones = emptyMap(),
                            keyLookup = keyLookup,
                            idAllocator = noOpAllocator,
                            idLookup = idLookup,
                        ).copy(stackAbilityLookup = { StackAbilitySourceFacts(sourceForgeId, false) }),
                )

            result.stackAbilityAppearances.single().sourceZoneId shouldBe ZoneIds.BATTLEFIELD
        }

        test("on-stack entry trigger of a source first seen in this frame names the source's zone") {
            // protocol: TriggeringObject.source-zone
            val source =
                GameObjectInfo
                    .newBuilder()
                    .setInstanceId(sourceCardIid)
                    .setZoneId(ZoneIds.BATTLEFIELD)
                    .setType(GameObjectType.Card)
                    .build()
            val result =
                ZoneTransferDetector.detectZoneTransfers(
                    gameObjects = listOf(abilityObject(), source),
                    zones = listOf(stackZone(ZoneIds.STACK, ZoneType.Stack, abilityIid), stackZone(ZoneIds.LIMBO, ZoneType.Limbo)),
                    events = emptyList(),
                    context =
                        stackContext(
                            previousZones = emptyMap(),
                            keyLookup = keyLookup,
                            idAllocator = noOpAllocator,
                            idLookup = idLookup,
                        ).copy(stackAbilityLookup = { StackAbilitySourceFacts(sourceForgeId, false) }),
                )

            val appearance = result.stackAbilityAppearances.single()
            appearance.sourceZoneId shouldBe ZoneIds.BATTLEFIELD
            appearance.inPending shouldBe false
        }

        test("trigger of a source that left the battlefield in this frame names the battlefield") {
            // protocol: TriggeringObject.source-zone
            val oldIid = 299
            val source =
                GameObjectInfo
                    .newBuilder()
                    .setInstanceId(oldIid)
                    .setGrpId(cardGrpId)
                    .setZoneId(ZoneIds.P1_GRAVEYARD)
                    .setOwnerSeatId(1)
                    .setType(GameObjectType.Card)
                    .build()
            val leftKeyLookup: (InstanceId) -> ProjectionKey? = { iid ->
                if (iid.value == oldIid) sourceForgeId else keyLookup(iid)
            }
            val reallocating: (ForgeCardId) -> InstanceIdRegistry.IdReallocation = {
                InstanceIdRegistry.IdReallocation(InstanceId(oldIid), InstanceId(sourceCardIid))
            }
            val result =
                ZoneTransferDetector.detectZoneTransfers(
                    gameObjects = listOf(abilityObject().toBuilder().setZoneId(ZoneIds.PENDING).build(), source),
                    zones =
                        listOf(
                            stackZone(ZoneIds.STACK, ZoneType.Stack),
                            stackZone(ZoneIds.P1_GRAVEYARD, ZoneType.Graveyard, oldIid),
                            stackZone(ZoneIds.LIMBO, ZoneType.Limbo),
                        ),
                    events = emptyList(),
                    context =
                        stackContext(
                            previousZones = mapOf(oldIid to ZoneIds.BATTLEFIELD),
                            keyLookup = leftKeyLookup,
                            idAllocator = reallocating,
                            idLookup = idLookup,
                        ).copy(stackAbilityLookup = { StackAbilitySourceFacts(sourceForgeId, false) }),
                )

            result.transfers.single().newId shouldBe sourceCardIid
            result.stackAbilityAppearances.single().sourceZoneId shouldBe ZoneIds.BATTLEFIELD
        }

        test("pending leave trigger retains its battlefield source context") {
            val source =
                GameObjectInfo
                    .newBuilder()
                    .setInstanceId(
                        sourceCardIid,
                    ).setZoneId(ZoneIds.P1_GRAVEYARD)
                    .setType(GameObjectType.Card)
                    .build()
            val result =
                ZoneTransferDetector.detectZoneTransfers(
                    gameObjects = listOf(abilityObject(), source),
                    zones = listOf(stackZone(ZoneIds.STACK, ZoneType.Stack, abilityIid), stackZone(ZoneIds.LIMBO, ZoneType.Limbo)),
                    events = emptyList(),
                    context =
                        stackContext(
                            previousZones = mapOf(sourceCardIid to ZoneIds.BATTLEFIELD),
                            keyLookup = keyLookup,
                            idAllocator = noOpAllocator,
                            idLookup = idLookup,
                        ).copy(stackAbilityLookup = { StackAbilitySourceFacts(sourceForgeId, false) }),
                )

            result.stackAbilityAppearances.single().sourceZoneId shouldBe ZoneIds.BATTLEFIELD
        }

        test("detectZoneTransfers finds stack ability disappearance") {
            val result =
                detectStackAbilityDisappearance(hasFizzled = false, keyLookup, noOpAllocator, idLookup, sourceForgeId, cardGrpId)

            result.stackAbilityDisappearances shouldHaveSize 1
            val disappearance = result.stackAbilityDisappearances[0]
            assertSoftly {
                disappearance.abilityInstanceId shouldBe abilityIid
                disappearance.sourceCardInstanceId shouldBe sourceCardIid
                disappearance.grpId shouldBe cardGrpId
                disappearance.hasFizzled shouldBe false
            }
        }

        test("stack ability fizzle sets hasFizzled") {
            val result =
                detectStackAbilityDisappearance(hasFizzled = true, keyLookup, noOpAllocator, idLookup, sourceForgeId, cardGrpId)

            result.stackAbilityDisappearances shouldHaveSize 1
            result.stackAbilityDisappearances[0].hasFizzled shouldBe true
        }

        test("annotation shape for stack ability appearance") {
            val ann =
                AnnotationBuilder.abilityInstanceCreated(
                    abilityInstanceId = abilityIid.iid,
                    affectorId = sourceCardIid.iid,
                    sourceZoneId = ZoneIds.BATTLEFIELD,
                )

            assertSoftly {
                ann.typeList shouldBe listOf(AnnotationType.AbilityInstanceCreated)
                ann.affectorId shouldBe sourceCardIid
                ann.affectedIdsList shouldBe listOf(abilityIid)
                ann.detailInt("source_zone") shouldBe ZoneIds.BATTLEFIELD
            }
        }

        test("disappearance emits only AbilityInstanceDeleted") {
            val ann = AnnotationBuilder.abilityInstanceDeleted(abilityIid.iid, sourceCardIid.iid)

            assertSoftly {
                ann.typeList shouldBe listOf(AnnotationType.AbilityInstanceDeleted)
                ann.affectorId shouldBe sourceCardIid
                ann.affectedIdsList shouldBe listOf(abilityIid)
            }
        }

        test("regular spell on stack does not produce StackAbilityAppearance") {
            val spellObj =
                GameObjectInfo
                    .newBuilder()
                    .setInstanceId(600)
                    .setGrpId(99999)
                    .setZoneId(ZoneIds.STACK)
                    .setOwnerSeatId(1)
                    .setType(GameObjectType.Card)
                    .build()
            val result =
                ZoneTransferDetector.detectZoneTransfers(
                    gameObjects = listOf(spellObj),
                    zones = listOf(stackZone(ZoneIds.STACK, ZoneType.Stack, 600), stackZone(ZoneIds.LIMBO, ZoneType.Limbo)),
                    events = emptyList(),
                    context =
                        stackContext(
                            previousZones = emptyMap(),
                            keyLookup = { null },
                            idAllocator = noOpAllocator,
                            idLookup = { fid -> InstanceId((fid as ForgeCardId).value + 1000) },
                        ),
                )

            result.stackAbilityAppearances.shouldBeEmpty()
        }

        test("ability already on stack from previous diff is not re-detected") {
            val result =
                ZoneTransferDetector.detectZoneTransfers(
                    gameObjects = listOf(abilityObject()),
                    zones = listOf(stackZone(ZoneIds.STACK, ZoneType.Stack, abilityIid), stackZone(ZoneIds.LIMBO, ZoneType.Limbo)),
                    events = emptyList(),
                    context =
                        stackContext(
                            previousZones = mapOf(abilityIid to ZoneIds.STACK, sourceCardIid to ZoneIds.BATTLEFIELD),
                            keyLookup = keyLookup,
                            idAllocator = noOpAllocator,
                            idLookup = idLookup,
                        ),
                )

            result.stackAbilityAppearances.shouldBeEmpty()
            result.stackAbilityDisappearances.shouldBeEmpty()
        }

        test("same-source trigger appearances retain their exact Void classification") {
            val voidRuntimeId = 7
            val otherRuntimeId = 8
            val voidAbilityForgeId = StackAbilityKey.FromAbility(voidRuntimeId)
            val otherAbilityForgeId = StackAbilityKey.FromAbility(otherRuntimeId)
            val voidAbilityIid = 500
            val otherAbilityIid = 501
            val sourceIid = 300
            val sourceId = ForgeCardId(42)
            val objects =
                listOf(
                    abilityObject(instanceId = voidAbilityIid),
                    abilityObject(instanceId = otherAbilityIid),
                )
            val result =
                ZoneTransferDetector.detectZoneTransfers(
                    gameObjects = objects,
                    zones =
                        listOf(
                            stackZone(ZoneIds.STACK, ZoneType.Stack, voidAbilityIid, otherAbilityIid),
                            stackZone(ZoneIds.LIMBO, ZoneType.Limbo),
                        ),
                    events =
                        listOf(
                            GameEvent.SpellCast(
                                cardId = sourceId,
                                seatId = SeatId(1),
                                isAbility = true,
                                isTrigger = true,
                                abilityForgeId = otherRuntimeId,
                            ),
                            GameEvent.SpellCast(
                                cardId = sourceId,
                                seatId = SeatId(1),
                                voidTrigger = true,
                                isAbility = true,
                                isTrigger = true,
                                abilityForgeId = voidRuntimeId,
                            ),
                        ),
                    context =
                        stackContext(
                            previousZones = mapOf(sourceIid to ZoneIds.BATTLEFIELD),
                            keyLookup = { iid ->
                                when (iid.value) {
                                    voidAbilityIid -> voidAbilityForgeId
                                    otherAbilityIid -> otherAbilityForgeId
                                    sourceIid -> sourceId
                                    else -> null
                                }
                            },
                            idAllocator = noOpAllocator,
                            idLookup = { fid -> if (fid == sourceId) InstanceId(sourceIid) else InstanceId(0) },
                        ),
                )

            assertSoftly {
                result.stackAbilityAppearances.map { it.abilityInstanceId } shouldBe
                    listOf(voidAbilityIid, otherAbilityIid)
                result.stackAbilityAppearances.map { it.voidTrigger } shouldBe listOf(true, false)
            }
        }
    })

private fun detectStackAbilityDisappearance(
    hasFizzled: Boolean,
    keyLookup: (InstanceId) -> ProjectionKey?,
    idAllocator: (ForgeCardId) -> InstanceIdRegistry.IdReallocation,
    idLookup: (ProjectionKey) -> InstanceId,
    sourceForgeId: ForgeCardId,
    cardGrpId: Int,
): TransferResult =
    ZoneTransferDetector.detectZoneTransfers(
        gameObjects = emptyList(),
        zones = listOf(stackZone(ZoneIds.STACK, ZoneType.Stack), stackZone(ZoneIds.LIMBO, ZoneType.Limbo)),
        events = listOf(GameEvent.SpellResolved(cardId = sourceForgeId, hasFizzled = hasFizzled)),
        context =
            stackContext(
                previousZones = mapOf(500 to ZoneIds.STACK, 300 to ZoneIds.BATTLEFIELD),
                keyLookup = keyLookup,
                idAllocator = idAllocator,
                idLookup = idLookup,
                grpIdResolver = { fid -> GrpId(if (fid == sourceForgeId) cardGrpId else 0) },
            ),
    )
