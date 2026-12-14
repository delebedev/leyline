package leyline.game.state

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.InstanceId
import leyline.bridge.types.SeatId
import leyline.game.annotations.AnnotationBuilder
import leyline.game.annotations.MechanicAnnotationResult
import leyline.game.annotations.MechanicAnnotations
import leyline.game.event.GameEvent
import leyline.game.iid
import leyline.game.mapping.ZoneIds
import leyline.game.state.EffectTracker
import leyline.game.state.PersistentAnnotationStore
import leyline.testkit.ValidatingMessageSink
import leyline.testkit.greMessage
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.GameStateType

/**
 * Persistent-stage annotation pipeline tests — computeBatch lifecycle,
 * DisplayCardUnderCard creation/cleanup, and exile source tracking.
 */
class PersistentAnnotationPipelineTest :
    FunSpec({

        tags(UnitTag)

        /** Identity resolver for unit tests — forgeCardId maps to forgeCardId + 1000. */
        fun testResolver(forgeCardId: ForgeCardId): InstanceId = InstanceId(forgeCardId.value + 1000)

        test("a same-batch attachment retirement remains valid without a viewer-visible create") {
            val attachment = AnnotationBuilder.attachment(111.iid, 108.iid)
            val batch =
                PersistentAnnotationStore.computeBatch(
                    currentActive = emptyMap(),
                    startPersistentId = 42,
                    effectPersistent = emptyList(),
                    effectDiff = EffectTracker.DiffResult(emptyList(), emptyList()),
                    transferPersistent = emptyList(),
                    mechanicResult =
                        MechanicAnnotationResult(
                            transient = emptyList(),
                            persistent = listOf(attachment),
                            detachedForgeCardIds = listOf(ForgeCardId(1)),
                        ),
                    resolveInstanceId = { 111.iid },
                    resolveForgeCardId = { if (it.value == 111) ForgeCardId(1) else null },
                )
            assertSoftly {
                batch.allAnnotations.shouldBeEmpty()
                batch.deletedIds shouldBe listOf(42)
            }
            val sink = ValidatingMessageSink()
            sink.send(
                listOf(
                    greMessage(
                        msgId = 1,
                        gsm =
                            GameStateMessage
                                .newBuilder()
                                .setType(GameStateType.Full)
                                .setGameStateId(1)
                                .build(),
                    ),
                ),
            )
            sink.send(
                listOf(
                    greMessage(
                        msgId = 2,
                        gsm =
                            GameStateMessage
                                .newBuilder()
                                .setType(GameStateType.Diff)
                                .setGameStateId(2)
                                .addAllPersistentAnnotations(batch.allAnnotations)
                                .addAllDiffDeletedPersistentAnnotationIds(batch.deletedIds)
                                .build(),
                    ),
                ),
            )
            sink.assertClean()
        }

        // -- DisplayCardUnderCard --

        test("a source with a tracked exile return marks the display temporary") {
            val events =
                listOf(
                    GameEvent.CardExiled(
                        cardId = ForgeCardId(80),
                        seatId = SeatId(1),
                        sourceCardId = ForgeCardId(90),
                        fromBattlefield = true,
                    ),
                )
            val result =
                MechanicAnnotations.mechanicAnnotations(
                    events,
                    idResolver = ::testResolver,
                    hasExileReturn = { source, affected -> source.value == 90 && affected.value == 80 },
                )

            result.transient.shouldBeEmpty()
            result.persistent.size shouldBe 1
            val ann = result.persistent[0]
            assertSoftly {
                ann.typeList shouldContain AnnotationType.DisplayCardUnderCard
                ann.affectorId shouldBe testResolver(ForgeCardId(90)).value
                ann.affectedIdsList shouldBe listOf(testResolver(ForgeCardId(80)).value)
            }
            val tmpZone = ann.detailsList.first { it.key == "TemporaryZoneTransfer" }
            tmpZone.getValueInt32(0) shouldBe 1
        }

        test("cardExiledFromHandWithSourceEmitsDisplayCardUnderCard") {
            val events =
                listOf(
                    GameEvent.CardExiled(
                        cardId = ForgeCardId(80),
                        seatId = SeatId(2),
                        sourceCardId = ForgeCardId(90),
                        fromBattlefield = false,
                    ),
                )
            val result = MechanicAnnotations.mechanicAnnotations(events, idResolver = ::testResolver)

            val ann = result.persistent.single()
            assertSoftly {
                ann.typeList shouldContain AnnotationType.DisplayCardUnderCard
                ann.affectorId shouldBe testResolver(ForgeCardId(90)).value
                ann.affectedIdsList shouldBe listOf(testResolver(ForgeCardId(80)).value)
            }
        }

        test("cardExiledWithoutSourceDoesNotEmitDisplayCardUnderCard") {
            val events =
                listOf(
                    GameEvent.CardExiled(cardId = ForgeCardId(80), seatId = SeatId(1)),
                )
            val result = MechanicAnnotations.mechanicAnnotations(events, idResolver = ::testResolver)
            result.transient.shouldBeEmpty()
            result.persistent.shouldBeEmpty()
        }

        test("cardDestroyedPopulatesExileSourceLeftPlay") {
            val events =
                listOf(
                    GameEvent.CardDestroyed(cardId = ForgeCardId(90), seatId = SeatId(1)),
                )
            val result = MechanicAnnotations.mechanicAnnotations(events, idResolver = ::testResolver)
            result.exileSourceLeftPlayForgeCardIds shouldBe listOf(ForgeCardId(90))
        }

        test("settled imprint replaces event displays and keeps independent retention") {
            val eventDisplay =
                AnnotationBuilder
                    .displayCardUnderCard(1090.iid, 1080.iid)
                    .toBuilder()
                    .setId(5)
                    .build()
            val unrelated =
                AnnotationBuilder
                    .displayCardUnderCard(1090.iid, 1081.iid)
                    .toBuilder()
                    .setId(6)
                    .build()
            val imprint = AnnotationBuilder.displayCardUnderCard(1090.iid, 1080.iid, temporaryZoneTransfer = null)
            val result =
                PersistentAnnotationStore.computeBatch(
                    currentActive = mapOf(5 to eventDisplay, 6 to unrelated),
                    startPersistentId = 10,
                    effectPersistent = emptyList(),
                    effectDiff = EffectTracker.DiffResult(emptyList(), emptyList()),
                    transferPersistent = emptyList(),
                    mechanicResult =
                        MechanicAnnotationResult(
                            transient = emptyList(),
                            persistent = listOf(eventDisplay.toBuilder().setId(0).build()),
                            perKindPersistent = mapOf(ImprintDisplayKind to listOf(imprint)),
                        ),
                    resolveInstanceId = ::testResolver,
                )
            val stable =
                PersistentAnnotationStore.computeBatch(
                    currentActive = result.allAnnotations.associateBy { it.id },
                    startPersistentId = result.nextPersistentId,
                    effectPersistent = emptyList(),
                    effectDiff = EffectTracker.DiffResult(emptyList(), emptyList()),
                    transferPersistent = emptyList(),
                    mechanicResult =
                        MechanicAnnotationResult(
                            transient = emptyList(),
                            persistent = emptyList(),
                            perKindPersistent = mapOf(ImprintDisplayKind to listOf(imprint)),
                        ),
                    previousImprintDisplayIds = result.imprintDisplayIds,
                    resolveInstanceId = ::testResolver,
                )
            val unlinked =
                PersistentAnnotationStore.computeBatch(
                    currentActive = stable.allAnnotations.associateBy { it.id },
                    startPersistentId = stable.nextPersistentId,
                    effectPersistent = emptyList(),
                    effectDiff = EffectTracker.DiffResult(emptyList(), emptyList()),
                    transferPersistent = emptyList(),
                    mechanicResult = MechanicAnnotationResult(transient = emptyList(), persistent = emptyList()),
                    previousImprintDisplayIds = stable.imprintDisplayIds,
                    resolveInstanceId = ::testResolver,
                )
            assertSoftly {
                result.deletedIds shouldBe listOf(5)
                result.allAnnotations shouldBe listOf(unrelated, imprint.toBuilder().setId(10).build())
                stable.deletedIds.shouldBeEmpty()
                stable.allAnnotations shouldBe result.allAnnotations
                unlinked.allAnnotations shouldBe listOf(unrelated)
                unlinked.deletedIds shouldBe listOf(10)
            }
        }

        test("an exile display retires when the affected card leaves even if the host stays") {
            val row =
                AnnotationBuilder
                    .displayCardUnderCard(affectorId = 1090.iid, instanceId = 1080.iid)
                    .toBuilder()
                    .setId(1)
                    .build()
            val result =
                PersistentAnnotationStore.computeBatch(
                    currentActive = mapOf(row.id to row),
                    startPersistentId = 2,
                    frame = FrameContext.INERT.copy(displayCardAffectors = setOf(1090), displayCardExileIds = emptySet()),
                    effectPersistent = emptyList(),
                    effectDiff = EffectTracker.DiffResult(emptyList(), emptyList()),
                    transferPersistent = emptyList(),
                    mechanicResult = MechanicAnnotationResult(transient = emptyList(), persistent = emptyList()),
                    resolveInstanceId = ::testResolver,
                )
            assertSoftly {
                result.allAnnotations.shouldBeEmpty()
                result.deletedIds shouldBe listOf(row.id)
            }
        }

        test("computeBatchRemovesDisplayCardUnderCardWhenSourceLeavesPlay") {
            val ann =
                AnnotationBuilder
                    .displayCardUnderCard(affectorId = 1090.iid, instanceId = 1080.iid)
                    .toBuilder()
                    .setId(5)
                    .build()
            val active = mapOf(5 to ann)
            val mechanicResult =
                MechanicAnnotationResult(
                    transient = emptyList(),
                    persistent = emptyList(),
                    exileSourceLeftPlayForgeCardIds = listOf(ForgeCardId(90)),
                )
            val result =
                PersistentAnnotationStore.computeBatch(
                    currentActive = active,
                    startPersistentId = 10,
                    effectPersistent = emptyList(),
                    effectDiff = EffectTracker.DiffResult(emptyList(), emptyList()),
                    transferPersistent = emptyList(),
                    mechanicResult = mechanicResult,
                    resolveInstanceId = { fid -> InstanceId(fid.value + 1000) },
                    // Reverse lookup: iid 1090 → forgeCardId 90 (inverse of testResolver)
                    resolveForgeCardId = { iid -> ForgeCardId(iid.value - 1000) },
                )
            result.allAnnotations.shouldBeEmpty()
            result.deletedIds shouldBe listOf(5)
        }

        test("computeBatchRemovesDisplayCardUnderCardAfterZoneTransferRealloc") {
            // Simulates the real bug: Banishing Light (forgeId=1) had iid 111 when
            // DisplayCardUnderCard was created. After destruction (BF→GY), its iid
            // was reallocated to 125. The reverse lookup resolves the OLD iid (111)
            // back to forgeCardId 1, matching the exileSourceLeftPlayForgeCardIds.
            val ann =
                AnnotationBuilder
                    .displayCardUnderCard(affectorId = 111.iid, instanceId = 116.iid)
                    .toBuilder()
                    .setId(3)
                    .build()
            val active = mapOf(3 to ann)
            val mechanicResult =
                MechanicAnnotationResult(
                    transient = emptyList(),
                    persistent = emptyList(),
                    exileSourceLeftPlayForgeCardIds = listOf(ForgeCardId(1)), // forgeCardId of Banishing Light
                )
            // Reverse lookup: old iid 111 → forgeCardId 1, new iid 125 → forgeCardId 1
            val forgeCardIdMap = mapOf(111 to 1, 125 to 1)
            val result =
                PersistentAnnotationStore.computeBatch(
                    currentActive = active,
                    startPersistentId = 10,
                    effectPersistent = emptyList(),
                    effectDiff = EffectTracker.DiffResult(emptyList(), emptyList()),
                    transferPersistent = emptyList(),
                    mechanicResult = mechanicResult,
                    resolveInstanceId = { fid -> InstanceId(fid.value + 1000) },
                    resolveForgeCardId = { iid -> forgeCardIdMap[iid.value]?.let { ForgeCardId(it) } },
                )
            result.allAnnotations.shouldBeEmpty()
            result.deletedIds shouldBe listOf(3)
        }

        test("computeBatchRemovesAttachmentAfterAuraZoneTransferRealloc") {
            val attachment =
                AnnotationBuilder
                    .attachment(auraIid = 111.iid, targetIid = 108.iid)
                    .toBuilder()
                    .setId(3)
                    .build()
            val result =
                PersistentAnnotationStore.computeBatch(
                    currentActive = mapOf(3 to attachment),
                    startPersistentId = 10,
                    effectPersistent = emptyList(),
                    effectDiff = EffectTracker.DiffResult(emptyList(), emptyList()),
                    transferPersistent = emptyList(),
                    mechanicResult =
                        MechanicAnnotationResult(
                            transient = emptyList(),
                            persistent = emptyList(),
                            detachedForgeCardIds = listOf(ForgeCardId(1)),
                        ),
                    // The detach event observes the post-transfer id 125.
                    resolveInstanceId = { InstanceId(125) },
                    // The attachment row still names the pre-transfer id 111.
                    resolveForgeCardId = { iid -> if (iid.value == 111) ForgeCardId(1) else null },
                )

            result.allAnnotations.shouldBeEmpty()
            result.deletedIds shouldBe listOf(3)
        }

        test("computeBatchKeepsAttachmentForDifferentDetachedAura") {
            val attachment =
                AnnotationBuilder
                    .attachment(auraIid = 111.iid, targetIid = 108.iid)
                    .toBuilder()
                    .setId(3)
                    .build()
            val result =
                PersistentAnnotationStore.computeBatch(
                    currentActive = mapOf(3 to attachment),
                    startPersistentId = 10,
                    effectPersistent = emptyList(),
                    effectDiff = EffectTracker.DiffResult(emptyList(), emptyList()),
                    transferPersistent = emptyList(),
                    mechanicResult =
                        MechanicAnnotationResult(
                            transient = emptyList(),
                            persistent = emptyList(),
                            detachedForgeCardIds = listOf(ForgeCardId(2)),
                        ),
                    resolveInstanceId = { InstanceId(125) },
                    resolveForgeCardId = { iid -> if (iid.value == 111) ForgeCardId(1) else null },
                )

            result.allAnnotations shouldBe listOf(attachment)
            result.deletedIds.shouldBeEmpty()
        }

        test("computeBatchRemovesStackEnteredZoneThisTurnOnResolve") {
            val stackAnn =
                AnnotationBuilder
                    .enteredZoneThisTurn(ZoneIds.STACK, 100.iid)
                    .toBuilder()
                    .setId(1)
                    .build()
            val battlefieldAnn =
                AnnotationBuilder
                    .enteredZoneThisTurn(ZoneIds.BATTLEFIELD, 200.iid)
                    .toBuilder()
                    .setId(2)
                    .build()

            val result =
                PersistentAnnotationStore.computeBatch(
                    currentActive = mapOf(1 to stackAnn, 2 to battlefieldAnn),
                    startPersistentId = 10,
                    frame = FrameContext.INERT.copy(resolvingStackIids = setOf(100)),
                    effectPersistent = emptyList(),
                    effectDiff = EffectTracker.DiffResult(emptyList(), emptyList()),
                    transferPersistent = emptyList(),
                    mechanicResult = MechanicAnnotationResult(transient = emptyList(), persistent = emptyList()),
                    resolveInstanceId = { fid -> InstanceId(fid.value + 1000) },
                )

            result.deletedIds shouldBe listOf(1)
            result.allAnnotations.map { it.id } shouldBe listOf(2)
        }
    })
