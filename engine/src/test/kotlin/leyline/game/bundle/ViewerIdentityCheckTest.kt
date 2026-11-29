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

class ViewerIdentityCheckTest :
    FunSpec({
        tags(UnitTag)

        val opponentLibraryCard =
            GameObjectInfo
                .newBuilder()
                .setInstanceId(201)
                .setGrpId(5000)
                .setType(GameObjectType.Card)
                .setZoneId(ZoneIds.P2_LIBRARY)
                .setOwnerSeatId(2)
                .setVisibility(Visibility.Private)
                .addViewers(1)
                .build()

        fun gsm(
            gsId: Int,
            objects: List<GameObjectInfo> = emptyList(),
            annotations: List<AnnotationInfo> = emptyList(),
            zones: List<ZoneInfo> = emptyList(),
        ) = GREToClientMessage
            .newBuilder()
            .setType(GREMessageType.GameStateMessage_695e)
            .addSystemSeatIds(1)
            .setGameStateMessage(
                GameStateMessage
                    .newBuilder()
                    .setGameStateId(gsId)
                    .addAllGameObjects(objects)
                    .addAllAnnotations(annotations)
                    .addAllZones(zones),
            ).build()

        fun groupReq(vararg ids: Int) =
            GREToClientMessage
                .newBuilder()
                .setType(GREMessageType.GroupReq_695e)
                .addSystemSeatIds(1)
                .setGroupReq(GroupReq.newBuilder().addAllInstanceIds(ids.toList()))
                .build()

        fun violations(vararg batches: List<GREToClientMessage>): List<String> =
            InvariantChecker(InvariantSelection.only("viewer identity", InvariantCheck.ViewerIdentity))
                .apply { batches.forEach(::processAll) }
                .violations
                .map { it.message }

        test("a private object whose viewers exclude the receiving seat fails") {
            val found =
                violations(
                    listOf(
                        gsm(
                            1,
                            listOf(
                                opponentLibraryCard
                                    .toBuilder()
                                    .setZoneId(ZoneIds.BATTLEFIELD)
                                    .clearViewers()
                                    .addViewers(2)
                                    .build(),
                            ),
                        ),
                    ),
                )
            assertSoftly {
                found shouldHaveSize 1
                found.first() shouldContain "private object 201"
            }
        }

        test("an annotation grpid keeps the face-down identity the seat was shown") {
            val faceDown =
                GameObjectInfo
                    .newBuilder()
                    .setInstanceId(300)
                    .setGrpId(3)
                    .setType(GameObjectType.Card)
                    .setZoneId(ZoneIds.STACK)
                    .setVisibility(Visibility.Public)
                    .setIsFacedown(true)
                    .build()

            fun resolution(grpId: Int) =
                AnnotationInfo
                    .newBuilder()
                    .addType(AnnotationType.ResolutionStart)
                    .setAffectorId(300)
                    .addAffectedIds(300)
                    .addDetails(KeyValuePairInfo.newBuilder().setKey(DetailKeys.GRPID).addValueInt32(grpId))
                    .build()

            val leaked = violations(listOf(gsm(1, listOf(faceDown), listOf(resolution(7000)))))
            assertSoftly {
                violations(listOf(gsm(1, listOf(faceDown), listOf(resolution(3))))).shouldBeEmpty()
                leaked shouldHaveSize 1
                leaked.first() shouldContain "face-down object 300"
            }
        }

        test("another seat's hidden card needs a request to the seat or a zone that lists it as viewer") {
            val unexplained = violations(listOf(gsm(1, listOf(opponentLibraryCard))))

            val revealedHand =
                ZoneInfo
                    .newBuilder()
                    .setZoneId(ZoneIds.P2_HAND)
                    .addViewers(2)
                    .addViewers(1)
                    .build()
            val handCard =
                opponentLibraryCard
                    .toBuilder()
                    .setZoneId(ZoneIds.P2_HAND)
                    .setVisibility(Visibility.Public)
                    .build()
            assertSoftly {
                unexplained shouldHaveSize 1
                unexplained.first() shouldContain "object 201"
                violations(listOf(gsm(1, listOf(opponentLibraryCard)), groupReq(201))).shouldBeEmpty()
                violations(listOf(groupReq(201)), listOf(gsm(2, listOf(opponentLibraryCard)))).shouldBeEmpty()
                violations(listOf(gsm(1, listOf(opponentLibraryCard)), groupReq(202))) shouldHaveSize 1
                violations(listOf(gsm(1, listOf(handCard), zones = listOf(revealedHand)))).shouldBeEmpty()
            }
        }
    })
