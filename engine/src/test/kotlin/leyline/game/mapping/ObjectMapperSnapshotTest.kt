package leyline.game.mapping

import forge.game.card.Card
import forge.game.keyword.Keyword
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.SeatId
import leyline.game.seedDiffBaseline
import leyline.game.snapshot.CombatRole
import leyline.game.snapshot.EarthbendProjection
import leyline.game.snapshot.GsmSnapshot
import leyline.game.snapshot.SnapshotCapture
import leyline.game.state.AbilityRemoval
import leyline.game.state.EffectTracker
import leyline.testkit.Board
import leyline.testkit.BoardTest
import leyline.testkit.TestCardRegistry
import leyline.testkit.aiPlayer
import leyline.testkit.humanPlayer
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AttackState
import wotc.mtgo.gre.external.messaging.Messages.BlockState
import wotc.mtgo.gre.external.messaging.Messages.Visibility

/**
 * Verifies that [ObjectMapper.buildFromSnapshot] produces correct [GameObjectInfo] protos.
 *
 * Uses [Board.startWithBoard] for a synchronous board setup (~0.01s/test).
 */
class ObjectMapperSnapshotTest :
    BoardTest({

        test("ordinary face-down creatures retain attacking and blocking assignments") {
            val (bridge, game, _) = startWithBoard { _, human, _ -> addCard("Serra Angel", human, ZoneType.Battlefield) }
            val card = game.humanPlayer.battlefield.card("Serra Angel")
            card.turnFaceDown() shouldBe true
            val snapshot = SnapshotCapture.run(game, bridge, "test", 1).objects.getValue(ForgeCardId(card.id))
            val iid = bridge.getOrAllocInstanceId(ForgeCardId(card.id)).value
            snapshot.faceDownKind shouldBe null
            for (blocked in listOf(false, true)) {
                val attacker =
                    ObjectMapper.buildFromSnapshot(
                        snapshot.copy(combatRole = CombatRole.Attacker(2, blocked)),
                        iid,
                        ZoneIds.BATTLEFIELD,
                        1,
                        bridge.cardProto,
                    )
                assertSoftly {
                    attacker.isFacedown shouldBe true
                    attacker.attackState shouldBe AttackState.Attacking
                    attacker.attackInfo.targetId shouldBe 2
                    attacker.blockState shouldBe if (blocked) BlockState.Blocked else BlockState.Unblocked
                    attacker.uniqueAbilitiesCount shouldBe 0
                }
            }
            val blocker =
                ObjectMapper.buildFromSnapshot(
                    snapshot.copy(combatRole = CombatRole.Blocker(listOf(301, 302))),
                    iid,
                    ZoneIds.BATTLEFIELD,
                    1,
                    bridge.cardProto,
                )
            assertSoftly {
                blocker.isFacedown shouldBe true
                blocker.blockState shouldBe BlockState.Blocking
                blocker.blockInfo.attackerIdsList shouldBe listOf(301, 302)
                blocker.uniqueAbilitiesCount shouldBe 0
            }
        }

        test("face-down projection retains explicit granted abilities without revealing printed abilities") {
            val (bridge, game, _) = startWithBoard { _, human, _ -> addCard("Serra Angel", human, ZoneType.Battlefield) }
            val card = game.humanPlayer.battlefield.card("Serra Angel")
            card.turnFaceDown() shouldBe true
            val snapshot = SnapshotCapture.run(game, bridge, "test", 1).objects.getValue(ForgeCardId(card.id))
            val iid = bridge.getOrAllocInstanceId(ForgeCardId(card.id)).value
            val grant =
                EffectTracker.TrackedGrantedAbility(
                    syntheticId = 901,
                    fingerprint = EffectTracker.GrantedAbilityFingerprint(iid, 1L, 2L, 90001, null, 902),
                    abilityGrpId = 90001,
                    uniqueAbilityId = 902,
                )
            val projected =
                ObjectMapper.buildFromSnapshot(
                    snapshot,
                    iid,
                    ZoneIds.BATTLEFIELD,
                    1,
                    bridge.cardProto,
                    grantedAbilitySnapshot =
                        mapOf(
                            iid to listOf(grant),
                        ),
                )
            assertSoftly {
                projected.isFacedown shouldBe true
                projected.name shouldBe 0
                projected.uniqueAbilitiesList.map { it.id to it.grpId } shouldBe listOf(902 to 90001)
            }
        }

        test("removed rows drop printed and component rows while keeping later grants and parallel origins") {
            val (b, game, _) = startWithBoard { _, human, _ -> addCard("Serra Angel", human, ZoneType.Battlefield) }
            val card = game.humanPlayer.battlefield.card("Serra Angel")
            val fid = ForgeCardId(card.id)
            val iid = b.getOrAllocInstanceId(fid).value
            val base =
                SnapshotCapture.run(game, b, "test", 0).objects.getValue(fid).copy(
                    isMergedPermanent = true,
                    mergedComponentAbilityGrpIds = listOf(80001, 80002),
                    mergedComponentAbilityOriginalCardGrpIds = listOf(90001, 90002),
                )
            val grants =
                mapOf(
                    iid to
                        listOf(
                            EffectTracker.KeywordEntry(1L, 2L, "Haste", abilityGrpId = 9),
                            EffectTracker.KeywordEntry(20L, 3L, "Flying", abilityGrpId = 8),
                        ),
                )
            val removal =
                AbilityRemoval(
                    timestamp = 10L,
                    staticId = 4L,
                    scope = AbilityRemoval.Scope.All,
                    removedAbilityGrpIds = b.cardProto.staticAbilityGrpIds(base.grpId) + 80001,
                )

            fun project(snapshot: leyline.game.snapshot.CardSnapshot) =
                ObjectMapper.buildFromSnapshot(snapshot, iid, ZoneIds.BATTLEFIELD, 1, b.cardProto, keywordSnapshot = grants)
            val native = project(base)
            val removed = project(base.copy(abilityRemovals = listOf(removal)))
            val printed = b.cardProto.staticAbilityGrpIds(base.grpId).size
            val haste = printed
            val component = printed + 2
            val keep = native.uniqueAbilitiesList.indices.filter { it >= printed && it != haste && it != component }
            assertSoftly {
                removed.uniqueAbilitiesList.map { it.grpId } shouldBe keep.map { native.getUniqueAbilities(it).grpId }
                removed.uniqueAbilitiesList.map { it.grpId } shouldBe listOf(8, 80002)
                removed.abilityOriginalCardGrpIdsList shouldBe keep.map(native::getAbilityOriginalCardGrpIds)
                project(base.copy(abilityRemovals = emptyList())).toByteArray().toList() shouldBe native.toByteArray().toList()
                ObjectMapper
                    .buildProvisionalCombatObject(
                        base.copy(abilityRemovals = listOf(removal)),
                        iid,
                        ZoneIds.BATTLEFIELD,
                        1,
                        b.cardProto,
                        keywordGrants = grants.getValue(iid),
                    ).let { echo ->
                        echo.uniqueAbilitiesList shouldBe removed.uniqueAbilitiesList
                        echo.abilityOriginalCardGrpIdsList shouldBe removed.abilityOriginalCardGrpIdsList
                    }
            }
        }

        test("removed printed rows drop before an earthbend Haste row and its trailing origin") {
            val (b, game, _) = startWithBoard { _, human, _ -> addCard("Serra Angel", human, ZoneType.Battlefield) }
            val card = game.humanPlayer.battlefield.card("Serra Angel")
            val fid = ForgeCardId(card.id)
            val iid = b.getOrAllocInstanceId(fid).value
            val base = SnapshotCapture.run(game, b, "test", 0).objects.getValue(fid)
            val printed = b.cardProto.staticAbilityGrpIds(base.grpId)
            val removal =
                AbilityRemoval(timestamp = 10L, staticId = 4L, scope = AbilityRemoval.Scope.All, removedAbilityGrpIds = printed)
            val projected =
                ObjectMapper.buildFromSnapshot(
                    base.copy(abilityRemovals = listOf(removal)),
                    iid,
                    ZoneIds.BATTLEFIELD,
                    1,
                    b.cardProto,
                    earthbend = EarthbendProjection(97490, 9, 203),
                )
            assertSoftly {
                projected.uniqueAbilitiesList.map { it.id to it.grpId } shouldBe listOf(203 to 9)
                projected.abilityOriginalCardGrpIdsList shouldBe listOf(97490)
            }
        }

        test("earthbend haste keeps its own slot beside another haste grant") {
            val (b, game, _) = startWithBoard { _, human, _ -> addCard("Forest", human, ZoneType.Battlefield) }
            val fid =
                ForgeCardId(
                    game.humanPlayer.battlefield
                        .card("Forest")
                        .id,
                )
            val iid = b.getOrAllocInstanceId(fid).value
            val otherHaste =
                EffectTracker.KeywordEntry(timestamp = 1L, staticId = 5L, keyword = "Haste", abilityGrpId = 9, uniqueAbilityId = 7014)
            val projected =
                ObjectMapper.buildFromSnapshot(
                    SnapshotCapture.run(game, b, "test", 0).objects.getValue(fid),
                    iid,
                    ZoneIds.BATTLEFIELD,
                    1,
                    b.cardProto,
                    keywordSnapshot = mapOf(iid to listOf(otherHaste)),
                    earthbend = EarthbendProjection(97490, 9, 203),
                )
            projected.uniqueAbilitiesList.filter { it.grpId == 9 }.map { it.id } shouldBe listOf(7014, 203)
        }

        test("off-battlefield hand card: snapshot fields are correct") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Grizzly Bears", human, ZoneType.Hand)
                }
            val card =
                game.humanPlayer.hand.card("Grizzly Bears")
            val fid = ForgeCardId(card.id)
            val instanceId = b.getOrAllocInstanceId(fid).value

            b.seedDiffBaseline(game)
            val snap = SnapshotCapture.run(game, b, "test", 0)
            val cardSnap = snap.objects.getValue(fid)

            val fromSnap = ObjectMapper.buildFromSnapshot(cardSnap, instanceId, ZoneIds.P1_HAND, 1, b.cardProto)

            assertSoftly {
                fromSnap.instanceId shouldBe instanceId
                fromSnap.zoneId shouldBe ZoneIds.P1_HAND
                fromSnap.ownerSeatId shouldBe 1
                fromSnap.controllerSeatId shouldBe 1
                fromSnap.isTapped shouldBe false
            }
        }

        test("on-battlefield creature: P/T + tapped + sickness captured") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Grizzly Bears", human, ZoneType.Battlefield)
                }
            val card =
                game.humanPlayer.battlefield.card("Grizzly Bears")
            val fid = ForgeCardId(card.id)
            val instanceId = b.getOrAllocInstanceId(fid).value

            b.seedDiffBaseline(game)
            val snap = SnapshotCapture.run(game, b, "test", 0)
            val cardSnap = snap.objects.getValue(fid)

            assertSoftly {
                cardSnap.isOnBattlefield shouldBe true
                cardSnap.netPower shouldNotBe null
                cardSnap.netToughness shouldNotBe null
            }

            val fromSnap =
                ObjectMapper.buildFromSnapshot(
                    cardSnap,
                    instanceId,
                    ZoneIds.BATTLEFIELD,
                    1,
                    b.cardProto,
                    Visibility.Public,
                )

            assertSoftly {
                fromSnap.power.value shouldBe card.netPower
                fromSnap.toughness.value shouldBe card.netToughness
                fromSnap.isTapped shouldBe card.isTapped
            }
        }

        test("embedded control age leaves creature sickness and offers byte for byte unchanged") {
            val (bridge, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Mishra's Factory", human, ZoneType.Battlefield)
                    addCard("Forest", human, ZoneType.Battlefield)
                    addCard("Grizzly Bears", human, ZoneType.Battlefield)
                }
            val factory = game.humanPlayer.battlefield.card("Mishra's Factory")
            val bear = game.humanPlayer.battlefield.card("Grizzly Bears")
            factory.setSickness(true)
            bear.setSickness(true)
            val native = SnapshotCapture.run(game, bridge, "test", 0)
            val embedded =
                native.copy(
                    boundCards =
                        native.boundCards.mapValues { (_, card) ->
                            card.copy(snapshot = card.snapshot.copy(forgeFirstTurnControlled = true))
                        },
                )

            fun objectFor(
                snapshot: GsmSnapshot,
                card: Card,
                zoneId: Int = ZoneIds.BATTLEFIELD,
            ) = ObjectMapper.buildFromSnapshot(
                snapshot.objects.getValue(ForgeCardId(card.id)),
                bridge.instanceId(card),
                zoneId,
                1,
                bridge.cardProto,
            )

            val nativeFactory = objectFor(native, factory)
            val embeddedFactory = objectFor(embedded, factory)
            val nativeBear = objectFor(native, bear)
            val nativeOffers = ActionMapper.buildFromSnapshot(1, native, bridge)
            val embeddedOffers = ActionMapper.buildFromSnapshot(1, embedded, bridge)
            assertSoftly {
                nativeFactory.hasForgeFirstTurnControlled() shouldBe false
                embeddedFactory.forgeFirstTurnControlled shouldBe true
                embeddedFactory
                    .toBuilder()
                    .clearForgeFirstTurnControlled()
                    .build()
                    .toByteArray() shouldBe nativeFactory.toByteArray()
                objectFor(embedded, factory, ZoneIds.P1_HAND).hasForgeFirstTurnControlled() shouldBe false
                nativeBear.hasSummoningSickness shouldBe true
                objectFor(embedded, bear).toByteArray() shouldBe nativeBear.toByteArray()
                nativeOffers.actionsList.any {
                    it.instanceId == nativeFactory.instanceId && it.actionType == ActionType.ActivateMana
                } shouldBe true
                embeddedOffers.toByteArray() shouldBe nativeOffers.toByteArray()
            }
        }

        test("parameterized keyword grants project exact unique ability identities") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Grizzly Bears", human, ZoneType.Battlefield)
                }
            val card = game.humanPlayer.battlefield.card("Grizzly Bears")
            val forgeCardId = ForgeCardId(card.id)
            val instanceId = b.getOrAllocInstanceId(forgeCardId).value
            val snap = SnapshotCapture.run(game, b, "test", 0)
            val cardSnap = snap.objects.getValue(forgeCardId)
            val keywords =
                listOf(
                    Keyword.getInstance("Hexproof:Blue") to 192,
                    Keyword.getInstance("Hexproof:Black") to 193,
                    Keyword.getInstance("Protection:Blue") to 186,
                )
            val keywordSnapshot =
                mapOf(
                    instanceId to
                        keywords.map { (keyword, expectedGrpId) ->
                            EffectTracker.KeywordEntry(
                                timestamp = 1L,
                                staticId = 5L,
                                keyword = keyword.title,
                                abilityGrpId = expectedGrpId,
                            )
                        } + EffectTracker.KeywordEntry(timestamp = 2L, staticId = 6L, keyword = "Flying"),
                )

            val projected =
                ObjectMapper.buildFromSnapshot(
                    cardSnap,
                    instanceId,
                    ZoneIds.BATTLEFIELD,
                    1,
                    b.cardProto,
                    Visibility.Public,
                    keywordSnapshot,
                )

            projected
                .uniqueAbilitiesList
                .map { it.grpId }
                .filter { it in setOf(8, 186, 192, 193) }
                .sorted() shouldBe
                listOf(8, 186, 192, 193)
        }

        test("graveyard card: visibility and zone are correct") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Grizzly Bears", human, ZoneType.Graveyard)
                }
            val card =
                game.humanPlayer.graveyard.card("Grizzly Bears")
            val fid = ForgeCardId(card.id)
            val instanceId = b.getOrAllocInstanceId(fid).value

            b.seedDiffBaseline(game)
            val snap = SnapshotCapture.run(game, b, "test", 0)
            val cardSnap = snap.objects.getValue(fid)

            cardSnap.isOnBattlefield shouldBe false

            val fromSnap =
                ObjectMapper.buildFromSnapshot(
                    cardSnap,
                    instanceId,
                    ZoneIds.P1_GRAVEYARD,
                    1,
                    b.cardProto,
                    Visibility.Public,
                )

            assertSoftly {
                fromSnap.zoneId shouldBe ZoneIds.P1_GRAVEYARD
                fromSnap.visibility shouldBe Visibility.Public
            }
        }

        test("planeswalker loyalty is captured in snapshot") {
            TestCardRegistry.ensureCardRegistered("Chandra, Torch of Defiance")

            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Chandra, Torch of Defiance", human, ZoneType.Battlefield)
                }
            val card =
                game.humanPlayer.battlefield.card("Chandra, Torch of Defiance")
            val fid = ForgeCardId(card.id)
            val instanceId = b.getOrAllocInstanceId(fid).value

            b.seedDiffBaseline(game)
            val snap = SnapshotCapture.run(game, b, "test", 0)
            val cardSnap = snap.objects.getValue(fid)

            val fromSnap =
                ObjectMapper.buildFromSnapshot(
                    cardSnap,
                    instanceId,
                    ZoneIds.BATTLEFIELD,
                    1,
                    b.cardProto,
                    Visibility.Public,
                )

            fromSnap.loyalty.value shouldBe card.currentLoyalty
        }

        test("buildFromSnapshot owner/controller seats correct for AI cards") {
            val (b, game, _) =
                startWithBoard { _, _, ai ->
                    addCard("Grizzly Bears", ai, ZoneType.Battlefield)
                }
            val card =
                game.aiPlayer.battlefield.card("Grizzly Bears")
            val fid = ForgeCardId(card.id)
            val instanceId = b.getOrAllocInstanceId(fid).value

            b.seedDiffBaseline(game)
            val snap = SnapshotCapture.run(game, b, "test", 0)
            val cardSnap = snap.objects.getValue(fid)

            assertSoftly {
                cardSnap.owner shouldBe SeatId(2)
                cardSnap.controller shouldBe SeatId(2)
            }

            val fromSnap =
                ObjectMapper.buildFromSnapshot(
                    cardSnap,
                    instanceId,
                    ZoneIds.BATTLEFIELD,
                    2,
                    b.cardProto,
                    Visibility.Public,
                )

            assertSoftly {
                fromSnap.ownerSeatId shouldBe 2
                fromSnap.controllerSeatId shouldBe 2
            }
        }
    })
