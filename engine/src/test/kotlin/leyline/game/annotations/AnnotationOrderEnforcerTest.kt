package leyline.game.annotations

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import leyline.UnitTag
import leyline.bridge.types.toWireId
import leyline.game.annotations.AnnotationBuilder
import leyline.game.annotations.AnnotationOrderEnforcer
import leyline.game.eid
import leyline.game.event.DamageSourceKind
import leyline.game.grp
import leyline.game.iid
import leyline.game.mapping.ZoneIds
import leyline.game.sid
import leyline.game.wid
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.CounterType

class AnnotationOrderEnforcerTest :
    FunSpec({

        tags(UnitTag)

        test("rules that contradict each other keep the frame's order and name themselves in the cycle") {
            val unrelated = AnnotationBuilder.zoneTransfer(601.iid, 31, 33, "Discard", affectorId = 502.iid)
            val created = AnnotationBuilder.abilityInstanceCreated(501.iid, 500.iid, 31)
            val duplicate = AnnotationBuilder.abilityInstanceCreated(501.iid, 500.iid, 31)
            val input = listOf(unrelated, created, duplicate)

            assertSoftly {
                AnnotationOrderEnforcer.enforce(input) shouldBeSameInstanceAs input
                AnnotationOrderEnforcer.cycle(input) shouldBe
                    OrderCycle(
                        rules = listOf(AbilityCreationFirstRule.name),
                        rows = listOf(1, 2),
                        frameTypes = input.map { it.typeList },
                    )
                AnnotationOrderEnforcer.cycle(listOf(unrelated, created)).shouldBeNull()
            }
        }

        test("ability creation leads its discard cost without moving unrelated transfers") {
            val created = AnnotationBuilder.abilityInstanceCreated(501.iid, 500.iid, 31)
            val discard = AnnotationBuilder.zoneTransfer(600.iid, 31, 33, "Discard", affectorId = 501.iid)
            val unrelated = AnnotationBuilder.zoneTransfer(601.iid, 31, 33, "Discard", affectorId = 502.iid)
            val result = AnnotationOrderEnforcer.enforce(listOf(unrelated, discard, created))
            result shouldBe listOf(unrelated, created, discard)
        }

        test("draw and reallocation stay inside their owner's resolution bracket") {
            val changed = AnnotationBuilder.objectIdChanged(100.iid, 200.iid, 501.iid)
            val draw = AnnotationBuilder.zoneTransfer(200.iid, 32, 31, "Draw", affectorId = 501.iid)
            val start = AnnotationBuilder.resolutionStart(501.iid, 123.grp)
            val complete = AnnotationBuilder.resolutionComplete(501.iid, 123.grp)
            val unrelated = AnnotationBuilder.zoneTransfer(201.iid, 32, 31, "Draw", affectorId = 502.iid)
            val result = AnnotationOrderEnforcer.enforce(listOf(unrelated, changed, draw, start, complete))
            result shouldBe listOf(unrelated, start, changed, draw, complete)
        }

        test("source-owned reallocation stays inside its ability resolution bracket") {
            val changed = AnnotationBuilder.objectIdChanged(100.iid, 200.iid, 100.iid)
            val transfer = AnnotationBuilder.zoneTransfer(200.iid, 28, 29, "Warp", affectorId = 100.iid)
            val start = AnnotationBuilder.resolutionStart(501.iid, 372.grp)
            val complete = AnnotationBuilder.resolutionComplete(501.iid, 372.grp)
            val deleted = AnnotationBuilder.abilityInstanceDeleted(501.iid, 100.iid)
            val unrelated = AnnotationBuilder.objectIdChanged(101.iid, 201.iid)
            AnnotationOrderEnforcer.enforce(listOf(unrelated, changed, start, transfer, complete, deleted)) shouldBe
                listOf(unrelated, start, changed, transfer, complete, deleted)
        }

        test("countered target exits inside its causal resolution while resolving spell exits after completion") {
            val start = AnnotationBuilder.resolutionStart(501.iid, 123.grp)
            val complete = AnnotationBuilder.resolutionComplete(501.iid, 123.grp)
            val ownChanged = AnnotationBuilder.objectIdChanged(501.iid, 503.iid)
            val ownExit = AnnotationBuilder.zoneTransfer(503.iid, 27, 33, "Resolve")
            val targetChanged = AnnotationBuilder.objectIdChanged(500.iid, 502.iid, 501.iid)
            val targetExit = AnnotationBuilder.zoneTransfer(502.iid, 27, 37, "Countered", affectorId = 501.iid)
            val result = AnnotationOrderEnforcer.enforce(listOf(start, complete, ownChanged, ownExit, targetChanged, targetExit))
            result shouldBe listOf(start, targetChanged, targetExit, complete, ownChanged, ownExit)
        }

        test("fizzled spell self retirement remains after its resolution completes") {
            val start = AnnotationBuilder.resolutionStart(501.iid, 123.grp)
            val complete = AnnotationBuilder.resolutionComplete(501.iid, 123.grp)
            val changed = AnnotationBuilder.objectIdChanged(501.iid, 503.iid, 501.iid)
            val exit = AnnotationBuilder.zoneTransfer(503.iid, 27, 33, "Countered", affectorId = 501.iid)
            val input = listOf(start, complete, changed, exit)
            AnnotationOrderEnforcer.enforce(input) shouldBe input
        }

        test("countered stack exit without causal resolution owner keeps its chronology") {
            val start = AnnotationBuilder.resolutionStart(501.iid, 123.grp)
            val complete = AnnotationBuilder.resolutionComplete(501.iid, 123.grp)
            val changed = AnnotationBuilder.objectIdChanged(500.iid, 502.iid)
            val exit = AnnotationBuilder.zoneTransfer(502.iid, 27, 37, "Countered")
            val input = listOf(start, complete, changed, exit)
            AnnotationOrderEnforcer.enforce(input) shouldBe input
        }

        test("a battlefield arrival orders its hit without moving an earlier life change") {
            val enteredId = 200.iid
            val arrived = AnnotationBuilder.zoneTransfer(enteredId, ZoneIds.P2_GRAVEYARD, ZoneIds.BATTLEFIELD, "Return")
            val rename = AnnotationBuilder.objectIdChanged(100.iid, enteredId)
            val priorLoss = AnnotationBuilder.modifiedLife(1.sid, -3, enteredId)
            val hit = AnnotationBuilder.damageDealt(enteredId, 1.sid.toWireId(), 2, DamageSourceKind.SpellOrAbility)
            val loss = AnnotationBuilder.modifiedLife(1.sid, -2, enteredId)
            val gain = AnnotationBuilder.modifiedLife(1.sid, 4, 500.iid)
            val input = listOf(rename, priorLoss, hit, loss, gain, arrived)

            AnnotationOrderEnforcer.enforce(input) shouldBe listOf(rename, priorLoss, gain, arrived, hit, loss)
        }

        test("no-op when already ordered: ObjectIdChanged before ZoneTransfer") {
            val oic = AnnotationBuilder.objectIdChanged(origId = 100.iid, newId = 200.iid)
            val zt =
                AnnotationBuilder.zoneTransfer(
                    instanceId = 200.iid,
                    srcZoneId = 31,
                    destZoneId = 28,
                    category = "PlayLand",
                )
            val uat = AnnotationBuilder.userActionTaken(instanceId = 200.iid, seatId = 1.sid, actionType = ActionType.Play_add3)

            val result = AnnotationOrderEnforcer.enforce(listOf(oic, zt, uat))

            result.map { it.typeList.first() } shouldBe
                listOf(
                    AnnotationType.ObjectIdChanged,
                    AnnotationType.ZoneTransfer_af5a,
                    AnnotationType.UserActionTaken,
                )
        }

        test("a second rename waits for the transfer into a public intermediate zone") {
            val firstRename = AnnotationBuilder.objectIdChanged(100.iid, 101.iid)
            val secondRename = AnnotationBuilder.objectIdChanged(101.iid, 102.iid)
            val firstTransfer = AnnotationBuilder.zoneTransfer(101.iid, ZoneIds.P2_LIBRARY, ZoneIds.P2_GRAVEYARD, "Mill")
            val secondTransfer = AnnotationBuilder.zoneTransfer(102.iid, ZoneIds.P2_GRAVEYARD, ZoneIds.P2_HAND, "Return")

            AnnotationOrderEnforcer.enforce(listOf(firstRename, secondRename, secondTransfer, firstTransfer)) shouldBe
                listOf(firstRename, firstTransfer, secondRename, secondTransfer)
        }

        test("reorders when ZoneTransfer precedes ObjectIdChanged") {
            val oic = AnnotationBuilder.objectIdChanged(origId = 100.iid, newId = 200.iid)
            val zt =
                AnnotationBuilder.zoneTransfer(
                    instanceId = 200.iid,
                    srcZoneId = 31,
                    destZoneId = 28,
                    category = "CastSpell",
                )
            // Deliberately wrong order: ZT before OIC
            val result = AnnotationOrderEnforcer.enforce(listOf(zt, oic))

            result.map { it.typeList.first() } shouldBe
                listOf(
                    AnnotationType.ObjectIdChanged,
                    AnnotationType.ZoneTransfer_af5a,
                )
        }

        test("reorders PlayerSubmittedTargets before mana payment and cast confirm") {
            val mp = AnnotationBuilder.manaPaid(spellInstanceId = 344.iid, landInstanceId = 281.iid)
            val uat = AnnotationBuilder.userActionTaken(instanceId = 344.iid, seatId = 1.sid, actionType = ActionType.Cast)
            val psut = AnnotationBuilder.playerSubmittedTargets(instanceId = 344.iid, casterSeatId = 1.sid)

            // Deliberately wrong order: payment and confirm before target submission
            val result = AnnotationOrderEnforcer.enforce(listOf(mp, uat, psut))

            result.map { it.typeList.first() } shouldBe
                listOf(
                    AnnotationType.PlayerSubmittedTargets,
                    AnnotationType.ManaPaid,
                    AnnotationType.UserActionTaken,
                )
        }

        test("PlayerSubmittedTargets leads the frame; mana bracket keeps its order") {
            val aic = AnnotationBuilder.abilityInstanceCreated(abilityInstanceId = 104.iid, affectorId = 101.iid)
            val tup = AnnotationBuilder.tappedUntappedPermanent(permanentId = 101.iid, abilityId = 104.iid)
            val uatMana = AnnotationBuilder.userActionTaken(instanceId = 104.iid, seatId = 1.sid, actionType = ActionType.ActivateMana)
            val mp = AnnotationBuilder.manaPaid(spellInstanceId = 105.iid, landInstanceId = 101.iid)
            val aid = AnnotationBuilder.abilityInstanceDeleted(abilityInstanceId = 104.iid, affectorId = 101.iid)
            val uatCast = AnnotationBuilder.userActionTaken(instanceId = 105.iid, seatId = 1.sid, actionType = ActionType.Cast)
            val psut = AnnotationBuilder.playerSubmittedTargets(instanceId = 105.iid, casterSeatId = 1.sid)

            val result = AnnotationOrderEnforcer.enforce(listOf(aic, tup, uatMana, mp, aid, uatCast, psut))

            result.map { it.typeList.first() } shouldBe
                listOf(
                    AnnotationType.PlayerSubmittedTargets,
                    AnnotationType.AbilityInstanceCreated,
                    AnnotationType.TappedUntappedPermanent,
                    AnnotationType.UserActionTaken,
                    AnnotationType.ManaPaid,
                    AnnotationType.AbilityInstanceDeleted,
                    AnnotationType.UserActionTaken,
                )
        }

        test("PlayerSubmittedTargets and same-frame ObjectIdChanged for another card do not cycle") {
            val oic = AnnotationBuilder.objectIdChanged(origId = 106.iid, newId = 112.iid)
            val zt =
                AnnotationBuilder.zoneTransfer(
                    instanceId = 112.iid,
                    srcZoneId = 28,
                    destZoneId = 33,
                    category = "SBA_Damage",
                )
            val psut = AnnotationBuilder.playerSubmittedTargets(instanceId = 105.iid, casterSeatId = 1.sid)

            val result = AnnotationOrderEnforcer.enforce(listOf(oic, zt, psut))

            result.map { it.typeList.first() } shouldBe
                listOf(
                    AnnotationType.PlayerSubmittedTargets,
                    AnnotationType.ObjectIdChanged,
                    AnnotationType.ZoneTransfer_af5a,
                )
        }

        test("no-op when PlayerSubmittedTargets already leads payment and confirm") {
            val psut = AnnotationBuilder.playerSubmittedTargets(instanceId = 344.iid, casterSeatId = 1.sid)
            val mp = AnnotationBuilder.manaPaid(spellInstanceId = 344.iid, landInstanceId = 281.iid)
            val uat = AnnotationBuilder.userActionTaken(instanceId = 344.iid, seatId = 1.sid, actionType = ActionType.Cast)

            val input = listOf(psut, mp, uat)
            AnnotationOrderEnforcer.enforce(input) shouldBe input
        }

        test("no-op when no ObjectIdChanged present") {
            val zt =
                AnnotationBuilder.zoneTransfer(
                    instanceId = 200.iid,
                    srcZoneId = 27,
                    destZoneId = 28,
                    category = "Resolve",
                )
            val rs = AnnotationBuilder.resolutionStart(instanceId = 200.iid, grpId = 12345.grp)
            val rc = AnnotationBuilder.resolutionComplete(instanceId = 200.iid, grpId = 12345.grp)

            val input = listOf(rs, rc, zt)
            val result = AnnotationOrderEnforcer.enforce(input)

            result.map { it.typeList.first() } shouldBe
                listOf(
                    AnnotationType.ResolutionStart,
                    AnnotationType.ResolutionComplete,
                    AnnotationType.ZoneTransfer_af5a,
                )
        }

        test("handles multiple ObjectIdChanged for different cards") {
            val oic1 = AnnotationBuilder.objectIdChanged(origId = 100.iid, newId = 200.iid)
            val oic2 = AnnotationBuilder.objectIdChanged(origId = 300.iid, newId = 400.iid)
            val zt1 =
                AnnotationBuilder.zoneTransfer(
                    instanceId = 200.iid,
                    srcZoneId = 31,
                    destZoneId = 28,
                    category = "PlayLand",
                )
            val zt2 =
                AnnotationBuilder.zoneTransfer(
                    instanceId = 400.iid,
                    srcZoneId = 31,
                    destZoneId = 27,
                    category = "CastSpell",
                )

            // Both correctly ordered
            val result = AnnotationOrderEnforcer.enforce(listOf(oic1, zt1, oic2, zt2))
            result.map { it.typeList.first() } shouldBe
                listOf(
                    AnnotationType.ObjectIdChanged,
                    AnnotationType.ZoneTransfer_af5a,
                    AnnotationType.ObjectIdChanged,
                    AnnotationType.ZoneTransfer_af5a,
                )
        }

        test("fixes interleaved wrong order with multiple cards") {
            val oic1 = AnnotationBuilder.objectIdChanged(origId = 100.iid, newId = 200.iid)
            val oic2 = AnnotationBuilder.objectIdChanged(origId = 300.iid, newId = 400.iid)
            val zt1 =
                AnnotationBuilder.zoneTransfer(
                    instanceId = 200.iid,
                    srcZoneId = 31,
                    destZoneId = 28,
                    category = "PlayLand",
                )
            val zt2 =
                AnnotationBuilder.zoneTransfer(
                    instanceId = 400.iid,
                    srcZoneId = 31,
                    destZoneId = 27,
                    category = "CastSpell",
                )

            // Wrong: both ZTs before their OICs
            val result = AnnotationOrderEnforcer.enforce(listOf(zt1, zt2, oic1, oic2))

            // OIC1 should precede ZT1, OIC2 should precede ZT2
            val oic1Idx =
                result.indexOfFirst {
                    it.typeList.first() == AnnotationType.ObjectIdChanged &&
                        it.affectedIdsList.contains(100)
                }
            val zt1Idx =
                result.indexOfFirst {
                    it.typeList.first() == AnnotationType.ZoneTransfer_af5a &&
                        it.affectedIdsList.contains(200)
                }
            val oic2Idx =
                result.indexOfFirst {
                    it.typeList.first() == AnnotationType.ObjectIdChanged &&
                        it.affectedIdsList.contains(300)
                }
            val zt2Idx =
                result.indexOfFirst {
                    it.typeList.first() == AnnotationType.ZoneTransfer_af5a &&
                        it.affectedIdsList.contains(400)
                }

            oic1Idx shouldBeLessThan zt1Idx
            oic2Idx shouldBeLessThan zt2Idx
        }

        test("affectorId reference also triggers reorder") {
            val oic = AnnotationBuilder.objectIdChanged(origId = 100.iid, newId = 200.iid)
            val ann =
                AnnotationBuilder.userActionTaken(
                    instanceId = 200.iid,
                    seatId = 1.sid,
                    actionType = ActionType.Cast,
                )

            // Wrong order: UAT (which has affectedIds containing 200) before OIC
            val result = AnnotationOrderEnforcer.enforce(listOf(ann, oic))

            result.map { it.typeList.first() } shouldBe
                listOf(
                    AnnotationType.ObjectIdChanged,
                    AnnotationType.UserActionTaken,
                )
        }

        // ===== Rule 2: Same-card incremental chaining =====

        test("Rule 2: DamageDealt before LayeredEffectCreated on same card") {
            val cardId = 500.iid
            val damage =
                AnnotationBuilder.damageDealt(
                    sourceInstanceId = 100.iid,
                    targetId = cardId.toWireId(),
                    amount = 3,
                    sourceKind = DamageSourceKind.Combat,
                )
            val effect = AnnotationBuilder.layeredEffectCreated(effectId = 7001.eid, affectorId = cardId)

            // Correct order
            val result = AnnotationOrderEnforcer.enforce(listOf(damage, effect))
            result.map { it.typeList.first() } shouldBe
                listOf(
                    AnnotationType.DamageDealt_af5a,
                    AnnotationType.LayeredEffectCreated,
                )
        }

        test("Rule 2: reorders LayeredEffectCreated before DamageDealt on same card") {
            val cardId = 500.iid
            val damage =
                AnnotationBuilder.damageDealt(
                    sourceInstanceId = 100.iid,
                    targetId = cardId.toWireId(),
                    amount = 3,
                    sourceKind = DamageSourceKind.Combat,
                )
            val effect = AnnotationBuilder.layeredEffectCreated(effectId = 7001.eid, affectorId = cardId)

            // Wrong order: effect before damage
            val result = AnnotationOrderEnforcer.enforce(listOf(effect, damage))
            result.map { it.typeList.first() } shouldBe
                listOf(
                    AnnotationType.DamageDealt_af5a,
                    AnnotationType.LayeredEffectCreated,
                )
        }

        test("Rule 2: CounterAdded before LayeredEffectCreated on same card") {
            val cardId = 500.iid
            val counter = AnnotationBuilder.counterAdded(instanceId = cardId, counterType = CounterType.P1P1.number, amount = 1)
            val effect = AnnotationBuilder.layeredEffectCreated(effectId = 7002.eid, affectorId = cardId)

            // Wrong order
            val result = AnnotationOrderEnforcer.enforce(listOf(effect, counter))
            result.map { it.typeList.first() } shouldBe
                listOf(
                    AnnotationType.CounterAdded,
                    AnnotationType.LayeredEffectCreated,
                )
        }

        test("Rule 2: no-op when annotations affect different cards") {
            val damage =
                AnnotationBuilder.damageDealt(
                    sourceInstanceId = 100.iid,
                    targetId = 500.wid,
                    amount = 3,
                    sourceKind = DamageSourceKind.Combat,
                )
            val effect = AnnotationBuilder.layeredEffectCreated(effectId = 7001.eid, affectorId = 600.iid)

            // Different cards — no constraint, original order preserved
            val input = listOf(effect, damage)
            val result = AnnotationOrderEnforcer.enforce(input)
            result shouldBe input
        }

        test("source-owned attachment and layers finish before their ability completes") {
            val rs = AnnotationBuilder.resolutionStart(501.iid, 900.grp)
            val rc = AnnotationBuilder.resolutionComplete(501.iid, 900.grp)
            val aid = AnnotationBuilder.abilityInstanceDeleted(501.iid, 500.iid)
            val attached = AnnotationBuilder.attachmentCreated(500.iid, 502.iid)
            val layer = AnnotationBuilder.layeredEffectCreated(7005.eid, 500.iid)
            AnnotationOrderEnforcer.enforce(listOf(rs, rc, aid, layer, attached)) shouldBe listOf(rs, attached, layer, rc, aid)
        }

        test("attachment layers keep incremental ordering outside ability resolution") {
            val attached = AnnotationBuilder.attachmentCreated(500.iid, 502.iid)
            val layer = AnnotationBuilder.layeredEffectCreated(7005.eid, 500.iid)
            AnnotationOrderEnforcer.enforce(listOf(attached, layer)) shouldBe listOf(layer, attached)
            AnnotationOrderEnforcer.enforce(listOf(attached, layer), resolutionSourceOwners = mapOf(500 to 501)) shouldBe
                listOf(layer, attached)
        }

        test("LayeredEffectCreated stays inside its resolution bracket") {
            val abilityId = 501.iid
            val rs = AnnotationBuilder.resolutionStart(instanceId = abilityId, grpId = 76556.grp)
            val rc = AnnotationBuilder.resolutionComplete(instanceId = abilityId, grpId = 76556.grp)
            val deleted = AnnotationBuilder.abilityInstanceDeleted(abilityInstanceId = abilityId, affectorId = 500.iid)
            val created = AnnotationBuilder.layeredEffectCreated(effectId = 7005.eid, affectorId = abilityId)

            val result = AnnotationOrderEnforcer.enforce(listOf(rs, rc, deleted, created))

            result.map { it.typeList.first() } shouldBe
                listOf(
                    AnnotationType.ResolutionStart,
                    AnnotationType.LayeredEffectCreated,
                    AnnotationType.ResolutionComplete,
                    AnnotationType.AbilityInstanceDeleted,
                )
        }

        test("final Saga sacrifice follows chapter retirement without moving other sacrifices") {
            val changed = AnnotationBuilder.objectIdChanged(500.iid, 600.iid)
            val transfer = AnnotationBuilder.zoneTransfer(600.iid, ZoneIds.BATTLEFIELD, ZoneIds.P1_GRAVEYARD, "Sacrifice")
            val start = AnnotationBuilder.resolutionStart(501.iid, 123.grp)
            val complete = AnnotationBuilder.resolutionComplete(501.iid, 123.grp)
            val deleted = AnnotationBuilder.abilityInstanceDeleted(501.iid, 500.iid)
            val input = listOf(changed, transfer, start, complete, deleted)

            AnnotationOrderEnforcer.enforce(input, sagaInstanceIds = setOf(600)) shouldBe
                listOf(start, complete, deleted, changed, transfer)
            AnnotationOrderEnforcer.enforce(input) shouldBe input
        }

        test("every completed Saga chapter retires before its sacrifice") {
            val changed = AnnotationBuilder.objectIdChanged(500.iid, 600.iid)
            val transfer = AnnotationBuilder.zoneTransfer(600.iid, ZoneIds.BATTLEFIELD, ZoneIds.P1_GRAVEYARD, "Sacrifice")
            val firstStart = AnnotationBuilder.resolutionStart(501.iid, 123.grp)
            val firstComplete = AnnotationBuilder.resolutionComplete(501.iid, 123.grp)
            val firstDeleted = AnnotationBuilder.abilityInstanceDeleted(501.iid, 500.iid)
            val secondStart = AnnotationBuilder.resolutionStart(502.iid, 124.grp)
            val secondComplete = AnnotationBuilder.resolutionComplete(502.iid, 124.grp)
            val secondDeleted = AnnotationBuilder.abilityInstanceDeleted(502.iid, 500.iid)

            AnnotationOrderEnforcer.enforce(
                listOf(changed, transfer, firstStart, firstComplete, firstDeleted, secondStart, secondComplete, secondDeleted),
                sagaInstanceIds = setOf(600),
            ) shouldBe
                listOf(firstStart, firstComplete, firstDeleted, secondStart, secondComplete, secondDeleted, changed, transfer)
        }

        test("Rule 2: ControllerChanged before TappedUntapped on same card") {
            val cardId = 500.iid
            val tap = AnnotationBuilder.tappedUntappedPermanent(permanentId = cardId, abilityId = 501.iid, tapped = true)
            val steal = AnnotationBuilder.controllerChanged(affectorId = 502.iid, instanceId = cardId)

            // Wrong order: tap before steal
            val result = AnnotationOrderEnforcer.enforce(listOf(tap, steal))
            result.map { it.typeList.first() } shouldBe
                listOf(
                    AnnotationType.ControllerChanged,
                    AnnotationType.TappedUntappedPermanent,
                )
        }

        // ===== Rules 1 + 2 combined =====

        test("Rules 1+2: ObjectIdChanged + DamageDealt + LayeredEffectCreated") {
            val oic = AnnotationBuilder.objectIdChanged(origId = 100.iid, newId = 500.iid)
            val damage =
                AnnotationBuilder.damageDealt(
                    sourceInstanceId = 200.iid,
                    targetId = 500.wid,
                    amount = 2,
                    sourceKind = DamageSourceKind.Combat,
                )
            val effect = AnnotationBuilder.layeredEffectCreated(effectId = 7001.eid, affectorId = 500.iid)

            // Correct order
            val result = AnnotationOrderEnforcer.enforce(listOf(oic, damage, effect))
            result.map { it.typeList.first() } shouldBe
                listOf(
                    AnnotationType.ObjectIdChanged,
                    AnnotationType.DamageDealt_af5a,
                    AnnotationType.LayeredEffectCreated,
                )
        }

        // ===== Stability =====

        test("unrelated annotations are not disturbed") {
            val oic = AnnotationBuilder.objectIdChanged(origId = 100.iid, newId = 200.iid)
            val zt =
                AnnotationBuilder.zoneTransfer(
                    instanceId = 200.iid,
                    srcZoneId = 31,
                    destZoneId = 28,
                    category = "PlayLand",
                )
            // Unrelated annotation referencing a completely different ID
            val unrelated = AnnotationBuilder.tappedUntappedPermanent(permanentId = 500.iid, abilityId = 501.iid, tapped = true)

            val result = AnnotationOrderEnforcer.enforce(listOf(oic, unrelated, zt))

            // Unrelated stays between OIC and ZT (stable order preserved)
            result.map { it.typeList.first() } shouldBe
                listOf(
                    AnnotationType.ObjectIdChanged,
                    AnnotationType.TappedUntappedPermanent,
                    AnnotationType.ZoneTransfer_af5a,
                )
        }

        // ===== Rule 4: PhaseOrStepFirst =====

        test("Rule 4: committed Untap retains resumed effects before a later boundary") {
            val effect = AnnotationInfo.newBuilder().addType(AnnotationType.TappedUntappedPermanent).build()
            for (step in listOf(2, 3)) {
                val boundary = AnnotationBuilder.phaseOrStepModified(1.sid, 1, step)
                AnnotationOrderEnforcer.enforce(listOf(effect, boundary), wotc.mtgo.gre.external.messaging.Messages.Step.Untap) shouldBe
                    listOf(effect, boundary)
                AnnotationOrderEnforcer.enforce(listOf(effect, boundary), wotc.mtgo.gre.external.messaging.Messages.Step.None_a2cb) shouldBe
                    listOf(boundary, effect)
            }
        }

        test("Rule 4: reorders so PhaseOrStepModified leads") {
            val aic = AnnotationBuilder.abilityInstanceCreated(abilityInstanceId = 900.iid, sourceZoneId = 31)
            val counter = AnnotationBuilder.counterAdded(instanceId = 500.iid, counterType = CounterType.P1P1.number, amount = 1)
            val posm = AnnotationBuilder.phaseOrStepModified(activeSeat = 1.sid, phase = 3, step = 0)

            val result = AnnotationOrderEnforcer.enforce(listOf(aic, counter, posm))

            result.map { it.typeList.first() } shouldBe
                listOf(
                    AnnotationType.PhaseOrStepModified,
                    AnnotationType.AbilityInstanceCreated,
                    AnnotationType.CounterAdded,
                )
        }

        test("Rule 4: no-op when PhaseOrStepModified already first") {
            val posm = AnnotationBuilder.phaseOrStepModified(activeSeat = 1.sid, phase = 3, step = 0)
            val aic = AnnotationBuilder.abilityInstanceCreated(abilityInstanceId = 900.iid, sourceZoneId = 31)

            val input = listOf(posm, aic)
            val result = AnnotationOrderEnforcer.enforce(input)

            result shouldBe input
        }

        test("later phase boundaries do not precede natural untap changes") {
            val untap = AnnotationBuilder.phaseOrStepModified(1.sid, phase = 1, step = 1)
            val inside = AnnotationBuilder.phasedPermanent(500.iid, false)
            val untapped = AnnotationBuilder.tappedUntappedPermanent(500.iid, 500.iid, false)
            val upkeep = AnnotationBuilder.phaseOrStepModified(1.sid, phase = 1, step = 2)
            val input = listOf(untap, inside, untapped, upkeep, upkeep)
            AnnotationOrderEnforcer.enforce(input) shouldBe input
        }

        test("target submission can lead effects without cycling later phase boundaries") {
            val untap = AnnotationBuilder.phaseOrStepModified(1.sid, phase = 1, step = 1)
            val inside = AnnotationBuilder.phasedPermanent(500.iid, false)
            val upkeep = AnnotationBuilder.phaseOrStepModified(1.sid, phase = 1, step = 2)
            val submitted = AnnotationBuilder.playerSubmittedTargets(900.iid, 1.sid)
            val turn = AnnotationBuilder.newTurnStarted(1.sid)
            AnnotationOrderEnforcer.enforce(listOf(turn, untap, inside, upkeep, submitted)) shouldBe
                listOf(turn, untap, submitted, inside, upkeep)
        }

        test("Rule 4: no-op when PhaseOrStepModified absent") {
            val aic = AnnotationBuilder.abilityInstanceCreated(abilityInstanceId = 900.iid, sourceZoneId = 31)
            val counter = AnnotationBuilder.counterAdded(instanceId = 500.iid, counterType = CounterType.P1P1.number, amount = 1)

            val input = listOf(aic, counter)
            val result = AnnotationOrderEnforcer.enforce(input)

            result shouldBe input
        }

        test("Rule 4: multiple PhaseOrStepModified preserve relative order") {
            val aic = AnnotationBuilder.abilityInstanceCreated(abilityInstanceId = 900.iid, sourceZoneId = 31)
            val posmA = AnnotationBuilder.phaseOrStepModified(activeSeat = 1.sid, phase = 3, step = 0)
            val posmB = AnnotationBuilder.phaseOrStepModified(activeSeat = 1.sid, phase = 4, step = 0)

            // Wrong order: AIC before both PoSMs; PoSMs in (a, b) order
            val result = AnnotationOrderEnforcer.enforce(listOf(aic, posmA, posmB))

            // Both PoSMs lead, preserving (a, b) order; AIC trails.
            result.map { it.typeList.first() to it.detailsList.firstOrNull { d -> d.key == "phase" }?.getValueInt32(0) } shouldBe
                listOf(
                    AnnotationType.PhaseOrStepModified to 3,
                    AnnotationType.PhaseOrStepModified to 4,
                    AnnotationType.AbilityInstanceCreated to null,
                )
        }

        // ===== Rule 5: ResolveTransferOrdering =====

        test("Rule 5: moves Resolve ZoneTransfer after ResolutionComplete") {
            val rs = AnnotationBuilder.resolutionStart(instanceId = 200.iid, grpId = 12345.grp)
            val rc = AnnotationBuilder.resolutionComplete(instanceId = 200.iid, grpId = 12345.grp)
            val zt =
                AnnotationBuilder.zoneTransfer(
                    instanceId = 200.iid,
                    srcZoneId = 27,
                    destZoneId = 28,
                    category = "Resolve",
                )

            val result = AnnotationOrderEnforcer.enforce(listOf(rs, zt, rc))

            result.map { it.typeList.first() } shouldBe
                listOf(
                    AnnotationType.ResolutionStart,
                    AnnotationType.ResolutionComplete,
                    AnnotationType.ZoneTransfer_af5a,
                )
        }

        test("Rule 5: moves Resolve ZoneTransfer after the RS/RC pair") {
            val oic = AnnotationBuilder.objectIdChanged(origId = 100.iid, newId = 200.iid)
            val zt =
                AnnotationBuilder.zoneTransfer(
                    instanceId = 200.iid,
                    srcZoneId = 27,
                    destZoneId = 28,
                    category = "Resolve",
                )
            val rs = AnnotationBuilder.resolutionStart(instanceId = 200.iid, grpId = 12345.grp)
            val rc = AnnotationBuilder.resolutionComplete(instanceId = 200.iid, grpId = 12345.grp)

            val result = AnnotationOrderEnforcer.enforce(listOf(oic, zt, rs, rc))

            result.map { it.typeList.first() } shouldBe
                listOf(
                    AnnotationType.ObjectIdChanged,
                    AnnotationType.ResolutionStart,
                    AnnotationType.ResolutionComplete,
                    AnnotationType.ZoneTransfer_af5a,
                )
        }

        test("Rule 5: ignores non-Resolve ZoneTransfer") {
            val rs = AnnotationBuilder.resolutionStart(instanceId = 200.iid, grpId = 12345.grp)
            val rc = AnnotationBuilder.resolutionComplete(instanceId = 200.iid, grpId = 12345.grp)
            val zt =
                AnnotationBuilder.zoneTransfer(
                    instanceId = 200.iid,
                    srcZoneId = 31,
                    destZoneId = 28,
                    category = "PlayLand",
                )

            val input = listOf(rs, rc, zt)
            val result = AnnotationOrderEnforcer.enforce(input)

            result shouldBe input
        }

        test("Rule 5: leaves non-stack Resolve ZoneTransfer inside ResolutionStart and ResolutionComplete") {
            val rs = AnnotationBuilder.resolutionStart(instanceId = 200.iid, grpId = 12345.grp)
            val zt =
                AnnotationBuilder.zoneTransfer(
                    instanceId = 300.iid,
                    srcZoneId = ZoneIds.P1_LIBRARY,
                    destZoneId = ZoneIds.BATTLEFIELD,
                    category = "Resolve",
                )
            val rc = AnnotationBuilder.resolutionComplete(instanceId = 200.iid, grpId = 12345.grp)

            val input = listOf(rs, zt, rc)
            val result = AnnotationOrderEnforcer.enforce(input)

            result shouldBe input
        }

        test("Rule 5: moves non-stack Resolve ZoneTransfer inside the RS/RC pair") {
            val rs = AnnotationBuilder.resolutionStart(instanceId = 200.iid, grpId = 12345.grp)
            val oic = AnnotationBuilder.objectIdChanged(origId = 250.iid, newId = 300.iid)
            val zt =
                AnnotationBuilder.zoneTransfer(
                    instanceId = 300.iid,
                    srcZoneId = ZoneIds.P1_LIBRARY,
                    destZoneId = ZoneIds.BATTLEFIELD,
                    category = "Resolve",
                )
            val rc = AnnotationBuilder.resolutionComplete(instanceId = 200.iid, grpId = 12345.grp)

            val result = AnnotationOrderEnforcer.enforce(listOf(oic, zt, rs, rc))

            result.map { it.typeList.first() } shouldBe
                listOf(
                    AnnotationType.ResolutionStart,
                    AnnotationType.ObjectIdChanged,
                    AnnotationType.ZoneTransfer_af5a,
                    AnnotationType.ResolutionComplete,
                )
        }
    })
