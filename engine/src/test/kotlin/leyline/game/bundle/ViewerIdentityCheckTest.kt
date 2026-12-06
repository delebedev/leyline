package leyline.game.bundle

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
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
            seat: Int = 1,
        ) = GREToClientMessage
            .newBuilder()
            .setType(GREMessageType.GameStateMessage_695e)
            .addSystemSeatIds(seat)
            .setGameStateMessage(
                GameStateMessage
                    .newBuilder()
                    .setGameStateId(gsId)
                    .addAllGameObjects(objects)
                    .addAllAnnotations(annotations)
                    .addAllZones(zones),
            ).build()

        fun groupReq(
            vararg ids: Int,
            seat: Int = 1,
        ) = GREToClientMessage
            .newBuilder()
            .setType(GREMessageType.GroupReq_695e)
            .addSystemSeatIds(seat)
            .setGroupReq(GroupReq.newBuilder().addAllInstanceIds(ids.toList()))
            .build()

        fun violations(vararg batches: List<GREToClientMessage>): List<String> =
            InvariantChecker(InvariantSelection.only("viewer identity", InvariantCheck.ViewerIdentity))
                .apply { batches.forEach(::processAll) }
                .violations
                .map { it.message }

        test("a private object whose viewers exclude the receiving seat fails") {
            // protocol: IdentityAndZones.private-viewers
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

        test("a message addressed to both seats is checked for each of them") {
            // protocol: IdentityAndZones.private-viewers
            val bothSeats =
                gsm(1, listOf(opponentLibraryCard.toBuilder().setZoneId(ZoneIds.BATTLEFIELD).build()))
                    .toBuilder()
                    .addSystemSeatIds(2)
                    .build()
            val found = violations(listOf(bothSeats))
            assertSoftly {
                found shouldHaveSize 1
                found.first() shouldContain "seat 2 received private object 201"
            }
        }

        test("a notice sent to both seats does not settle a seat's pending identity") {
            // protocol: IdentityAndZones.hidden-identity
            val notice =
                GREToClientMessage
                    .newBuilder()
                    .setType(GREMessageType.PromptReq)
                    .addSystemSeatIds(2)
                    .addSystemSeatIds(1)
                    .build()
            violations(
                listOf(gsm(1, listOf(opponentLibraryCard)), notice, groupReq(201)),
            ).shouldBeEmpty()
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
            // protocol: IdentityAndZones.hidden-identity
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

        test("an ability grpid on a face-down object is not its identity") {
            val faceDown =
                GameObjectInfo
                    .newBuilder()
                    .setInstanceId(300)
                    .setGrpId(3)
                    .setType(GameObjectType.Card)
                    .setZoneId(ZoneIds.BATTLEFIELD)
                    .setVisibility(Visibility.Public)
                    .setIsFacedown(true)
                    .build()
            val grantedHaste =
                AnnotationInfo
                    .newBuilder()
                    .addType(AnnotationType.AddAbility_af5a)
                    .setAffectorId(7002)
                    .addAffectedIds(300)
                    .addDetails(KeyValuePairInfo.newBuilder().setKey(DetailKeys.GRPID).addValueInt32(9))
                    .build()

            violations(listOf(gsm(1, listOf(faceDown), listOf(grantedHaste)))) shouldBe emptyList()
        }

        test("a granted look names every seat that may look; a one-viewer candidate still needs a request") {
            // protocol: IdentityAndZones.hidden-identity
            val revealedTop =
                opponentLibraryCard
                    .toBuilder()
                    .clearViewers()
                    .addViewers(1)
                    .addViewers(2)
                    .build()
            assertSoftly {
                violations(listOf(gsm(1, listOf(revealedTop)))) shouldBe emptyList()
                // A prompt candidate projected for its viewer alone, as the #868 overlay did.
                violations(listOf(gsm(1, listOf(opponentLibraryCard)))) shouldHaveSize 1
            }
        }

        test("a seeded baseline gives the seat it was delivered to its zone viewers and face-down objects") {
            // protocol: IdentityAndZones.hidden-identity, ResolutionStart.grpid
            val revealedHand =
                ZoneInfo
                    .newBuilder()
                    .setZoneId(ZoneIds.P2_HAND)
                    .addViewers(2)
                    .addViewers(1)
                    .build()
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
            val resolution =
                AnnotationInfo
                    .newBuilder()
                    .addType(AnnotationType.ResolutionStart)
                    .setAffectorId(300)
                    .addAffectedIds(300)
                    .addDetails(KeyValuePairInfo.newBuilder().setKey(DetailKeys.GRPID).addValueInt32(7000))
                    .build()
            val handCard =
                opponentLibraryCard
                    .toBuilder()
                    .setZoneId(ZoneIds.P2_HAND)
                    .setVisibility(Visibility.Public)
                    .build()
            val checker = InvariantChecker(InvariantSelection.only("viewer identity", InvariantCheck.ViewerIdentity))
            checker.seedFull(
                GameStateMessage
                    .newBuilder()
                    .setType(GameStateType.Full)
                    .setGameStateId(1)
                    .addZones(revealedHand)
                    .addGameObjects(faceDown)
                    .build(),
                seatIds = listOf(1),
            )
            checker.processAll(listOf(gsm(2, listOf(handCard)), gsm(3, annotations = listOf(resolution))))

            val found = checker.violations.map { it.message }
            assertSoftly {
                found shouldHaveSize 1
                found.first() shouldContain "face-down object 300"
            }
        }

        test("an unexplained identity is reported at the next request without a batch end") {
            // protocol: IdentityAndZones.hidden-identity
            val checker = InvariantChecker(InvariantSelection.only("viewer identity", InvariantCheck.ViewerIdentity))
            checker.process(gsm(1, listOf(opponentLibraryCard)))
            checker.process(gsm(2))
            checker.process(groupReq(999))
            checker.process(groupReq(201))

            checker.violations.map { it.gsId } shouldBe listOf(1)
        }

        test("a request to one seat explains nothing another seat receives") {
            // protocol: IdentityAndZones.hidden-identity
            violations(listOf(groupReq(201, seat = 2), gsm(1, listOf(opponentLibraryCard)))) shouldHaveSize 1
        }
    })
