package leyline.game.bundle

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import leyline.UnitTag
import leyline.game.InMemoryCardRepository
import leyline.game.codes.DetailKeys
import leyline.game.data.CardData
import leyline.game.data.CardRepository
import leyline.game.mapping.ZoneIds
import leyline.game.snapshot.LinkedFaceRole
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

        val adventure =
            opponentLibraryCard
                .toBuilder()
                .setType(GameObjectType.Adventure_a4aa)
                .setInstanceId(202)
                .setGrpId(5001)
                .setParentId(opponentLibraryCard.instanceId)
                .build()

        fun library(vararg ids: Int) =
            ZoneInfo
                .newBuilder()
                .setZoneId(ZoneIds.P2_LIBRARY)
                .addAllObjectInstanceIds(ids.toList())
                .build()

        fun searchReq(
            vararg ids: Int,
            gsId: Int = 1,
            seat: Int = 1,
            zoneId: Int = ZoneIds.P2_LIBRARY,
            sought: List<Int> = emptyList(),
        ) = GREToClientMessage
            .newBuilder()
            .setType(GREMessageType.SearchReq_695e)
            .setGameStateId(gsId)
            .addSystemSeatIds(seat)
            .setSearchReq(
                SearchReq
                    .newBuilder()
                    .addZonesToSearch(zoneId)
                    .addAllItemsToSearch(ids.toList())
                    .addAllItemsSought(sought),
            ).build()

        fun gsm(
            gsId: Int,
            objects: List<GameObjectInfo> = emptyList(),
            annotations: List<AnnotationInfo> = emptyList(),
            zones: List<ZoneInfo> = emptyList(),
            seat: Int = 1,
            type: GameStateType = GameStateType.None_acfa,
        ) = GREToClientMessage
            .newBuilder()
            .setType(GREMessageType.GameStateMessage_695e)
            .addSystemSeatIds(seat)
            .setGameStateMessage(
                GameStateMessage
                    .newBuilder()
                    .setGameStateId(gsId)
                    .setType(type)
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

        val adventureRole = LinkedFaceRole.Adventure
        val parentData =
            CardData(
                grpId = opponentLibraryCard.grpId,
                titleId = 0,
                power = "",
                toughness = "",
                colors = emptyList(),
                types = emptyList(),
                subtypes = emptyList(),
                supertypes = emptyList(),
                abilityIds = emptyList(),
                manaCost = emptyList(),
                linkedFaceType = adventureRole.parentLinkedType,
                linkedFaceGrpIds = listOf(adventure.grpId),
            )
        val adventureData =
            parentData.copy(
                grpId = adventure.grpId,
                linkedFaceType = adventureRole.faceLinkedType,
                linkedFaceGrpIds = listOf(parentData.grpId),
            )

        fun catalog(vararg rows: CardData): CardRepository {
            val repo = InMemoryCardRepository()
            rows.forEach { repo.registerData(it, "Card ${it.grpId}") }
            return repo
        }

        val linkedFaceCatalog = catalog(parentData, adventureData)
        val viewerIdentity = InvariantSelection.only("viewer identity", InvariantCheck.ViewerIdentity)

        fun violations(
            vararg batches: List<GREToClientMessage>,
            cardRepository: CardRepository? = linkedFaceCatalog,
        ): List<String> =
            InvariantChecker(viewerIdentity, cardRepository)
                .apply { batches.forEach(::processAll) }
                .violations
                .map { it.message }

        test("an unauthorized library disclosure fails even when a search request names the object") {
            val id = opponentLibraryCard.instanceId
            val grpId = opponentLibraryCard.grpId
            val resolution =
                AnnotationInfo
                    .newBuilder()
                    .addType(AnnotationType.ResolutionStart)
                    .setAffectorId(id)
                    .addDetails(KeyValuePairInfo.newBuilder().setKey(DetailKeys.GRPID).addValueInt32(grpId))
                    .build()
            val batch = listOf(gsm(1, listOf(opponentLibraryCard), listOf(resolution)), searchReq(id))
            val diagnostic = ViewerIdentityCheck(linkedFaceCatalog)
            val found = mutableListOf<String>()

            violations(batch).shouldBeEmpty()
            batch.forEach { diagnostic.checkLibraryDisclosure(it, seat = 1, hiddenLibraryIds = setOf(id)) { _, error -> found += error } }
            found shouldBe
                listOf(
                    "seat 1 received grpId $grpId for hidden library object $id",
                    "seat 1 received grpid $grpId in ${resolution.typeList} for hidden library object $id",
                    "seat 1 received hidden library candidate $id in ${batch.last().type}",
                )
        }

        test("an own library card the seat may not know needs a request in its batch that offers it or searches") {
            val card =
                opponentLibraryCard
                    .toBuilder()
                    .setInstanceId(301)
                    .setZoneId(ZoneIds.P1_LIBRARY)
                    .setOwnerSeatId(1)
                    .build()
            val shown = gsm(1, listOf(card))

            fun ownLibraryViolations(
                batch: List<GREToClientMessage>,
                hidden: Set<Int>? = setOf(card.instanceId),
            ) = InvariantChecker(InvariantSelection.only("library", InvariantCheck.LibraryKnowledge))
                .apply { checkLibraryKnowledge(batch, seat = 1) { hidden?.let { LibraryKnowledge(it, choiceOffered = false) } } }
                .violations
                .map { it.message }

            assertSoftly {
                ownLibraryViolations(listOf(shown)) shouldBe
                    listOf("seat 1 received grpId ${card.grpId} for hidden library object ${card.instanceId}")
                ownLibraryViolations(listOf(shown, groupReq(card.instanceId))).shouldBeEmpty()
                ownLibraryViolations(listOf(shown, searchReq(999, zoneId = ZoneIds.P1_LIBRARY))).shouldBeEmpty()
                ownLibraryViolations(listOf(shown, searchReq(999, zoneId = ZoneIds.P2_LIBRARY))).size shouldBe 1
                ownLibraryViolations(listOf(shown), hidden = null).shouldBeEmpty()
                violations(listOf(shown)).shouldBeEmpty()
            }
        }

        test("while Forge offers a choice, only what it lets the seat see may reach it from any library") {
            // A misclassified search names the whole library, so it looks like a real search.
            val offered = opponentLibraryCard.toBuilder().setInstanceId(401).build()
            val unoffered = opponentLibraryCard.toBuilder().setInstanceId(402).build()

            fun choiceViolations(
                batch: List<GREToClientMessage>,
                hidden: Set<Int> = setOf(402),
            ) = InvariantChecker(InvariantSelection.only("library", InvariantCheck.LibraryKnowledge))
                .apply { checkLibraryKnowledge(batch, seat = 1) { LibraryKnowledge(hidden, choiceOffered = true) } }
                .violations
                .map { it.message }

            assertSoftly {
                choiceViolations(listOf(gsm(1, listOf(offered)), searchReq(401, zoneId = ZoneIds.P2_LIBRARY))).shouldBeEmpty()
                choiceViolations(listOf(gsm(1, listOf(offered, unoffered)), searchReq(401, 402, zoneId = ZoneIds.P2_LIBRARY))) shouldBe
                    listOf(
                        "seat 1 received grpId ${unoffered.grpId} for hidden library object 402",
                        "seat 1 received hidden library candidate 402 in ${GREMessageType.SearchReq_695e}",
                    )
                // A search of the seat's own library does not let it see more than Forge offered.
                val own =
                    offered
                        .toBuilder()
                        .setInstanceId(403)
                        .setZoneId(ZoneIds.P1_LIBRARY)
                        .setOwnerSeatId(1)
                        .build()
                choiceViolations(listOf(gsm(1, listOf(own)), searchReq(403, zoneId = ZoneIds.P1_LIBRARY)), hidden = setOf(403)) shouldBe
                    listOf(
                        "seat 1 received grpId ${own.grpId} for hidden library object 403",
                        "seat 1 received hidden library candidate 403 in ${GREMessageType.SearchReq_695e}",
                    )
            }
        }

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

        // protocol: Adventure.face-identity Adventure.shares-parent-state SearchReq.items-published IdentityAndZones.hidden-identity
        test("a search can explain the named card's Adventure before or after its GSM") {
            val state = gsm(1, listOf(adventure, opponentLibraryCard), zones = listOf(library(201)))
            val search = searchReq(201)
            assertSoftly {
                violations(listOf(state, search)).shouldBeEmpty()
                violations(listOf(search, state)).shouldBeEmpty()
                violations(listOf(state, gsm(2), searchReq(201, gsId = 2))).shouldBeEmpty()
                // The zone may be held from a preceding state when no membership changed.
                violations(
                    listOf(gsm(1, zones = listOf(library(201)))),
                    listOf(gsm(2, listOf(opponentLibraryCard, adventure)), searchReq(201, gsId = 2)),
                ).shouldBeEmpty()
            }
        }

        fun hiddenFaceMessage(face: GameObjectInfo = adventure) =
            "seat 1 received grpId ${face.grpId} for object 202 in hidden zone ${face.zoneId} of seat 2 that no request to it names"

        test("search authority requires the parent in itemsToSearch for the receiving seat") {
            val state = gsm(1, listOf(opponentLibraryCard, adventure), zones = listOf(library(201)))
            val otherCard = opponentLibraryCard.toBuilder().setInstanceId(203).build()

            fun expectAdventureReport(batch: List<GREToClientMessage>) {
                violations(batch).single { "object 202" in it } shouldBe hiddenFaceMessage()
            }

            assertSoftly {
                expectAdventureReport(listOf(state))
                expectAdventureReport(listOf(state, searchReq(201, seat = 2)))
                expectAdventureReport(listOf(state, searchReq(201).toBuilder().addSystemSeatIds(2).build()))
                expectAdventureReport(listOf(state, searchReq(201, zoneId = ZoneIds.P2_HAND)))
                expectAdventureReport(listOf(state, searchReq(sought = listOf(201))))
                expectAdventureReport(listOf(state, groupReq(201)))
                expectAdventureReport(
                    listOf(
                        gsm(1, listOf(opponentLibraryCard, otherCard, adventure), zones = listOf(library(201, 203))),
                        searchReq(203),
                    ),
                )
            }
        }

        test("search authority requires the exact visible Card parent in the companion's GSM") {
            val otherCard = opponentLibraryCard.toBuilder().setInstanceId(203).build()

            fun expectOnlyAdventureReport(objects: List<GameObjectInfo>) {
                violations(listOf(gsm(1, objects, zones = listOf(library(201, 203))), searchReq(201, 203)))
                    .single() shouldBe hiddenFaceMessage()
            }

            assertSoftly {
                expectOnlyAdventureReport(listOf(adventure, otherCard))
                expectOnlyAdventureReport(listOf(adventure, opponentLibraryCard.toBuilder().setType(GameObjectType.Token).build()))
                expectOnlyAdventureReport(listOf(adventure, opponentLibraryCard.toBuilder().setGrpId(0).build()))
                violations(
                    listOf(
                        gsm(1, listOf(opponentLibraryCard), zones = listOf(library(201))),
                        gsm(2, listOf(adventure)),
                        searchReq(201, gsId = 2),
                    ),
                ).single() shouldBe hiddenFaceMessage()
            }
        }

        test("a mismatched Adventure or another companion type gains no search authority") {
            val mismatches =
                listOf(
                    "zone" to adventure.toBuilder().setZoneId(ZoneIds.P2_HAND).build(),
                    "visibility" to adventure.toBuilder().setVisibility(Visibility.Public).build(),
                    "viewers" to adventure.toBuilder().addViewers(3).build(),
                    "owner" to adventure.toBuilder().setOwnerSeatId(1).build(),
                    "controller" to adventure.toBuilder().setControllerSeatId(1).build(),
                    "other type" to adventure.toBuilder().setType(GameObjectType.Omen_a4aa).build(),
                )
            for ((label, malformed) in mismatches) {
                withClue(label) {
                    violations(listOf(gsm(1, listOf(opponentLibraryCard, malformed), zones = listOf(library(201))), searchReq(201)))
                        .single() shouldBe hiddenFaceMessage(malformed)
                }
            }
        }

        test("an Adventure with an unrelated grpId cannot inherit search disclosure") {
            val wrongFace = adventure.toBuilder().setGrpId(5002).build()
            val state = gsm(1, listOf(opponentLibraryCard, wrongFace), zones = listOf(library(201)))
            val otherFaceCatalog = catalog(parentData, adventureData, adventureData.copy(grpId = wrongFace.grpId))

            violations(listOf(state, searchReq(201)), cardRepository = otherFaceCatalog).single() shouldBe hiddenFaceMessage(wrongFace)
        }

        test("a search companion needs a known and unique Adventure link in the catalog") {
            val state = gsm(1, listOf(opponentLibraryCard, adventure), zones = listOf(library(201)))
            val batch = listOf(state, searchReq(201))
            val otherFace = adventureData.copy(grpId = 5002)
            val multipleLinks = parentData.copy(linkedFaceGrpIds = listOf(adventureData.grpId, otherFace.grpId))

            val defaultChecker = InvariantChecker(viewerIdentity)
            defaultChecker.processAll(batch)

            assertSoftly {
                defaultChecker.violations.single().message shouldBe hiddenFaceMessage()
                violations(batch, cardRepository = catalog(adventureData)).single() shouldBe hiddenFaceMessage()
                violations(batch, cardRepository = catalog(parentData)).single() shouldBe hiddenFaceMessage()
                violations(batch, cardRepository = catalog(multipleLinks, adventureData)).single() shouldBe hiddenFaceMessage()
                violations(batch, cardRepository = catalog(multipleLinks, adventureData, otherFace)).single() shouldBe hiddenFaceMessage()
            }
        }

        test("a search does not disclose its companion in a later batch") {
            val objects = listOf(opponentLibraryCard, adventure)
            val zones = listOf(library(201))

            val checker = InvariantChecker(viewerIdentity, linkedFaceCatalog)
            checker.processAll(listOf(gsm(1, objects, zones = zones), searchReq(201)))
            checker.processAll(listOf(gsm(2, objects, zones = zones, type = GameStateType.Full)))

            val found = checker.violations.single()
            found.gsId shouldBe 2
            found.message shouldBe hiddenFaceMessage()
        }

        test("an Adventure listed in any zone cannot inherit its parent's search disclosure") {
            val otherZone =
                ZoneInfo
                    .newBuilder()
                    .setZoneId(ZoneIds.P2_HAND)
                    .addObjectInstanceIds(202)
                    .build()
            assertSoftly {
                violations(
                    listOf(gsm(1, listOf(opponentLibraryCard, adventure), zones = listOf(library(201, 202))), searchReq(201)),
                ).single() shouldBe hiddenFaceMessage()
                violations(
                    listOf(gsm(1, zones = listOf(library(201), otherZone))),
                    listOf(gsm(2, listOf(opponentLibraryCard, adventure)), searchReq(201, gsId = 2)),
                ).single() shouldBe hiddenFaceMessage()
                violations(
                    listOf(gsm(1, listOf(opponentLibraryCard, adventure), zones = listOf(library())), searchReq(201)),
                ).single() shouldBe hiddenFaceMessage()
            }
        }

        test("a replacement request retires search authority and settles previously unexplained Adventure objects") {
            val state = gsm(1, listOf(opponentLibraryCard, adventure), zones = listOf(library(201)))
            assertSoftly {
                violations(listOf(searchReq(201), groupReq(201), state)).single() shouldContain "object 202"
                violations(listOf(searchReq(201), searchReq(203), state)).count { "object 202" in it } shouldBe 1
                violations(listOf(state, groupReq(201), searchReq(201))).single() shouldContain "object 202"
                violations(listOf(state, searchReq(201), groupReq(201))).shouldBeEmpty()
            }
        }

        test("a later valid search does not explain an earlier glimpse of the same Adventure") {
            val earlier = gsm(1, listOf(adventure), zones = listOf(library(201)))
            val later = gsm(2, listOf(opponentLibraryCard, adventure))
            val checker = InvariantChecker(viewerIdentity, linkedFaceCatalog)

            checker.processAll(listOf(earlier, later, searchReq(201, gsId = 2)))

            val found = checker.violations.single()
            assertSoftly {
                found.gsId shouldBe 1
                found.message shouldContain "object 202"
            }
        }

        test("a request to one seat explains nothing another seat receives") {
            // protocol: IdentityAndZones.hidden-identity
            violations(listOf(groupReq(201, seat = 2), gsm(1, listOf(opponentLibraryCard)))) shouldHaveSize 1
        }
    })
