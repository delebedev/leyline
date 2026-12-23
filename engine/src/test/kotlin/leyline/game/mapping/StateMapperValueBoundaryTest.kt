package leyline.game.mapping

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.InstanceId
import leyline.bridge.types.RevealZone
import leyline.bridge.types.SeatId
import leyline.game.InMemoryCardRepository
import leyline.game.data.CardProtoBuilder
import leyline.game.event.FrameEventLog
import leyline.game.event.GameEvent
import leyline.game.snapshot.CardSnapshot
import leyline.game.snapshot.GsmSnapshot
import leyline.game.snapshot.SeatSnapshot
import leyline.game.snapshot.ZoneSnapshot
import leyline.game.state.AbilityExhaustionFacts
import leyline.game.state.EffectProjectionFacts
import leyline.game.state.MechanicSourceFacts
import leyline.game.state.PersistentFeedFacts
import leyline.game.state.ProjectionState
import leyline.game.state.PromptProjectionFacts
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.GameStateUpdate
import wotc.mtgo.gre.external.messaging.Messages.GameType
import wotc.mtgo.gre.external.messaging.Messages.GameVariant
import wotc.mtgo.gre.external.messaging.Messages.PlayerStatus
import wotc.mtgo.gre.external.messaging.Messages.Visibility
import wotc.mtgo.gre.external.messaging.Messages.ZoneType

