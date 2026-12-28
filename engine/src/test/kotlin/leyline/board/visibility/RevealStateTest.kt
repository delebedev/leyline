package leyline.board.visibility

import forge.game.card.CardCollection
import forge.game.card.CardView
import forge.game.player.PlayerView
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import leyline.bridge.coord.TargetingCoordinator
import leyline.bridge.forge.RevealTrackingAiController
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.RevealZone
import leyline.bridge.types.SeatId
import leyline.game.mapping.ZoneIds
import leyline.testkit.BoardTest
import leyline.testkit.aiPlayer
import leyline.testkit.annotationOrNull
import leyline.testkit.annotations
import leyline.testkit.detailInt
import leyline.testkit.humanPlayer
import leyline.testkit.persistentAnnotation
import leyline.testkit.persistentAnnotationOrNull
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.Visibility

class RevealStateTest :
    BoardTest({
        // protocol: CardRevealed.persistent, CardRevealed.view-affected
        // protocol: InstanceRevealedToOpponent.persistent, InstanceRevealedToOpponent.self-row
        test("hand reveal emits both contracts with separate affected identities") {
            val board = startWithBoard { _, human, _ -> addCard("Lightning Bolt", human, ZoneType.Hand) }
            val card =
                board.game.humanPlayer
                    .getZone(ZoneType.Hand)
                    .cards
                    .single()
            val actualId = board.instanceId(card.id)

            val gsm =
                board.snapshotDiff {
                    board.bridge
                        .promptBridge(SeatId(1))
                        .recordReveal(
                            listOf(ForgeCardId(card.id)),
                            SeatId(1),
                            SeatId(2),
                            RevealZone.HAND,
                            ForgeCardId(card.id),
                        )
                }

            val revealedView = gsm.gameObjectsList.single { it.type == GameObjectType.RevealedCard }
            val faceUp = gsm.persistentAnnotation(AnnotationType.CardRevealed)
            val known = gsm.persistentAnnotation(AnnotationType.InstanceRevealedToOpponent)
            assertSoftly {
                gsm.annotationOrNull(AnnotationType.RevealedCardCreated)?.affectedIdsList shouldBe
                    listOf(revealedView.instanceId)
                faceUp.typeList shouldBe listOf(AnnotationType.CardRevealed)
                faceUp.affectedIdsList shouldBe listOf(revealedView.instanceId)
                faceUp.detailInt("source_zone") shouldBe ZoneIds.P1_HAND
                known.affectorId shouldBe actualId
                known.affectedIdsList shouldBe listOf(actualId)
                known.detailsList shouldBe emptyList()
            }
        }

        test("library reveal uses library view and tracks the actual hidden card") {
            val board = startWithBoard { _, human, _ -> addCard("Giant Growth", human, ZoneType.Library) }
            val card =
                board.game.humanPlayer
                    .getZone(ZoneType.Library)
                    .cards
                    .single()

            val gsm =
                board.snapshotDiff {
                    board.bridge
                        .promptBridge(SeatId(1))
                        .recordReveal(
                            listOf(ForgeCardId(card.id)),
                            SeatId(1),
                            SeatId(2),
                            RevealZone.LIBRARY,
                            ForgeCardId(card.id),
                        )
                }

            assertSoftly {
                gsm.gameObjectsList.single { it.type == GameObjectType.RevealedCard }.zoneId shouldBe ZoneIds.P1_LIBRARY
                gsm.persistentAnnotation(AnnotationType.CardRevealed).detailInt("source_zone") shouldBe ZoneIds.P1_LIBRARY
                gsm.persistentAnnotation(AnnotationType.InstanceRevealedToOpponent).affectedIdsList shouldBe
                    listOf(board.instanceId(card.id))
            }
        }

        test("simultaneous reveals coexist one row per temporary and actual identity") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Lightning Bolt", human, ZoneType.Hand)
                    addCard("Giant Growth", human, ZoneType.Hand)
                }
            val cards =
                board.game.humanPlayer
                    .getZone(ZoneType.Hand)
                    .cards
                    .toList()

            val gsm =
                board.snapshotDiff {
                    board.bridge.promptBridge(SeatId(1)).recordReveal(
                        cards.map { ForgeCardId(it.id) },
                        SeatId(1),
                        SeatId(2),
                        RevealZone.HAND,
                        ForgeCardId(cards.first().id),
                    )
                }

            assertSoftly {
                gsm.annotations(AnnotationType.RevealedCardCreated) shouldHaveSize 2
                gsm.persistentAnnotationsList.count { AnnotationType.CardRevealed in it.typeList } shouldBe 2
                gsm.persistentAnnotationsList.count { AnnotationType.InstanceRevealedToOpponent in it.typeList } shouldBe 2
            }
        }

        test("face-up state expires while opponent knowledge survives unrelated GSMs") {
            val board = startWithBoard { _, human, _ -> addCard("Lightning Bolt", human, ZoneType.Hand) }
            val card =
                board.game.humanPlayer
                    .getZone(ZoneType.Hand)
                    .cards
                    .single()
            val reveal =
                board.snapshotDiff {
                    board.bridge
                        .promptBridge(SeatId(1))
                        .recordReveal(
                            listOf(ForgeCardId(card.id)),
                            SeatId(1),
                            SeatId(2),
                            RevealZone.HAND,
                            ForgeCardId(card.id),
                        )
                }
            val faceUpId = reveal.persistentAnnotation(AnnotationType.CardRevealed).id
            val knownId = reveal.persistentAnnotation(AnnotationType.InstanceRevealedToOpponent).id

            val unrelated = board.stateOnlyDiff()

            assertSoftly {
                unrelated.diffDeletedPersistentAnnotationIdsList shouldContain faceUpId
                unrelated.diffDeletedPersistentAnnotationIdsList shouldNotContain knownId
                board.bridge
                    .projectionStateSnapshot()
                    .persistentAnnotations.activeAnnotations
                    .containsKey(faceUpId) shouldBe false
                board.bridge
                    .projectionStateSnapshot()
                    .persistentAnnotations.activeAnnotations[knownId]
                    ?.typeList shouldBe
                    listOf(AnnotationType.InstanceRevealedToOpponent)
            }
        }

        test("hidden identity move and library shuffle clear opponent knowledge") {
            val movedBoard = startWithBoard { _, human, _ -> addCard("Lightning Bolt", human, ZoneType.Hand) }
            val movedCard =
                movedBoard.game.humanPlayer
                    .getZone(ZoneType.Hand)
                    .cards
                    .single()
            val movedReveal =
                movedBoard.snapshotDiff {
                    movedBoard.bridge.promptBridge(SeatId(1)).recordReveal(
                        listOf(ForgeCardId(movedCard.id)),
                        SeatId(1),
                        SeatId(2),
                        RevealZone.HAND,
                        ForgeCardId(movedCard.id),
                    )
                }
            val movedKnownId = movedReveal.persistentAnnotation(AnnotationType.InstanceRevealedToOpponent).id
            movedBoard.game.action.moveToGraveyard(movedCard, null)
            val moved = movedBoard.stateOnlyDiff()

            val shuffledBoard =
                startWithBoard { _, human, _ ->
                    addCard("Forest", human, ZoneType.Library)
                    addCard("Lightning Bolt", human, ZoneType.Hand)
                }
            val libraryCard =
                shuffledBoard.game.humanPlayer
                    .getZone(ZoneType.Library)
                    .cards
                    .single()
            val handCard =
                shuffledBoard.game.humanPlayer
                    .getZone(ZoneType.Hand)
                    .cards
                    .single()
            val libraryReveal =
                shuffledBoard.snapshotDiff {
                    shuffledBoard.bridge.promptBridge(SeatId(1)).recordReveal(
                        listOf(ForgeCardId(libraryCard.id), ForgeCardId(handCard.id)),
                        SeatId(1),
                        SeatId(2),
                        RevealZone.LIBRARY,
                        ForgeCardId(libraryCard.id),
                    )
                }
            val knownRows =
                libraryReveal.persistentAnnotationsList.filter {
                    AnnotationType.InstanceRevealedToOpponent in it.typeList
                }
            val shuffledKnownId = knownRows.single { it.affectedIdsList == listOf(shuffledBoard.instanceId(libraryCard.id)) }.id
            val handKnownId = knownRows.single { it.affectedIdsList == listOf(shuffledBoard.instanceId(handCard.id)) }.id
            shuffledBoard.game.humanPlayer.shuffle(null)
            val shuffled = shuffledBoard.stateOnlyDiff()

            assertSoftly {
                moved.diffDeletedPersistentAnnotationIdsList shouldContain movedKnownId
                moved.persistentAnnotationOrNull(AnnotationType.InstanceRevealedToOpponent).shouldBeNull()
                shuffled.diffDeletedPersistentAnnotationIdsList shouldContain shuffledKnownId
                shuffled.diffDeletedPersistentAnnotationIdsList shouldNotContain handKnownId
                shuffled.persistentAnnotationOrNull(AnnotationType.InstanceRevealedToOpponent).shouldBeNull()
                shuffledBoard.bridge
                    .projectionStateSnapshot()
                    .persistentAnnotations.activeAnnotations
                    .containsKey(handKnownId) shouldBe true
            }
        }

        test("owner-only look emits neither public reveal contract") {
            val board = startWithBoard { _, human, _ -> addCard("Forest", human, ZoneType.Hand) }
            val card =
                board.game.humanPlayer
                    .getZone(ZoneType.Hand)
                    .cards
                    .single()
            val coordinator = TargetingCoordinator(board.bridge.promptBridge(SeatId(1)), board.bridge.seating)

            val gsm =
                board.snapshotDiff {
                    coordinator.captureReveal(CardCollection(listOf(card)), ZoneType.Hand, board.game.humanPlayer)
                }

            assertSoftly {
                board.bridge
                    .promptBridge(SeatId(1))
                    .journal
                    .activeReveal()
                    .shouldBeNull()
                gsm.annotationOrNull(AnnotationType.RevealedCardCreated).shouldBeNull()
                gsm.persistentAnnotationOrNull(AnnotationType.CardRevealed).shouldBeNull()
                gsm.persistentAnnotationOrNull(AnnotationType.InstanceRevealedToOpponent).shouldBeNull()
            }
        }

        test("opponent hand look expires without lasting knowledge and a later reveal remains public") {
            val board = startWithBoard { _, _, ai -> addCard("Forest", ai, ZoneType.Hand) }
            val card =
                board.ai
                    .getZone(ZoneType.Hand)
                    .cards
                    .single()
            val cardId = board.instanceId(card.id)
            val prompt = board.bridge.promptBridge(SeatId(1))
            val coordinator = TargetingCoordinator(prompt, board.bridge.seating, currentSourceEntityId = { card.id })
            val looked =
                board.snapshotDiff {
                    coordinator.captureReveal(CardCollection(listOf(card)), ZoneType.Hand, board.ai, lookOnly = true)
                }
            val handCard = looked.gameObjectsList.single { it.instanceId == cardId && it.type == GameObjectType.Card }
            assertSoftly {
                handCard.visibility shouldBe Visibility.Private
                handCard.viewersList shouldBe listOf(2, 1)
                looked.persistentAnnotationOrNull(AnnotationType.CardRevealed).shouldBeNull()
                looked.persistentAnnotationOrNull(AnnotationType.InstanceRevealedToOpponent).shouldBeNull()
            }
            prompt.journal.clearActiveReveal(checkNotNull(prompt.journal.activeRevealEntry()))
            val expired = board.stateOnlyDiff()
            assertSoftly {
                board.bridge
                    .projectionStateSnapshot()
                    .opponentKnowledge.known shouldBe emptyMap()
                expired.persistentAnnotationOrNull(AnnotationType.CardRevealed).shouldBeNull()
                expired.persistentAnnotationOrNull(AnnotationType.InstanceRevealedToOpponent).shouldBeNull()
            }
            val revealed =
                board.snapshotDiff {
                    coordinator.captureReveal(CardCollection(listOf(card)), ZoneType.Hand, board.ai)
                }
            assertSoftly {
                revealed.persistentAnnotation(AnnotationType.CardRevealed).detailInt("source_zone") shouldBe ZoneIds.P2_HAND
                revealed.persistentAnnotation(AnnotationType.InstanceRevealedToOpponent).affectorId shouldBe cardId
            }
        }

        test("AI viewer publishes a human-owned private look with its audience and source") {
            val board = startWithBoard { _, human, _ -> addCard("Forest", human, ZoneType.Hand) }
            val card =
                board.game.humanPlayer
                    .getZone(ZoneType.Hand)
                    .cards
                    .single()
            val sourceCardId = ForgeCardId(999)
            val controller =
                RevealTrackingAiController(
                    board.game,
                    board.game.aiPlayer,
                    board.bridge.promptBridge(SeatId(1)),
                    SeatId(2),
                    board.bridge.seating,
                    privateLook = { true },
                ) { sourceCardId }

            controller.reveal(CardCollection(listOf(card)), ZoneType.Hand, board.game.humanPlayer, null, true)
            val record = board.bridge.drainReveals().single()

            assertSoftly {
                record.forgeCardIds shouldBe listOf(ForgeCardId(card.id))
                record.ownerSeatId shouldBe SeatId(1)
                record.viewerSeatId shouldBe SeatId(2)
                record.sourceZone shouldBe RevealZone.HAND
                record.sourceCardId shouldBe sourceCardId
                record.lookOnly shouldBe true
            }
        }

        test("a library the AI looks through before choosing is not a public reveal") {
            val board = startWithBoard { _, human, _ -> addCard("Forest", human, ZoneType.Library) }
            val human = board.game.humanPlayer
            val library = human.getZone(ZoneType.Library).cards
            val controller =
                RevealTrackingAiController(
                    board.game,
                    board.game.aiPlayer,
                    board.bridge.promptBridge(SeatId(1)),
                    SeatId(2),
                    board.bridge.seating,
                )

            controller.reveal(library.map { CardView.get(it) }, ZoneType.Library, PlayerView.get(human), null, true)
            controller.reveal(CardCollection(library), ZoneType.Library, human, null, true)

            board.bridge.drainReveals().map { it.lookOnly } shouldBe listOf(true, false)
        }

        test("non-reveal path emits neither contract") {
            val board = startWithBoard { _, human, _ -> addCard("Forest", human, ZoneType.Hand) }

            val gsm = board.snapshotDiff {}

            assertSoftly {
                gsm.persistentAnnotationOrNull(AnnotationType.CardRevealed).shouldBeNull()
                gsm.persistentAnnotationOrNull(AnnotationType.InstanceRevealedToOpponent).shouldBeNull()
            }
        }
    })
