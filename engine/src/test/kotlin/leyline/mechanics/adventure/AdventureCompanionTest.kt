package leyline.mechanics.adventure

import forge.game.ability.AbilityKey
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.InstanceId
import leyline.game.bundle.InvariantCheck
import leyline.game.bundle.InvariantChecker
import leyline.game.bundle.InvariantSelection
import leyline.game.event.FrameEventLog
import leyline.game.mapping.FrameIdResolver
import leyline.game.mapping.ZoneIds
import leyline.game.snapshot.GsmSnapshot
import leyline.game.snapshot.LinkedFaceRole
import leyline.game.snapshot.SnapshotCapture
import leyline.testkit.BoardTest
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.GameObjectInfo
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.Visibility
import leyline.testkit.StateMapperShell as StateMapper

class AdventureCompanionTest :
    BoardTest({
        test("Adventure card projects a face companion outside hand membership") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Ratcatcher Trainee", human, ZoneType.Hand)
                }
            val card =
                board.human
                    .getZone(ZoneType.Hand)
                    .cards
                    .single()
            val parentIid = board.instanceId(card.id)
            val gsm =
                StateMapper
                    .buildFromSnapshot(
                        SnapshotCapture.run(board.game, board.bridge, "test", 1),
                        1,
                        "test",
                        board.bridge,
                        viewingSeatId = 1,
                        effectFacts = board.bridge.materializeEffectProjectionFacts(),
                        abilityExhaustionFacts = leyline.game.state.AbilityExhaustionFacts(),
                    ).gsm
            // protocol: Adventure.face-identity, Adventure.shares-parent-state
            val companion = gsm.gameObjectsList.single { it.type == GameObjectType.Adventure_a4aa }
            val hand = gsm.zonesList.single { it.zoneId == ZoneIds.P1_HAND }

            assertSoftly {
                companion.grpId shouldBe 86846
                companion.parentId shouldBe parentIid
                companion.zoneId shouldBe ZoneIds.P1_HAND
                companion.visibility shouldBe Visibility.Private
                companion.ownerSeatId shouldBe 1
                companion.controllerSeatId shouldBe 1
                companion.viewersList shouldBe listOf(1)
                companion.uniqueAbilitiesList.map { it.grpId } shouldBe listOf(168862)
                hand.objectInstanceIdsList shouldContain parentIid
                hand.objectInstanceIdsList shouldNotContain companion.instanceId
            }
        }

        test("non-Adventure linked card has no Adventure companion") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Galedrifter", human, ZoneType.Graveyard)
                }
            val gsm =
                StateMapper
                    .buildFromSnapshot(
                        SnapshotCapture.run(board.game, board.bridge, "test", 1),
                        1,
                        "test",
                        board.bridge,
                        viewingSeatId = 1,
                        effectFacts = board.bridge.materializeEffectProjectionFacts(),
                        abilityExhaustionFacts = leyline.game.state.AbilityExhaustionFacts(),
                    ).gsm

            gsm.gameObjectsList.count { it.type == GameObjectType.Adventure_a4aa } shouldBe 0
        }

        test("opponent hidden Adventure card has no face companion") {
            val board =
                startWithBoard { _, _, ai ->
                    addCard("Ratcatcher Trainee", ai, ZoneType.Hand)
                }
            val gsm =
                StateMapper
                    .buildFromSnapshot(
                        SnapshotCapture.run(board.game, board.bridge, "test", 1),
                        1,
                        "test",
                        board.bridge,
                        viewingSeatId = 1,
                        effectFacts = board.bridge.materializeEffectProjectionFacts(),
                        abilityExhaustionFacts = leyline.game.state.AbilityExhaustionFacts(),
                    ).gsm

            gsm.gameObjectsList.count { it.type == GameObjectType.Adventure_a4aa } shouldBe 0
        }

        test("parent reallocation deletes and recreates Adventure companion") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Ratcatcher Trainee", human, ZoneType.Hand)
                }
            val card =
                board.human
                    .getZone(ZoneType.Hand)
                    .cards
                    .single()
            val oldParentIid = board.instanceId(card.id)
            val oldCompanionIid =
                board.bridge
                    .getOrAllocInstanceId(
                        FrameIdResolver.linkedFaceCompanionForgeId(InstanceId(oldParentIid), LinkedFaceRole.Adventure),
                    ).value

            val (diff, newParentIid) = board.transferCard("Ratcatcher Trainee") { moved, game -> exile(moved, game) }
            // protocol: Adventure.remap
            val companion = diff.gameObjectsList.single { it.type == GameObjectType.Adventure_a4aa }
            val exile = diff.zonesList.single { it.zoneId == ZoneIds.EXILE }

            assertSoftly {
                newParentIid shouldNotBe oldParentIid
                companion.instanceId shouldNotBe oldCompanionIid
                companion.parentId shouldBe newParentIid
                companion.zoneId shouldBe ZoneIds.EXILE
                diff.diffDeletedInstanceIdsList shouldContain oldCompanionIid
                exile.objectInstanceIdsList shouldContain newParentIid
                exile.objectInstanceIdsList shouldNotContain companion.instanceId
            }
        }

        test("a teammate retires the old Adventure companion when its parent leaves the hand") {
            val board = startWithBoard { _, human, _ -> addCard("Ratcatcher Trainee", human, ZoneType.Hand) }
            val effects = board.bridge.materializeEffectProjectionFacts()

            fun snapshot(id: Int) =
                SnapshotCapture.run(board.game, board.bridge, "test", id).let { snap ->
                    GsmSnapshot.forTest(
                        matchId = snap.matchId,
                        gameStateId = snap.gameStateId,
                        seats = snap.seats.map { it.copy(teamId = 1) },
                        zones = snap.zones,
                        boundCards = snap.boundCards,
                        phase = snap.phase,
                    )
                }

            val prev = snapshot(1)
            val before =
                StateMapper
                    .buildFromSnapshot(
                        prev,
                        1,
                        "test",
                        board.bridge,
                        viewingSeatId = 2,
                        effectFacts = effects,
                        abilityExhaustionFacts = leyline.game.state.AbilityExhaustionFacts(),
                    ).gsm
            val original = before.gameObjectsList.single { it.type == GameObjectType.Adventure_a4aa }
            exile(board.human.hand.card("Ratcatcher Trainee"), board.game)
            val after =
                StateMapper
                    .buildDiff(
                        prev,
                        snapshot(2),
                        FrameEventLog.EMPTY,
                        2,
                        "test",
                        board.bridge,
                        viewingSeatId = 2,
                        effectFacts = effects,
                        abilityExhaustionFacts = leyline.game.state.AbilityExhaustionFacts(),
                    ).gsm

            // protocol: Adventure.remap
            after.diffDeletedInstanceIdsList shouldContain original.instanceId
            after.gameObjectsList.single { it.type == GameObjectType.Adventure_a4aa }.parentId shouldNotBe original.parentId
        }

        test("creature resolution preserves companion within parent lifetime") {
            val board =
                startWithBoard { game, human, _ ->
                    val card = addCard("Ratcatcher Trainee", human, ZoneType.Hand)
                    game.action.moveTo(ZoneType.Stack, card, null, AbilityKey.newMap())
                }
            val card =
                board.game.stackZone.cards
                    .single()
            val parentIid = board.instanceId(card.id)
            val companionIid =
                board.bridge
                    .getOrAllocInstanceId(
                        FrameIdResolver.linkedFaceCompanionForgeId(InstanceId(parentIid), LinkedFaceRole.Adventure),
                    ).value

            val diff = board.snapshotDiff { moveToBattlefield(card, board.game) }
            val companion = diff.gameObjectsList.single { it.type == GameObjectType.Adventure_a4aa }
            val battlefield = diff.zonesList.single { it.zoneId == ZoneIds.BATTLEFIELD }

            assertSoftly {
                board.instanceId(card.id) shouldBe parentIid
                companion.instanceId shouldBe companionIid
                companion.parentId shouldBe parentIid
                companion.zoneId shouldBe ZoneIds.BATTLEFIELD
                diff.diffDeletedInstanceIdsList shouldNotContain companionIid
                battlefield.objectInstanceIdsList shouldNotContain companionIid
            }
        }

        test("token resolution reuses the linked-face parent and does not retire it next frame") {
            val board =
                startWithBoard { game, human, _ ->
                    val token = addCard("Ratcatcher Trainee", human, ZoneType.Hand)
                    game.action.moveTo(ZoneType.Stack, token, null, AbilityKey.newMap())
                }
            val token =
                board.game.stackZone.cards
                    .single()
            val parentIid = board.instanceId(token.id)
            val diff =
                board.snapshotDiff {
                    moveToBattlefield(token, board.game)
                    token.setGamePieceType(forge.card.GamePieceType.TOKEN)
                }
            val companion = diff.gameObjectsList.single { it.type == GameObjectType.Adventure_a4aa }
            val next = board.stateOnlyDiff()
            assertSoftly {
                diff.gameObjectsList.count { it.instanceId == parentIid } shouldBe 1
                diff.gameObjectsList.single { it.instanceId == parentIid }.type shouldBe GameObjectType.Token
                companion.parentId shouldBe parentIid
                companion.zoneId shouldBe ZoneIds.BATTLEFIELD
                next.diffDeletedInstanceIdsList shouldNotContain parentIid
                next.diffDeletedInstanceIdsList shouldNotContain companion.instanceId
            }
        }

        test("parent disappearance deletes Adventure companion") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Ratcatcher Trainee", human, ZoneType.Battlefield)
                }
            val card =
                board.human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .single()
            val parentFid = ForgeCardId(card.id)
            val parentIid = board.instanceId(card.id)
            val companionIid =
                board.bridge
                    .getOrAllocInstanceId(
                        FrameIdResolver.linkedFaceCompanionForgeId(InstanceId(parentIid), LinkedFaceRole.Adventure),
                    ).value
            val prev = SnapshotCapture.run(board.game, board.bridge, "test", 1)

            board.human.getZone(ZoneType.Battlefield).remove(card)
            val cur = SnapshotCapture.run(board.game, board.bridge, "test", 2)
            val diff =
                StateMapper
                    .buildDiff(
                        prev,
                        cur,
                        FrameEventLog.EMPTY,
                        2,
                        "test",
                        board.bridge,
                        viewingSeatId = 1,
                        effectFacts = board.bridge.materializeEffectProjectionFacts(),
                        abilityExhaustionFacts = leyline.game.state.AbilityExhaustionFacts(),
                    ).gsm

            assertSoftly {
                prev.objects.keys shouldContain parentFid
                cur.objects.keys shouldNotContain parentFid
                diff.diffDeletedInstanceIdsList shouldContain parentIid
                diff.diffDeletedInstanceIdsList shouldContain companionIid
                diff.gameObjectsList.count { it.type == GameObjectType.Adventure_a4aa } shouldBe 0
                diff.gameObjectsList.map { it.instanceId } shouldNotContain companionIid
            }
        }

        test("a card moved from a hand into a library shows its identity only to the seats that could see it there") {
            val board =
                startWithBoard { _, _, ai ->
                    addCard("Bonecrusher Giant", ai, ZoneType.Hand)
                }
            val giant = board.ai.hand.card("Bonecrusher Giant")
            val prev = SnapshotCapture.run(board.game, board.bridge, "test", 1)
            board.game.action.moveToLibrary(giant, 0, null, null)
            val cur = SnapshotCapture.run(board.game, board.bridge, "test", 2)

            fun libraryObjects(viewingSeatId: Int) =
                StateMapper
                    .buildDiff(
                        prev,
                        cur,
                        FrameEventLog.EMPTY,
                        2,
                        "test",
                        board.bridge,
                        viewingSeatId = viewingSeatId,
                        effectFacts = board.bridge.materializeEffectProjectionFacts(),
                        abilityExhaustionFacts = leyline.game.state.AbilityExhaustionFacts(),
                    ).gsm.gameObjectsList
                    .filter { it.zoneId == ZoneIds.P2_LIBRARY && it.grpId != 0 }

            val owner = libraryObjects(viewingSeatId = 2)
            assertSoftly {
                libraryObjects(viewingSeatId = 1).map { it.instanceId } shouldBe emptyList()
                owner.map { it.visibility }.toSet() shouldBe setOf(Visibility.Private)
                owner.map { it.viewersList }.toSet() shouldBe setOf(listOf(2))
            }
        }

        test("a face-down exiled card shuffled into its owner's library shows no opponent its identity") {
            val board =
                startWithBoard { _, _, ai ->
                    addCard("Bonecrusher Giant", ai, ZoneType.Exile)
                }
            val giant = board.ai.exile.card("Bonecrusher Giant")
            giant.turnFaceDown(true)
            val prev = SnapshotCapture.run(board.game, board.bridge, "test", 1)
            board.game.action.moveToLibrary(giant, -1, null, null)
            val cur = SnapshotCapture.run(board.game, board.bridge, "test", 2)
            val opponentDiff =
                StateMapper
                    .buildDiff(
                        prev,
                        cur,
                        FrameEventLog.EMPTY,
                        2,
                        "test",
                        board.bridge,
                        viewingSeatId = 1,
                        effectFacts = board.bridge.materializeEffectProjectionFacts(),
                        abilityExhaustionFacts = leyline.game.state.AbilityExhaustionFacts(),
                    ).gsm
            val violations =
                InvariantChecker(InvariantSelection.only("viewer identity", InvariantCheck.ViewerIdentity))
                    .apply {
                        processAll(
                            listOf(
                                GREToClientMessage
                                    .newBuilder()
                                    .setType(GREMessageType.GameStateMessage_695e)
                                    .addSystemSeatIds(1)
                                    .setGameStateMessage(opponentDiff)
                                    .build(),
                            ),
                        )
                    }.violations

            violations.map { it.message } shouldBe emptyList()
        }
        test("a face-down exiled card a seat may look at keeps that seat as a viewer in the owner's library") {
            val board =
                startWithBoard { _, _, ai ->
                    addCard("Bonecrusher Giant", ai, ZoneType.Exile)
                }
            val giant = board.ai.exile.card("Bonecrusher Giant")
            giant.turnFaceDown(true)
            giant.addMayLookFaceDownExile(board.human)
            val prev = SnapshotCapture.run(board.game, board.bridge, "test", 1)
            board.game.action.moveToLibrary(giant, -1, null, null)
            val cur = SnapshotCapture.run(board.game, board.bridge, "test", 2)

            assertSoftly {
                for (seat in listOf(1, 2)) {
                    val family =
                        projectedDiff(board, prev, cur, seat).gameObjectsList.filter {
                            it.zoneId == ZoneIds.P2_LIBRARY &&
                                it.grpId != 0
                        }
                    family.map { it.viewersList }.toSet() shouldBe setOf(listOf(1, 2))
                }
            }
        }

        test("a card exiled face-down from a hand shows its face only to the seats that may look at it") {
            val board =
                startWithBoard { _, _, ai ->
                    addCard("Bonecrusher Giant", ai, ZoneType.Hand)
                }
            val giant = board.ai.hand.card("Bonecrusher Giant")
            val realGrpId = board.bridge.cardRepository.findGrpIdByName("Bonecrusher Giant")!!
            val prev = SnapshotCapture.run(board.game, board.bridge, "test", 1)
            val exiled = board.game.action.exile(giant, null, null)
            exiled.turnFaceDown(true)
            exiled.addMayLookFaceDownExile(board.ai)
            val cur = SnapshotCapture.run(board.game, board.bridge, "test", 2)

            fun exiledFamily(seat: Int): Pair<GameObjectInfo, List<GameObjectInfo>> {
                val objects = projectedDiff(board, prev, cur, seat).gameObjectsList
                val parent = objects.single { it.zoneId == ZoneIds.EXILE && it.type == GameObjectType.Card }
                return parent to objects.filter { it.parentId == parent.instanceId }
            }
            val (opponent, opponentFaces) = exiledFamily(1)
            val (owner, ownerFaces) = exiledFamily(2)
            assertSoftly {
                opponent.grpId shouldBe 3
                opponent.isFacedown shouldBe true
                opponentFaces shouldBe emptyList()
                owner.grpId shouldBe realGrpId
                owner.isFacedown shouldBe true
                owner.viewersList shouldBe listOf(2)
                ownerFaces.map { it.viewersList }.toSet() shouldBe setOf(listOf(2))
            }
        }
    })

private fun projectedDiff(
    board: leyline.testkit.Board,
    prev: leyline.game.snapshot.GsmSnapshot,
    cur: leyline.game.snapshot.GsmSnapshot,
    viewingSeatId: Int,
) = StateMapper
    .buildDiff(
        prev,
        cur,
        FrameEventLog.EMPTY,
        2,
        "test",
        board.bridge,
        viewingSeatId = viewingSeatId,
        effectFacts = board.bridge.materializeEffectProjectionFacts(),
        abilityExhaustionFacts = leyline.game.state.AbilityExhaustionFacts(),
    ).gsm