class StateMapperValueBoundaryTest :
    FunSpec({
        tags(UnitTag)

        test("four seats retain separate private hands and identify an eliminated opponent") {
            val repo = InMemoryCardRepository()
            val environment =
                StateProjectionEnvironment(
                    CardProtoBuilder(repo),
                    MatchProjectionConfig(isBrawlOrCommander = true, freeMulliganCount = 1),
                    ProjectionCardReferences(repo),
                )
            val seats = (1..4).map { SeatSnapshot(SeatId(it), 40, 40, 7, eliminated = it == 3) }
            val cards =
                seats.map { (seat) ->
                    val id = seat.value
                    CardSnapshot(ForgeCardId(200 + id), name = "Card $id", grpId = 9200 + id, owner = seat, controller = seat)
                }
            val zones =
                cards.associate { card ->
                    val zone = ZoneIds.handOf(card.owner)
                    zone to ZoneSnapshot(zone, ZoneType.Hand, card.owner, Visibility.Private, listOf(card.forgeCardId))
                }
            val snap =
                GsmSnapshot.forTest(
                    gameStateId = 1,
                    seats = seats,
                    objects = cards.associateBy { it.forgeCardId },
                    zones = zones,
                )
            val message =
                StateProjectionCompiler
                    .compileOneViewer(
                        environment,
                        valueFrame(snap, null, AbilityExhaustionFacts()),
                        ProjectionState.initial(),
                    ).gsm
            assertSoftly {
                message.gameInfo.type shouldBe GameType.MultiPlayer
                message.gameInfo.variant shouldBe GameVariant.Commander
                message.playersList.map { it.systemSeatNumber } shouldBe listOf(1, 2, 3, 4)
                message.playersList.single { it.systemSeatNumber == 3 }.status shouldBe PlayerStatus.Removed_a1c6
            }
            val hands = message.zonesList.filter { it.type == ZoneType.Hand }
            assertSoftly {
                hands.map { it.zoneId } shouldBe listOf(31, 35, 39, 43)
                hands.map { it.objectInstanceIdsList.single() }.distinct().size shouldBe 4
                message.gameObjectsList.filter { it.grpId in 9201..9204 }.map { it.grpId } shouldBe listOf(9201)
            }

            val seenCard = cards.single { it.owner == SeatId(4) }
            val privateLook =
                GameEvent.CardsRevealed(
                    listOf(seenCard.forgeCardId),
                    seenCard.owner,
                    SeatId(2),
                    RevealZone.HAND,
                    lookOnly = true,
                )
            val input = valueFrame(snap, null, AbilityExhaustionFacts()).copy(events = FrameEventLog(listOf(privateLook)))

            fun visibleTo(viewer: Int) =
                StateProjectionCompiler
                    .compileOneViewer(
                        environment,
                        input.copy(viewingSeatId = viewer),
                        ProjectionState.initial(),
                    ).gsm.gameObjectsList
                    .any { it.grpId == seenCard.grpId }
            visibleTo(1) shouldBe false
            visibleTo(2) shouldBe true
        }

        test("an AI peeking at another library discloses only to the controller that received the callback") {
            val repo = InMemoryCardRepository()
            val environment =
                StateProjectionEnvironment(CardProtoBuilder(repo), MatchProjectionConfig(true, 1), ProjectionCardReferences(repo))
            val seats = (1..4).map { SeatSnapshot(SeatId(it), 40, 40, 7) }
            val owner = SeatId(4)
            val card = CardSnapshot(ForgeCardId(404), "Library top", 9404, owner, owner)
            val library = ZoneIds.libraryOf(owner)

            fun snapshot(
                eliminated: Set<Int>,
                zoneId: Int = library,
            ) = GsmSnapshot.forTest(
                gameStateId = 1,
                seats = seats.map { it.copy(eliminated = it.seatId.value in eliminated) },
                objects = mapOf(card.forgeCardId to card),
                zones =
                    mapOf(
                        library to ZoneSnapshot(library, ZoneType.Library, owner, Visibility.Hidden, emptyList()),
                        zoneId to
                            ZoneSnapshot(
                                zoneId,
                                if (zoneId == library) ZoneType.Library else ZoneType.Hand,
                                owner,
                                if (zoneId == library) Visibility.Hidden else Visibility.Private,
                                listOf(card.forgeCardId),
                            ),
                    ),
            )

            // Forge calls one controller for an Orcish Spy peek and loops over controllers for a broadcast.
            // The callback itself has no public/private flag for library looks.
            fun render(
                recipients: List<Int>,
                viewer: Int,
                eliminated: Set<Int> = emptySet(),
                source: RevealZone = RevealZone.LIBRARY,
                zoneId: Int = library,
            ) = StateProjectionCompiler
                .compileOneViewer(
                    environment,
                    valueFrame(snapshot(eliminated, zoneId), null, AbilityExhaustionFacts()).copy(
                        viewingSeatId = viewer,
                        events =
                            FrameEventLog(
                                recipients.map {
                                    GameEvent.CardsRevealed(listOf(card.forgeCardId), owner, SeatId(it), source)
                                },
                            ),
                    ),
                    ProjectionState.initial(),
                ).gsm

            val hidden = render(listOf(3), 1)
            hidden.gameObjectsList.none { it.grpId == card.grpId || it.type == GameObjectType.RevealedCard } shouldBe true
            hidden.zonesList.single { it.zoneId == ZoneIds.revealedOf(owner) }.objectInstanceIdsCount shouldBe 0
            val revealTypes =
                setOf(AnnotationType.RevealedCardCreated, AnnotationType.CardRevealed, AnnotationType.InstanceRevealedToOpponent)
            (hidden.annotationsList + hidden.persistentAnnotationsList).none { row -> row.typeList.any { it in revealTypes } } shouldBe true
            render(listOf(3), 3).gameObjectsList.any { it.grpId == card.grpId } shouldBe true
            val broadcast = render(listOf(1, 2, 3, 4), 1)
            broadcast.gameObjectsList.any { it.grpId == card.grpId } shouldBe true
            broadcast.annotationsList.any { AnnotationType.RevealedCardCreated in it.typeList } shouldBe true

            // Forge's public dispatch loop visits only players remaining in the game.
            val survivors = listOf(1, 2, 4)
            val survivorBroadcast = render(survivors, 1, eliminated = setOf(3))
            val shown = survivorBroadcast.gameObjectsList.single { it.type == GameObjectType.RevealedCard }
            assertSoftly {
                shown.visibility shouldBe Visibility.Public
                shown.viewersList shouldContainExactly listOf(1, 2)
                survivorBroadcast.persistentAnnotationsList.any { AnnotationType.InstanceRevealedToOpponent in it.typeList } shouldBe true
            }

            // Forge shows a card to the table without notifying its owner; everybody sees it.
            for (viewer in survivors) {
                val view = render(listOf(1, 2), viewer, eliminated = setOf(3))
                view.gameObjectsList.single { it.type == GameObjectType.RevealedCard }.viewersList shouldContainExactly listOf(1, 2)
                view.persistentAnnotationsList.any { AnnotationType.InstanceRevealedToOpponent in it.typeList } shouldBe true
            }
            // With one opponent left, the same callback can be that player's private look.
            for (viewer in listOf(1, 4)) {
                val view = render(listOf(1), viewer, eliminated = setOf(2, 3))
                view.gameObjectsList.any { it.grpId == card.grpId } shouldBe (viewer == 1)
                view.persistentAnnotationsList.none { AnnotationType.InstanceRevealedToOpponent in it.typeList } shouldBe true
            }
            // Its owner already knows a sideboard card, and a found card that has reached the owner's hand.
            for (source in listOf(RevealZone.SIDEBOARD, RevealZone.LIBRARY)) {
                val view = render(listOf(1), 1, eliminated = setOf(2, 3), source = source, zoneId = ZoneIds.handOf(owner))
                view.gameObjectsList.single { it.type == GameObjectType.RevealedCard }.visibility shouldBe Visibility.Public
                view.persistentAnnotationsList.any { AnnotationType.InstanceRevealedToOpponent in it.typeList } shouldBe true
            }
            val unaddressed = render(listOf(2), 1, eliminated = setOf(3))
            unaddressed.gameObjectsList.none { it.grpId == card.grpId } shouldBe true
        }

        test("explicit values replay two frames without mutating discarded prior state") {
            val cards = InMemoryCardRepository()
            val environment =
                StateProjectionEnvironment(
                    cardProto = CardProtoBuilder(cards),
                    matchConfig = MatchProjectionConfig(isBrawlOrCommander = false, freeMulliganCount = 0),
                    cardReferences = ProjectionCardReferences(cards),
                )
            val cardId = ForgeCardId(201)
            val initial = ProjectionState.initial()
            val initialBefore = initial.copy()
            val firstSnapshot = valueSnapshot(cardId, gameStateId = 1)
            val firstInput =
                valueFrame(
                    snapshot = firstSnapshot,
                    previous = null,
                    exhaustionFacts =
                        AbilityExhaustionFacts(
                            listOf(AbilityExhaustionFacts.Row(cardId, 7001, usesRemaining = 0, uniqueAbilityId = 50)),
                        ),
                )

            val first = StateProjectionCompiler.compileOneViewer(environment, firstInput, initial)
            val firstRetry = StateProjectionCompiler.compileOneViewer(environment, firstInput, initial)
            val firstNext = checkNotNull(first.transition).nextState

            assertSoftly {
                first.gsm.toByteArray().toList() shouldBe firstRetry.gsm.toByteArray().toList()
                first.transition shouldBe firstRetry.transition
                initial shouldBe initialBefore
                initial.identities.keyToInstanceId shouldBe emptyMap()
                firstNext.identities.keyToInstanceId shouldBe mapOf(cardId to InstanceId(100))
                first.gsm.persistentAnnotationsList
                    .filter { AnnotationType.AbilityExhausted in it.typeList }
                    .map { it.id } shouldContainExactly listOf(1)
            }

            val firstNextBefore = firstNext.copy()
            val secondInput =
                valueFrame(
                    snapshot = valueSnapshot(cardId, gameStateId = 2),
                    previous = first.projectionSnapshot,
                    exhaustionFacts = AbilityExhaustionFacts(),
                )
            val second = StateProjectionCompiler.compileOneViewer(environment, secondInput, firstNext)
            val secondRetry = StateProjectionCompiler.compileOneViewer(environment, secondInput, firstNext)

            assertSoftly {
                second.gsm.toByteArray().toList() shouldBe secondRetry.gsm.toByteArray().toList()
                second.transition shouldBe secondRetry.transition
                firstNext shouldBe firstNextBefore
                second.gsm.persistentAnnotationsList shouldBe emptyList()
                second.gsm.diffDeletedPersistentAnnotationIdsList shouldContainExactly listOf(1)
                second.transition.nextState.identities shouldBe firstNext.identities
            }
        }
    })

