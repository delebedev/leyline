package leyline.game.mapping

import forge.game.card.Card
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import leyline.bridge.types.ForgeCardId
import leyline.game.snapshot.SnapshotCapture
import leyline.testkit.BoardTest
import leyline.testkit.TestCardRegistry
import leyline.testkit.humanPlayer

class ObjectMapperTest :
    BoardTest({

        test("overwriting a name changes the title without replacing the permanent or its abilities") {
            lateinit var angel: Card
            val board =
                startWithBoard { _, human, ai ->
                    angel = addCard("Serra Angel", human)
                    addCard("Grizzly Bears", ai)
                }
            val instanceId = board.instanceId(angel.id)
            val repo = board.bridge.cardRepository
            val angelGrpId = checkNotNull(repo.findGrpIdByName("Serra Angel"))
            val bearGrpId = checkNotNull(repo.findGrpIdByName("Grizzly Bears"))
            val angelTitle = checkNotNull(repo.findByGrpId(angelGrpId)).titleId
            val bearTitle = checkNotNull(repo.findByGrpId(bearGrpId)).titleId
            val printedAbilities = board.bridge.cardProto.staticAbilityGrpIds(angelGrpId)
            printedAbilities.shouldNotBeEmpty()

            val timestamp = board.game.nextTimestamp
            angel.addChangedName("Grizzly Bears", false, timestamp, 0)
            angel.name shouldBe "Grizzly Bears"

            val renamed =
                board
                    .bundleBuilder()
                    .prepareFullState(board.game, board.counter.nextGsId())
                    .result.gsm.gameObjectsList
                    .single { it.instanceId == instanceId }
            assertSoftly {
                renamed.grpId shouldBe angelGrpId
                renamed.overlayGrpId shouldBe angelGrpId
                renamed.name shouldBe bearTitle
                renamed.uniqueAbilitiesList.map { it.grpId } shouldBe printedAbilities
            }

            val restored =
                board
                    .snapshotDiff {
                        angel.removeChangedName(timestamp, 0) shouldBe true
                    }.gameObjectsList
                    .single { it.instanceId == instanceId }
            assertSoftly {
                restored.grpId shouldBe angelGrpId
                restored.name shouldBe angelTitle
                restored.uniqueAbilitiesList.map { it.grpId } shouldBe printedAbilities
            }
        }

        test("DFC card has othersideGrpId set") {
            // Register back face in test card DB (startWithBoard only registers board cards)
            TestCardRegistry.ensureCardRegistered("Revealing Eye")

            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Concealing Curtains", human, ZoneType.Battlefield)
                }
            val card =
                game.humanPlayer
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .first { it.name == "Concealing Curtains" }
            val fid = ForgeCardId(card.id)
            val instanceId = b.getOrAllocInstanceId(fid).value
            val zoneId = ZoneIds.BATTLEFIELD

            val snap = SnapshotCapture.run(game, b, "test", 0)
            val cardSnap = snap.objects.getValue(fid)
            val obj = ObjectMapper.buildFromSnapshot(cardSnap, instanceId, zoneId, 1, b.cardProto)

            val frontGrpId = b.cardRepository.findGrpIdByName("Concealing Curtains")!!
            val backGrpId = b.cardRepository.findGrpIdByName("Revealing Eye")!!
            obj.grpId shouldBe frontGrpId
            obj.othersideGrpId shouldBe backGrpId
        }

        test("non-DFC card has othersideGrpId zero") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Grizzly Bears", human, ZoneType.Battlefield)
                }
            val card =
                game.humanPlayer
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .first { it.name == "Grizzly Bears" }
            val fid = ForgeCardId(card.id)
            val instanceId = b.getOrAllocInstanceId(fid).value
            val zoneId = ZoneIds.BATTLEFIELD

            val snap = SnapshotCapture.run(game, b, "test", 0)
            val cardSnap = snap.objects.getValue(fid)
            val obj = ObjectMapper.buildFromSnapshot(cardSnap, instanceId, zoneId, 1, b.cardProto)

            obj.othersideGrpId shouldBe 0
        }

        test("buildAbilityObject sets grpId (ability) and objectSourceGrpId (host card) independently") {
            // Locks in the projection split that decouples the ability row id
            // (e.g. 86 for Cascade) from the source card's grpId. Pre-fix these
            // two fields collapsed to the same value; the fix reroutes any
            // future regression that re-collapses them straight into this test.
            val abilityGrpId = 86 // Cascade
            val sourceCardGrpId = 93301 // Bloodbraid Elf (canonical Cascade host)
            val abilityIid = 9999

            val obj =
                ObjectMapper.buildAbilityObject(
                    grpId = abilityGrpId,
                    sourceCardGrpId = sourceCardGrpId,
                    instanceId = abilityIid,
                    ownerSeatId = 1,
                    controllerSeatId = 2,
                )

            io.kotest.assertions.assertSoftly {
                obj.type shouldBe wotc.mtgo.gre.external.messaging.Messages.GameObjectType.Ability
                obj.zoneId shouldBe ZoneIds.STACK
                obj.grpId shouldBe abilityGrpId
                obj.objectSourceGrpId shouldBe sourceCardGrpId
                obj.instanceId shouldBe abilityIid
                obj.ownerSeatId shouldBe 1
                obj.controllerSeatId shouldBe 2
                // protocol: Ability.identity-only
                obj.cardTypesCount shouldBe 0
                obj.hasPower() shouldBe false
                obj.uniqueAbilitiesCount shouldBe 0
                obj.overlayGrpId shouldBe 0
            }
        }
    })
