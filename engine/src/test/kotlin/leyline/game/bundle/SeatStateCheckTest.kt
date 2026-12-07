package leyline.game.bundle

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.string.shouldContain
import leyline.UnitTag
import leyline.game.codes.DetailKeys
import leyline.game.mapping.ZoneIds
import wotc.mtgo.gre.external.messaging.Messages.*

class SeatStateCheckTest :
    FunSpec({
        tags(UnitTag)

        fun zone(
            zoneId: Int,
            type: ZoneType,
            vararg ids: Int,
        ) = ZoneInfo
            .newBuilder()
            .setZoneId(zoneId)
            .setType(type)
            .addAllObjectInstanceIds(ids.toList())
            .build()

        fun gsm(
            gsId: Int,
            type: GameStateType = GameStateType.Diff,
            zones: List<ZoneInfo> = emptyList(),
            annotations: List<AnnotationInfo> = emptyList(),
            deleted: List<Int> = emptyList(),
            objects: List<GameObjectInfo> = emptyList(),
        ) = GREToClientMessage
            .newBuilder()
            .setType(GREMessageType.GameStateMessage_695e)
            .addSystemSeatIds(1)
            .setGameStateMessage(
                GameStateMessage
                    .newBuilder()
                    .setType(type)
                    .setGameStateId(gsId)
                    .addAllZones(zones)
                    .addAllAnnotations(annotations)
                    .addAllDiffDeletedInstanceIds(deleted)
                    .addAllGameObjects(objects),
            ).build()

        fun renamed(
            orig: Int,
            new: Int,
        ) = AnnotationInfo
            .newBuilder()
            .addType(AnnotationType.ObjectIdChanged)
            .addAffectedIds(orig)
            .addDetails(KeyValuePairInfo.newBuilder().setKey(DetailKeys.ORIG_ID).addValueInt32(orig))
            .addDetails(KeyValuePairInfo.newBuilder().setKey(DetailKeys.NEW_ID).addValueInt32(new))
            .build()

        fun submitted(id: Int) =
            AnnotationInfo
                .newBuilder()
                .addType(AnnotationType.PlayerSubmittedTargets)
                .setAffectorId(1)
                .addAffectedIds(id)
                .build()

        fun violations(vararg messages: GREToClientMessage): List<String> =
            InvariantChecker(
                InvariantSelection.only(
                    "seat state",
                    InvariantCheck.ObjectIdChangedOrigin,
                    InvariantCheck.SubmittedTargetsObject,
                    InvariantCheck.TappedStateAgrees,
                ),
            ).apply { processAll(messages.toList()) }
                .violations
                .map { "${it.check}: ${it.message}" }

        fun land(tapped: Boolean) =
            GameObjectInfo
                .newBuilder()
                .setInstanceId(200)
                .setType(GameObjectType.Card)
                .setZoneId(ZoneIds.BATTLEFIELD)
                .setIsTapped(tapped)
                .build()

        fun tap(tapped: Int) =
            AnnotationInfo
                .newBuilder()
                .addType(AnnotationType.TappedUntappedPermanent)
                .addAffectedIds(200)
                .addDetails(KeyValuePairInfo.newBuilder().setKey(DetailKeys.TAPPED).addValueInt32(tapped))
                .build()

        val baseline = gsm(1, GameStateType.Full, listOf(zone(ZoneIds.STACK, ZoneType.Stack, 100)))

        test("a rename from an ability instance an earlier state deleted fails") {
            // protocol: ObjectIdChanged.orig-not-ended
            val found =
                violations(
                    baseline,
                    gsm(2, zones = listOf(zone(ZoneIds.STACK, ZoneType.Stack)), deleted = listOf(100)),
                    gsm(3, zones = listOf(zone(ZoneIds.STACK, ZoneType.Stack, 101)), annotations = listOf(renamed(100, 101))),
                )
            assertSoftly {
                found shouldHaveSize 1
                found.first() shouldContain "object_id_changed_origin: seat 1: ObjectIdChanged renames 100 -> 101"
            }
        }

        test("a rename from an instance an earlier state parked in Limbo fails") {
            // protocol: ObjectIdChanged.orig-not-ended
            violations(
                baseline,
                gsm(2, zones = listOf(zone(ZoneIds.STACK, ZoneType.Stack), zone(ZoneIds.LIMBO, ZoneType.Limbo, 100))),
                gsm(3, annotations = listOf(renamed(100, 101))),
            ) shouldHaveSize 1
        }

        test("a rename from a live instance, or one listed live again after it was retired, passes") {
            // protocol: ObjectIdChanged.orig-not-ended
            violations(
                baseline,
                gsm(
                    2,
                    zones = listOf(zone(ZoneIds.STACK, ZoneType.Stack, 102), zone(ZoneIds.LIMBO, ZoneType.Limbo, 100)),
                    annotations = listOf(renamed(100, 102)),
                ),
                gsm(3, zones = listOf(zone(ZoneIds.STACK, ZoneType.Stack, 100, 102))),
                gsm(4, annotations = listOf(renamed(100, 103))),
            ).shouldBeEmpty()
        }

        test("a Full state restating earlier rows is not checked") {
            violations(
                baseline,
                gsm(2, zones = listOf(zone(ZoneIds.STACK, ZoneType.Stack)), deleted = listOf(100)),
                gsm(3, GameStateType.Full, annotations = listOf(renamed(100, 101), submitted(100))),
            ).shouldBeEmpty()
        }

        test("submitted targets for a stack object the same state deletes fail") {
            // protocol: PlayerSubmittedTargets.object-held
            val found =
                violations(
                    baseline,
                    gsm(
                        2,
                        zones = listOf(zone(ZoneIds.STACK, ZoneType.Stack), zone(ZoneIds.LIMBO, ZoneType.Limbo, 100)),
                        annotations = listOf(submitted(100), renamed(100, 101)),
                        deleted = listOf(100),
                    ),
                )
            assertSoftly {
                found shouldHaveSize 1
                found.first() shouldContain "submitted_targets_object: seat 1: PlayerSubmittedTargets names 100, but this state deletes it"
            }
        }

        test("submitted targets for a stack object the stack stops listing, still held and not deleted, fail") {
            // protocol: PlayerSubmittedTargets.object-held
            val stackObject =
                GameObjectInfo
                    .newBuilder()
                    .setInstanceId(100)
                    .setZoneId(ZoneIds.STACK)
                    .build()
            val found =
                violations(
                    gsm(1, GameStateType.Full, listOf(zone(ZoneIds.STACK, ZoneType.Stack, 100)), objects = listOf(stackObject)),
                    gsm(2, zones = listOf(zone(ZoneIds.STACK, ZoneType.Stack)), annotations = listOf(submitted(100))),
                )
            assertSoftly {
                found shouldHaveSize 1
                found.first() shouldContain "submitted_targets_object: seat 1: PlayerSubmittedTargets names 100, but no live zone lists it"
            }
        }

        test("submitted targets for an instance no live zone lists, though nothing deletes it, fail") {
            // protocol: PlayerSubmittedTargets.object-held
            val found =
                violations(
                    baseline,
                    gsm(
                        2,
                        zones = listOf(zone(ZoneIds.STACK, ZoneType.Stack, 101), zone(ZoneIds.LIMBO, ZoneType.Limbo, 100)),
                        annotations = listOf(submitted(100)),
                    ),
                )
            assertSoftly {
                found shouldHaveSize 1
                found.first() shouldContain "submitted_targets_object: seat 1: PlayerSubmittedTargets names 100, but no live zone lists it"
            }
        }

        test("submitted targets for a stack object that stays on the stack pass") {
            // protocol: PlayerSubmittedTargets.object-held
            violations(baseline, gsm(2, annotations = listOf(submitted(100)))).shouldBeEmpty()
        }

        test("submitted targets are not judged before the seat has a baseline") {
            violations(gsm(1, annotations = listOf(submitted(100)))).shouldBeEmpty()
        }

        val landBaseline =
            gsm(1, GameStateType.Full, listOf(zone(ZoneIds.BATTLEFIELD, ZoneType.Battlefield, 200)), objects = listOf(land(false)))

        test("a tap announced for a permanent the state keeps untapped fails") {
            // protocol: TappedUntappedPermanent.agrees-with-object
            val found = violations(landBaseline, gsm(2, annotations = listOf(tap(1))))
            assertSoftly {
                found shouldHaveSize 1
                found.first() shouldContain "tapped_state_agrees: seat 1: TappedUntappedPermanent sets 200 tapped=1"
            }
        }

        test("a tap whose permanent is sent tapped, or a tap and untap in one state, passes") {
            // protocol: TappedUntappedPermanent.agrees-with-object
            assertSoftly {
                violations(landBaseline, gsm(2, annotations = listOf(tap(1)), objects = listOf(land(true)))).shouldBeEmpty()
                violations(landBaseline, gsm(2, annotations = listOf(tap(1), tap(0)))).shouldBeEmpty()
            }
        }

        test("a rename from a permanent whose id an earlier state moved to Limbo without resending it fails") {
            // protocol: ObjectIdChanged.orig-not-ended
            violations(
                landBaseline,
                gsm(2, zones = listOf(zone(ZoneIds.BATTLEFIELD, ZoneType.Battlefield), zone(ZoneIds.LIMBO, ZoneType.Limbo, 200))),
                gsm(3, annotations = listOf(renamed(200, 201))),
            ) shouldHaveSize 1
        }

        test("a tap for a permanent the same state moves to Limbo is not judged against its old object") {
            // protocol: TappedUntappedPermanent.agrees-with-object
            violations(
                landBaseline,
                gsm(
                    2,
                    zones = listOf(zone(ZoneIds.BATTLEFIELD, ZoneType.Battlefield), zone(ZoneIds.LIMBO, ZoneType.Limbo, 200)),
                    annotations = listOf(tap(1), renamed(200, 201)),
                ),
            ).shouldBeEmpty()
        }
    })