private fun valueSnapshot(
    cardId: ForgeCardId,
    gameStateId: Int,
): GsmSnapshot {
    val card =
        CardSnapshot(
            forgeCardId = cardId,
            name = "Value Card",
            grpId = 9201,
            owner = SeatId(1),
            controller = SeatId(1),
            isOnBattlefield = true,
            netPower = 1,
            netToughness = 1,
        )
    return GsmSnapshot.forTest(
        matchId = "value-boundary",
        gameStateId = gameStateId,
        objects = mapOf(cardId to card),
        zones =
            mapOf(
                ZoneIds.BATTLEFIELD to
                    ZoneSnapshot(
                        id = ZoneIds.BATTLEFIELD,
                        type = ZoneType.Battlefield,
                        owner = null,
                        visibility = Visibility.Public,
                        contents = listOf(cardId),
                    ),
            ),
    )
}

private fun valueFrame(
    snapshot: GsmSnapshot,
    previous: GsmSnapshot?,
    exhaustionFacts: AbilityExhaustionFacts,
): StateFrameInput =
    StateFrameInput(
        gameStateId = snapshot.gameStateId,
        snapshot = snapshot,
        previousSnapshot = previous,
        events = FrameEventLog.EMPTY,
        promptFacts = PromptProjectionFacts(),
        updateType = GameStateUpdate.SendAndRecord,
        viewingSeatId = 1,
        revealForSeat = null,
        effectFacts = EffectProjectionFacts(),
        mechanicSourceFacts = MechanicSourceFacts(),
        abilityExhaustionFacts = exhaustionFacts,
        persistentFeedFacts = PersistentFeedFacts(),
    )
