package leyline.copilot

import forge.ai.simulation.GameStateEvaluator
import forge.card.CardStateName
import forge.game.ability.ApiType
import forge.game.card.CounterEnumType
import forge.game.phase.PhaseType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.InstanceId
import leyline.game.snapshot.GsmSnapshot
import leyline.testkit.SessionTest
import leyline.testkit.TestCardRegistry
import leyline.testkit.battlefield
import leyline.testkit.card
import leyline.testkit.graveyard
import leyline.testkit.hand
import leyline.testkit.planeswalkerDamageRecipient
import leyline.tooling.headless.cardIn
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.AttackInfo
import wotc.mtgo.gre.external.messaging.Messages.AttackState
import wotc.mtgo.gre.external.messaging.Messages.BlockInfo
import wotc.mtgo.gre.external.messaging.Messages.BlockState
import wotc.mtgo.gre.external.messaging.Messages.CardColor
import wotc.mtgo.gre.external.messaging.Messages.CardType
import wotc.mtgo.gre.external.messaging.Messages.GameObjectInfo
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.Int32Value
import wotc.mtgo.gre.external.messaging.Messages.KeyValuePairInfo
import wotc.mtgo.gre.external.messaging.Messages.KeyValuePairValueType
import wotc.mtgo.gre.external.messaging.Messages.Phase
import wotc.mtgo.gre.external.messaging.Messages.PlayerInfo
import wotc.mtgo.gre.external.messaging.Messages.Step
import wotc.mtgo.gre.external.messaging.Messages.SubType
import wotc.mtgo.gre.external.messaging.Messages.SuperType
import wotc.mtgo.gre.external.messaging.Messages.TurnInfo
import wotc.mtgo.gre.external.messaging.Messages.ZoneInfo
import wotc.mtgo.gre.external.messaging.Messages.ZoneType
import forge.game.zone.ZoneType as ForgeZoneType

/**
 * Round-trip fidelity: serialize a running game's Full GSM, hydrate a second
 * standalone game from it, and compare the hydrated Forge state against the
 * source Forge state on every field the serializer claims to carry.
 */
@Suppress("MissingAssertSoftly", "LargeClass") // Fidelity cases share one hydrated-state lifecycle fixture.
class SnapshotHydrationTest :
    SessionTest({

        test("pre-turn snapshot uses decision player and a valid puzzle turn") {
            val gsm =
                GameStateMessage
                    .newBuilder()
                    .setTurnInfo(TurnInfo.newBuilder().setDecisionPlayer(2))
                    .addPlayers(PlayerInfo.newBuilder().setSystemSeatNumber(1).setLifeTotal(20))
                    .addPlayers(PlayerInfo.newBuilder().setSystemSeatNumber(2).setLifeTotal(20))
                    .build()

            val lines = SnapshotHydration.toPuzzleLines(gsm, 2, TestCardRegistry.repo)
            lines.filter { it.startsWith("ActivePlayer=") || it.startsWith("Turn=") } shouldBe
                listOf("ActivePlayer=P1", "Turn=1")

            val hydrated = SnapshotHydration.hydrate(gsm, 2, TestCardRegistry.repo)
            try {
                hydrated.getGame().shouldNotBeNull()
            } finally {
                hydrated.teardownResources()
            }
        }

        test("Blood token retains token identity and its draw ability through state copies") {
            val tokenGrpId = 990_003
            TestCardRegistry.repo.register(tokenGrpId, "Blood")
            val gsm =
                battlefieldGsm()
                    .addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(201)
                            .setGrpId(tokenGrpId)
                            .setType(GameObjectType.Token)
                            .setZoneId(7)
                            .setOwnerSeatId(2)
                            .setControllerSeatId(2)
                            .addCardTypes(CardType.Artifact_a80b)
                            .addSubtypes(SubType.Blood_a8d0),
                    ).build()
            val hydrated = SnapshotHydration.hydrate(gsm, 1, TestCardRegistry.repo)
            try {
                val game = hydrated.getGame().shouldNotBeNull()
                val token = cardIn(game.players[1], ForgeZoneType.Battlefield, "Blood Token")
                token.isToken shouldBe true
                token.isSplitCard shouldBe false
                TestCardRegistry.repo.grpIdOf(token) shouldBe tokenGrpId
                token.spellAbilities.any { it.api == ApiType.Draw } shouldBe true
                game.copyLastState()
            } finally {
                hydrated.teardownResources()
            }
        }

        test("token attachment target hydrates as a Forge token") {
            val tokenGrpId = 990_001
            val tokenIid = 201
            val auraIid = 202
            val pacifismGrpId = TestCardRegistry.ensureCardRegistered("Pacifism")
            TestCardRegistry.repo.register(tokenGrpId, "Spider")
            val gsm =
                battlefieldGsm()
                    .addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(tokenIid)
                            .setGrpId(tokenGrpId)
                            .setType(GameObjectType.Token)
                            .setZoneId(7)
                            .setOwnerSeatId(2)
                            .setControllerSeatId(2)
                            .addCardTypes(CardType.Creature)
                            .addSubtypes(SubType.Spider)
                            .addColor(CardColor.Green_a3b0)
                            .setPower(Int32Value.newBuilder().setValue(1))
                            .setToughness(Int32Value.newBuilder().setValue(2)),
                    ).addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(auraIid)
                            .setGrpId(pacifismGrpId)
                            .setType(GameObjectType.Card)
                            .setZoneId(7)
                            .setOwnerSeatId(1)
                            .setControllerSeatId(1),
                    ).addPersistentAnnotations(
                        AnnotationInfo
                            .newBuilder()
                            .setId(300)
                            .addType(AnnotationType.Attachment)
                            .setAffectorId(auraIid)
                            .addAffectedIds(tokenIid),
                    ).build()

            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
            try {
                val game = hydrated.bridge.getGame().shouldNotBeNull()
                val token =
                    game.players[1]
                        .getZone(ForgeZoneType.Battlefield)
                        .cards
                        .single { it.name == "Spider" }
                val aura =
                    game.players[0]
                        .getZone(ForgeZoneType.Battlefield)
                        .cards
                        .single { it.name == "Pacifism" }

                token.isToken shouldBe true
                token.basePower shouldBe 1
                token.baseToughness shouldBe 2
                aura.entityAttachedTo shouldBe token
                hydrated.fidelity.features
                    .first { it.feature == "attachments" }
                    .status shouldBe "carried"
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("back-face Aura hydrates in its back state attached to its creature") {
            val targetIid = 201
            val auraIid = 202
            val targetGrpId = TestCardRegistry.ensureCardRegistered("Grizzly Bears")
            val gsm =
                battlefieldGsm()
                    .addGameObjects(creatureObject(targetIid, targetGrpId, seat = 2))
                    .addGameObjects(auraObject(auraIid, faceGrpId("Lanterns' Lift"), seat = 1))
                    .addPersistentAnnotations(attachmentAnnotation(auraIid, targetIid))
                    .build()

            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
            try {
                val game = hydrated.bridge.getGame().shouldNotBeNull()
                val target = cardIn(game.players[1], ForgeZoneType.Battlefield, "Grizzly Bears")
                val aura = cardIn(game.players[0], ForgeZoneType.Battlefield, "Lanterns' Lift")

                assertSoftly {
                    aura.isBackSide shouldBe true
                    aura.entityAttachedTo shouldBe target
                    hydrated.fidelity.features
                        .single { it.feature == "attachments" }
                        .status shouldBe "carried"
                }
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("a bestowed creature hydrates as an Aura on its creature and is a creature again without it") {
            val targetIid = 201
            val satyrIid = 202
            val target = creatureObject(targetIid, TestCardRegistry.ensureCardRegistered("Grizzly Bears"), seat = 1)
            val gsm =
                battlefieldGsm()
                    .addGameObjects(
                        target
                            .setPower(Int32Value.newBuilder().setValue(6))
                            .setToughness(Int32Value.newBuilder().setValue(4)),
                    ).addGameObjects(auraObject(satyrIid, TestCardRegistry.ensureCardRegistered("Boon Satyr"), seat = 1))
                    .addPersistentAnnotations(attachmentAnnotation(satyrIid, targetIid))
                    .build()

            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
            try {
                val game = hydrated.bridge.getGame().shouldNotBeNull()
                val bear = cardIn(game.players[0], ForgeZoneType.Battlefield, "Grizzly Bears")
                val satyr = cardIn(game.players[0], ForgeZoneType.Battlefield, "Boon Satyr")

                assertSoftly {
                    satyr.entityAttachedTo shouldBe bear
                    satyr.isAura shouldBe true
                    satyr.isCreature shouldBe false
                    bear.netPower shouldBe 6
                    hydrated.fidelity.features
                        .filter { it.feature in setOf("attachments", "characteristics") }
                        .map { it.status }
                        .distinct() shouldBe listOf("carried")
                }
                satyr.unattachFromEntity(bear)
                assertSoftly {
                    satyr.isCreature shouldBe true
                    satyr.netPower shouldBe 4
                }
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("land types Forge spells with a hyphen or an apostrophe are kept") {
            val gsm = battlefieldGsm()
            val lands =
                mapOf("Urza's Mine" to SubType.Mine_a8d0, "Urza's Power Plant" to SubType.PowerPlant, "Urza's Tower" to SubType.Tower_a8d0)
            lands.entries.forEachIndexed { index, (name, type) ->
                gsm.addGameObjects(
                    GameObjectInfo
                        .newBuilder()
                        .setInstanceId(201 + index)
                        .setGrpId(TestCardRegistry.ensureCardRegistered(name))
                        .setType(GameObjectType.Card)
                        .setZoneId(7)
                        .setOwnerSeatId(1)
                        .setControllerSeatId(1)
                        .addCardTypes(CardType.Land_a80b)
                        .addSubtypes(SubType.Urzas)
                        .addSubtypes(type),
                )
            }

            val hydrated = SnapshotHydration.hydrateWithReport(gsm.build(), 1, TestCardRegistry.repo)
            try {
                val player =
                    hydrated.bridge
                        .getGame()
                        .shouldNotBeNull()
                        .players[0]
                assertSoftly {
                    cardIn(player, ForgeZoneType.Battlefield, "Urza's Power Plant").type.subtypes shouldBe setOf("Urza's", "Power-Plant")
                    player.hasUrzaLands() shouldBe true
                }
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("back-face Curse hydrates in its back state attached to its player") {
            val auraIid = 202
            val gsm =
                battlefieldGsm()
                    .addGameObjects(auraObject(auraIid, faceGrpId("Radiant Restraints"), seat = 1).addSubtypes(SubType.Curse))
                    .addPersistentAnnotations(attachmentAnnotation(auraIid, 2))
                    .build()

            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
            try {
                val game = hydrated.bridge.getGame().shouldNotBeNull()
                val aura = cardIn(game.players[0], ForgeZoneType.Battlefield, "Radiant Restraints")

                assertSoftly {
                    aura.isBackSide shouldBe true
                    aura.entityAttachedTo shouldBe game.players[1]
                    hydrated.fidelity.features
                        .single { it.feature == "attachments" }
                        .status shouldBe "carried"
                }
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        for (
        (faceName, state) in
        listOf(
            "Emeria, Shattered Skyclave" to CardStateName.Backside,
            "Nighteyes the Desecrator" to CardStateName.Flipped,
            "Brisela, Voice of Nightmares" to CardStateName.Meld,
        )
        ) {
            test("permanent shown as $faceName hydrates in its $state state") {
                val gsm =
                    battlefieldGsm()
                        .addGameObjects(
                            GameObjectInfo
                                .newBuilder()
                                .setInstanceId(201)
                                .setGrpId(faceGrpId(faceName))
                                .setType(GameObjectType.Card)
                                .setZoneId(7)
                                .setOwnerSeatId(1)
                                .setControllerSeatId(1),
                        ).build()

                val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
                try {
                    val game = hydrated.bridge.getGame().shouldNotBeNull()
                    cardIn(game.players[0], ForgeZoneType.Battlefield, faceName).currentStateName shouldBe state
                } finally {
                    hydrated.bridge.teardownResources()
                }
            }
        }

        test("copy shown as a back face is not built as a two-faced card in its back state") {
            val gsm =
                battlefieldGsm()
                    .addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(201)
                            .setGrpId(faceGrpId("Insectile Aberration"))
                            .setType(GameObjectType.Card)
                            .setZoneId(7)
                            .setOwnerSeatId(1)
                            .setControllerSeatId(1)
                            .setIsCopy(true),
                    ).build()

            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
            try {
                val game = hydrated.bridge.getGame().shouldNotBeNull()
                game.players[0]
                    .getZone(ForgeZoneType.Battlefield)
                    .cards
                    .single()
                    .isBackSide shouldBe false
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("token attachment source hydrates as a Forge attachment") {
            val tokenGrpId = 990_002
            val tokenIid = 201
            val targetIid = 202
            val targetGrpId = TestCardRegistry.ensureCardRegistered("Grizzly Bears")
            TestCardRegistry.repo.register(tokenGrpId, "Wicked Role")
            val gsm =
                battlefieldGsm()
                    .addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(tokenIid)
                            .setGrpId(tokenGrpId)
                            .setType(GameObjectType.Token)
                            .setZoneId(7)
                            .setOwnerSeatId(1)
                            .setControllerSeatId(1)
                            .addCardTypes(CardType.Enchantment)
                            .addSubtypes(SubType.Aura)
                            .addSubtypes(SubType.Role),
                    ).addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(targetIid)
                            .setGrpId(targetGrpId)
                            .setType(GameObjectType.Card)
                            .setZoneId(7)
                            .setOwnerSeatId(2)
                            .setControllerSeatId(2),
                    ).addPersistentAnnotations(
                        AnnotationInfo
                            .newBuilder()
                            .setId(301)
                            .addType(AnnotationType.Attachment)
                            .setAffectorId(tokenIid)
                            .addAffectedIds(targetIid),
                    ).build()

            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
            try {
                val game = hydrated.bridge.getGame().shouldNotBeNull()
                val tokenCards = game.players[0].getZone(ForgeZoneType.Battlefield).cards
                val targetCards = game.players[1].getZone(ForgeZoneType.Battlefield).cards
                val token = tokenCards.single { it.name == "Wicked Role" }
                val target = targetCards.single { it.name == "Grizzly Bears" }

                token.isToken shouldBe true
                token.isAttachment shouldBe true
                token.entityAttachedTo shouldBe target
                hydrated.fidelity.features
                    .first { it.feature == "attachments" }
                    .status shouldBe "carried"
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("stale attachment annotation does not make a retired aura unsafe") {
            val targetGrpId = TestCardRegistry.ensureCardRegistered("Grizzly Bears")
            val auraGrpId = TestCardRegistry.ensureCardRegistered("Pacifism")
            val gsm =
                battlefieldGsm()
                    .addZones(
                        ZoneInfo
                            .newBuilder()
                            .setZoneId(8)
                            .setType(ZoneType.Graveyard)
                            .setOwnerSeatId(1),
                    ).addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(201)
                            .setGrpId(targetGrpId)
                            .setType(GameObjectType.Card)
                            .setZoneId(7)
                            .setOwnerSeatId(2)
                            .setControllerSeatId(2),
                    ).addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(202)
                            .setGrpId(auraGrpId)
                            .setType(GameObjectType.Card)
                            .setZoneId(8)
                            .setOwnerSeatId(1)
                            .setControllerSeatId(1),
                    ).addPersistentAnnotations(
                        AnnotationInfo
                            .newBuilder()
                            .setId(302)
                            .addType(AnnotationType.Attachment)
                            .setAffectorId(202)
                            .addAffectedIds(201),
                    ).build()

            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
            try {
                hydrated.fidelity.features
                    .single { it.feature == "attachments" }
                    .let { feature ->
                        feature.count shouldBe 0
                        feature.status shouldBe "carried"
                    }
                hydrated.bridge
                    .getGame()
                    .shouldNotBeNull()
                    .players[0]
                    .getZone(ForgeZoneType.Graveyard)
                    .cards
                    .single { it.name == "Pacifism" }
                    .entityAttachedTo shouldBe null
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("face-down card uses public characteristics without requiring its hidden identity") {
            val battlefieldZoneId = 7
            val faceDownIid = 201
            val gsm =
                battlefieldGsm(battlefieldZoneId)
                    .addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(faceDownIid)
                            .setGrpId(3)
                            .setType(GameObjectType.Card)
                            .setZoneId(battlefieldZoneId)
                            .setOwnerSeatId(2)
                            .setControllerSeatId(2)
                            .setIsFacedown(true)
                            .addCardTypes(CardType.Creature)
                            .setPower(Int32Value.newBuilder().setValue(5))
                            .setToughness(Int32Value.newBuilder().setValue(5)),
                    ).build()

            SnapshotHydration.toPuzzleLines(gsm, 1, TestCardRegistry.repo) shouldContain
                "p1battlefield=t:Face-down creature,P:5,T:5,Cost:0,Types:Creature,Keywords:,Image:|Id:201"

            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
            try {
                hydrated.bridge
                    .getGame()
                    .shouldNotBeNull()
                    .players[1]
                    .getZone(ForgeZoneType.Battlefield)
                    .cards
                    .single()
                    .let { card ->
                        card.name shouldBe "Face-down creature"
                        card.netPower shouldBe 5
                        card.netToughness shouldBe 5
                    }
                hydrated.fidelity.features
                    .first { it.feature == "unresolved_cards" }
                    .status shouldBe "carried"
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("battlefield card keeps visible dynamic characteristics") {
            val grpId = TestCardRegistry.ensureCardRegistered("Impact Tremors")
            val swordGrpId = TestCardRegistry.ensureCardRegistered("Short Sword")
            val instanceId = 201
            val swordId = 202
            val battlefieldZoneId = 7
            val gsm =
                battlefieldGsm(battlefieldZoneId)
                    .addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(instanceId)
                            .setGrpId(grpId)
                            .setType(GameObjectType.Card)
                            .setZoneId(battlefieldZoneId)
                            .setOwnerSeatId(1)
                            .setControllerSeatId(1)
                            .addCardTypes(CardType.Creature)
                            .addCardTypes(CardType.Enchantment)
                            .addSubtypes(SubType.Beast)
                            .setPower(Int32Value.newBuilder().setValue(7))
                            .setToughness(Int32Value.newBuilder().setValue(7)),
                    ).addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(swordId)
                            .setGrpId(swordGrpId)
                            .setType(GameObjectType.Card)
                            .setZoneId(battlefieldZoneId)
                            .setOwnerSeatId(1)
                            .setControllerSeatId(1),
                    ).addPersistentAnnotations(
                        AnnotationInfo
                            .newBuilder()
                            .setId(302)
                            .addType(AnnotationType.Attachment)
                            .setAffectorId(swordId)
                            .addAffectedIds(instanceId),
                    ).build()

            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
            try {
                val card =
                    hydrated.bridge
                        .getGame()
                        .shouldNotBeNull()
                        .players[0]
                        .getZone(ForgeZoneType.Battlefield)
                        .cards
                        .single { it.name == "Impact Tremors" }
                val sword =
                    hydrated.bridge
                        .getGame()
                        .shouldNotBeNull()
                        .players[0]
                        .getZone(ForgeZoneType.Battlefield)
                        .cards
                        .single { it.name == "Short Sword" }

                card.type.isCreature shouldBe true
                card.type.isEnchantment shouldBe true
                card.type.hasSubtype("Beast") shouldBe true
                card.netPower shouldBe 7
                card.netToughness shouldBe 7
                sword.entityAttachedTo shouldBe card
                hydrated.fidelity.features
                    .first { it.feature == "characteristics" }
                    .status shouldBe "carried"
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("visible toughness is committed before marked damage settles") {
            val bearGrpId = TestCardRegistry.ensureCardRegistered("Grizzly Bears")
            val gsm =
                battlefieldGsm()
                    .addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(201)
                            .setGrpId(bearGrpId)
                            .setType(GameObjectType.Card)
                            .setZoneId(7)
                            .setOwnerSeatId(1)
                            .setControllerSeatId(1)
                            .addCardTypes(CardType.Creature)
                            .setPower(Int32Value.newBuilder().setValue(5))
                            .setToughness(Int32Value.newBuilder().setValue(5))
                            .setDamage(4),
                    ).build()

            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
            try {
                val bear =
                    hydrated.bridge
                        .getGame()
                        .shouldNotBeNull()
                        .players[0]
                        .getZone(ForgeZoneType.Battlefield)
                        .cards
                        .single { it.name == "Grizzly Bears" }
                bear.netPower shouldBe 5
                bear.netToughness shouldBe 5
                bear.damage shouldBe 4
                hydrated.fidelity.features
                    .single { it.feature == "marked_damage" }
                    .status shouldBe "carried"
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("creature cards off the battlefield keep their visible power and toughness") {
            val bearGrpId = TestCardRegistry.ensureCardRegistered("Grizzly Bears")
            val gsm =
                battlefieldGsm()
                    .addZones(
                        ZoneInfo
                            .newBuilder()
                            .setZoneId(31)
                            .setType(ZoneType.Hand)
                            .setOwnerSeatId(1),
                    ).addZones(
                        ZoneInfo
                            .newBuilder()
                            .setZoneId(33)
                            .setType(ZoneType.Graveyard)
                            .setOwnerSeatId(1),
                    ).addGameObjects(creatureObject(201, bearGrpId, 1).setZoneId(31).power(3, 3))
                    .addGameObjects(creatureObject(202, bearGrpId, 1).setZoneId(33).power(4, 4))
                    .build()

            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
            try {
                val player =
                    hydrated.bridge
                        .getGame()
                        .shouldNotBeNull()
                        .players[0]
                val inHand = player.hand.card("Grizzly Bears")
                val inGraveyard = player.graveyard.card("Grizzly Bears")
                assertSoftly {
                    (inHand.netPower to inHand.netToughness) shouldBe (3 to 3)
                    (inGraveyard.netPower to inGraveyard.netToughness) shouldBe (4 to 4)
                    hydrated.fidelity.features
                        .single { it.feature == "characteristics" }
                        .status shouldBe "carried"
                }
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("battlefield creature that the settled state moves off the battlefield fails verification") {
            // Elesh Norn gives the opponent's creatures -2/-2; the bear's shown toughness is not carried, so it dies.
            val eleshNornGrpId = TestCardRegistry.ensureCardRegistered("Elesh Norn, Grand Cenobite")
            val bearGrpId = TestCardRegistry.ensureCardRegistered("Grizzly Bears")
            val gsm =
                battlefieldGsm()
                    .addGameObjects(creatureObject(201, eleshNornGrpId, 1))
                    .addGameObjects(creatureObject(202, bearGrpId, 2).clearPower().clearToughness())
                    .build()

            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
            try {
                val battlefield =
                    hydrated.bridge
                        .getGame()
                        .shouldNotBeNull()
                        .players[1]
                        .getZone(ForgeZoneType.Battlefield)
                val characteristics = hydrated.fidelity.features.single { it.feature == "characteristics" }
                assertSoftly {
                    battlefield.cards.none { it.name == "Grizzly Bears" } shouldBe true
                    characteristics.status shouldBe "mismatch"
                    characteristics.instanceIds shouldBe listOf(202)
                }
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("attacker keeps its visible power under a static that boosts attacking creatures") {
            val battlementsGrpId = TestCardRegistry.ensureCardRegistered("Warded Battlements")
            val bearGrpId = TestCardRegistry.ensureCardRegistered("Grizzly Bears")
            val gsm =
                battlefieldGsm()
                    .setTurnInfo(
                        TurnInfo
                            .newBuilder()
                            .setPhase(Phase.Combat_a549)
                            .setStep(Step.DeclareAttack_a2cb)
                            .setTurnNumber(3)
                            .setActivePlayer(1)
                            .setDecisionPlayer(1),
                    ).addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(201)
                            .setGrpId(battlementsGrpId)
                            .setType(GameObjectType.Card)
                            .setZoneId(7)
                            .setOwnerSeatId(1)
                            .setControllerSeatId(1)
                            .addCardTypes(CardType.Artifact_a80b)
                            .addCardTypes(CardType.Creature)
                            .addSubtypes(SubType.Wall)
                            .power(0, 4),
                    ).addGameObjects(
                        creatureObject(202, bearGrpId, 1)
                            .power(5, 2)
                            .setIsTapped(true)
                            .setAttackState(AttackState.Attacking)
                            .setAttackInfo(AttackInfo.newBuilder().setTargetId(2)),
                    ).build()

            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
            try {
                val bear =
                    hydrated.bridge
                        .getGame()
                        .shouldNotBeNull()
                        .players[0]
                        .battlefield
                        .card("Grizzly Bears")
                assertSoftly {
                    hydrated.bridge
                        .getGame()
                        .shouldNotBeNull()
                        .combat
                        .shouldNotBeNull()
                        .isAttacking(bear) shouldBe true
                    (bear.netPower to bear.netToughness) shouldBe (5 to 2)
                    hydrated.fidelity.features
                        .single { it.feature == "characteristics" }
                        .status shouldBe "carried"
                }
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("a pending legend-rule choice stays answerable") {
            val legendGrpId = TestCardRegistry.ensureCardRegistered("Isamaru, Hound of Konda")
            val legend = { iid: Int ->
                creatureObject(iid, legendGrpId, 1)
                    .addSuperTypes(SuperType.Legendary)
                    .addSubtypes(SubType.Dog)
            }
            val gsm =
                battlefieldGsm()
                    .addGameObjects(legend(201))
                    .addGameObjects(legend(202))
                    .build()
            val prompt =
                wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
                    .newBuilder()
                    .setType(wotc.mtgo.gre.external.messaging.Messages.GREMessageType.SelectNreq)
                    .addSystemSeatIds(1)
                    .setSelectNReq(
                        wotc.mtgo.gre.external.messaging.Messages.SelectNReq
                            .newBuilder()
                            .setMinSel(1)
                            .setMaxSel(1)
                            .addIds(201)
                            .addIds(202),
                    ).build()

            val result = SnapshotConsult.consult(gsm, prompt, 1, TestCardRegistry.repo)

            assertSoftly {
                result.fidelity.shouldNotBeNull().delivery shouldBe "valid"
                result.proposal.intent shouldBe "select_n"
            }
        }

        test("a pending legend-rule choice stays answerable when an anthem boosts both legends") {
            // The legend the rule removes loses the anthem's boost off the battlefield.
            val legendGrpId = TestCardRegistry.ensureCardRegistered("Isamaru, Hound of Konda")
            val anthemGrpId = TestCardRegistry.ensureCardRegistered("Glorious Anthem")
            val legend = { iid: Int ->
                creatureObject(iid, legendGrpId, 1)
                    .addSuperTypes(SuperType.Legendary)
                    .addSubtypes(SubType.Dog)
                    .power(3, 3)
            }
            val gsm =
                battlefieldGsm()
                    .addGameObjects(legend(201))
                    .addGameObjects(legend(202))
                    .addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(203)
                            .setGrpId(anthemGrpId)
                            .setType(GameObjectType.Card)
                            .setZoneId(7)
                            .setOwnerSeatId(1)
                            .setControllerSeatId(1)
                            .addCardTypes(wotc.mtgo.gre.external.messaging.Messages.CardType.Enchantment),
                    ).build()

            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
            try {
                hydrated.fidelity.features
                    .single { it.feature == "characteristics" }
                    .status shouldBe "carried"
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("power and toughness carried onto a graveyard creature stays in the graveyard") {
            val bearGrpId = TestCardRegistry.ensureCardRegistered("Grizzly Bears")
            val gsm =
                battlefieldGsm()
                    .addZones(
                        ZoneInfo
                            .newBuilder()
                            .setZoneId(33)
                            .setType(ZoneType.Graveyard)
                            .setOwnerSeatId(1),
                    ).addGameObjects(creatureObject(201, bearGrpId, 1).setZoneId(33).power(4, 4))
                    .build()

            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
            try {
                val game = hydrated.bridge.getGame().shouldNotBeNull()
                val bear =
                    game.players[0]
                        .graveyard
                        .card("Grizzly Bears")
                (bear.netPower to bear.netToughness) shouldBe (4 to 4)
                val returned = game.action.moveToPlay(bear, null, null)
                (returned.netPower to returned.netToughness) shouldBe (2 to 2)
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("shared exile hydrates each card into its owner's exile") {
            val shockGrpId = TestCardRegistry.ensureCardRegistered("Shock")
            val bearGrpId = TestCardRegistry.ensureCardRegistered("Grizzly Bears")
            val gsm =
                battlefieldGsm()
                    .addZones(ZoneInfo.newBuilder().setZoneId(29).setType(ZoneType.Exile))
                    .addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(201)
                            .setGrpId(shockGrpId)
                            .setType(GameObjectType.Card)
                            .setZoneId(29)
                            .setOwnerSeatId(1)
                            .setControllerSeatId(1)
                            .addCardTypes(CardType.Instant),
                    ).addGameObjects(creatureObject(202, bearGrpId, 2).setZoneId(29))
                    .addGameObjects(creatureObject(203, 999_999_001, 2).setZoneId(29))
                    .addGameObjects(creatureObject(204, bearGrpId, 1).setZoneId(29).setIsFacedown(true))
                    .build()

            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
            try {
                val game = hydrated.bridge.getGame().shouldNotBeNull()
                assertSoftly {
                    game.players[0]
                        .getZone(ForgeZoneType.Exile)
                        .cards
                        .map { it.name } shouldBe listOf("Shock")
                    game.players[1]
                        .getZone(ForgeZoneType.Exile)
                        .cards
                        .map { it.name } shouldBe listOf("Grizzly Bears")
                    hydrated.fidelity.features
                        .single { it.feature == "unresolved_cards" }
                        .status shouldBe "carried"
                    hydrated.fidelity.features.single { it.feature == "exile_unknown_cards" }.let {
                        it.status shouldBe "approximated"
                        it.instanceIds shouldBe listOf(203, 204)
                    }
                }
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("only permanents the snapshot marks as entered this turn count as entered") {
            val goddricGrpId = TestCardRegistry.ensureCardRegistered("Goddric, Cloaked Reveler")
            val bearGrpId = TestCardRegistry.ensureCardRegistered("Grizzly Bears")
            val gsm =
                battlefieldGsm()
                    .addGameObjects(
                        creatureObject(201, goddricGrpId, 1)
                            .addSuperTypes(wotc.mtgo.gre.external.messaging.Messages.SuperType.Legendary)
                            .addSubtypes(SubType.Human)
                            .addSubtypes(SubType.Noble)
                            .power(3, 3),
                    ).addGameObjects(creatureObject(202, bearGrpId, 1))
                    .addGameObjects(creatureObject(203, bearGrpId, 1))
                    .addGameObjects(creatureObject(204, bearGrpId, 1))
                    .addZones(
                        ZoneInfo
                            .newBuilder()
                            .setZoneId(33)
                            .setType(ZoneType.Graveyard)
                            .setOwnerSeatId(1),
                    ).addGameObjects(creatureObject(205, bearGrpId, 1).setZoneId(33))
                    .addPersistentAnnotations(
                        AnnotationInfo
                            .newBuilder()
                            .setId(310)
                            .addType(AnnotationType.EnteredZoneThisTurn)
                            .setAffectorId(7)
                            .addAffectedIds(204),
                    ).addPersistentAnnotations(
                        AnnotationInfo
                            .newBuilder()
                            .setId(311)
                            .addType(AnnotationType.EnteredZoneThisTurn)
                            .setAffectorId(33)
                            .addAffectedIds(205),
                    ).build()

            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
            try {
                val battlefield =
                    hydrated.bridge
                        .getGame()
                        .shouldNotBeNull()
                        .players[0]
                        .getZone(ForgeZoneType.Battlefield)
                val goddric = battlefield.player.battlefield.card("Goddric, Cloaked Reveler")
                assertSoftly {
                    goddric.type.hasSubtype("Dragon") shouldBe false
                    goddric.hasKeyword("Flying") shouldBe false
                    battlefield.getCardsAddedThisTurn(null).map { hydrated.bridge.peekInstanceId(ForgeCardId(it.id)) } shouldBe
                        listOf(InstanceId(204))
                    goddric.turnInZone shouldBe 0
                    hydrated.fidelity.features
                        .single { it.feature == "characteristics" }
                        .status shouldBe "carried"
                }
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("a permanent keeps its arrival when a stale stack row follows its battlefield row") {
            val bearGrpId = TestCardRegistry.ensureCardRegistered("Grizzly Bears")
            val entered = { id: Int, zoneId: Int ->
                AnnotationInfo
                    .newBuilder()
                    .setId(id)
                    .addType(AnnotationType.EnteredZoneThisTurn)
                    .setAffectorId(zoneId)
                    .addAffectedIds(204)
            }
            val gsm =
                battlefieldGsm()
                    .addZones(ZoneInfo.newBuilder().setZoneId(27).setType(ZoneType.Stack))
                    .addGameObjects(creatureObject(204, bearGrpId, 1))
                    .addPersistentAnnotations(entered(310, 7))
                    .addPersistentAnnotations(entered(311, 27))
                    .build()

            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
            try {
                hydrated.bridge
                    .getGame()
                    .shouldNotBeNull()
                    .players[0]
                    .getZone(ForgeZoneType.Battlefield)
                    .getCardsAddedThisTurn(null)
                    .map { hydrated.bridge.peekInstanceId(ForgeCardId(it.id)) } shouldBe listOf(InstanceId(204))
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("creature holding lethal marked damage stays on the battlefield with its Equipment") {
            val bearGrpId = TestCardRegistry.ensureCardRegistered("Grizzly Bears")
            val swordGrpId = TestCardRegistry.ensureCardRegistered("Short Sword")
            val gsm =
                battlefieldGsm()
                    .addGameObjects(creatureObject(201, bearGrpId, 1).power(3, 3).setDamage(5))
                    .addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(202)
                            .setGrpId(swordGrpId)
                            .setType(GameObjectType.Card)
                            .setZoneId(7)
                            .setOwnerSeatId(1)
                            .setControllerSeatId(1)
                            .addCardTypes(CardType.Artifact_a80b)
                            .addSubtypes(SubType.Equipment),
                    ).addPersistentAnnotations(attachmentAnnotation(202, 201))
                    .build()

            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
            try {
                val battlefield =
                    hydrated.bridge
                        .getGame()
                        .shouldNotBeNull()
                        .players[0]
                        .battlefield
                val bear = battlefield.card("Grizzly Bears")
                val sword = battlefield.card("Short Sword")
                assertSoftly {
                    sword.entityAttachedTo shouldBe bear
                    (bear.netPower to bear.netToughness) shouldBe (3 to 3)
                    bear.damage shouldBe 2
                    hydrated.fidelity.features.associate { it.feature to it.status }.let {
                        it["marked_damage"] shouldBe "approximated"
                        it["attachments"] shouldBe "carried"
                        it["characteristics"] shouldBe "carried"
                    }
                }
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("temporary indestructible is restored before lethal marked damage") {
            val bearGrpId = TestCardRegistry.ensureCardRegistered("Grizzly Bears")
            val gsm =
                battlefieldGsm()
                    .addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(201)
                            .setGrpId(bearGrpId)
                            .setType(GameObjectType.Card)
                            .setZoneId(7)
                            .setOwnerSeatId(2)
                            .setControllerSeatId(2)
                            .addCardTypes(CardType.Creature)
                            .setPower(Int32Value.newBuilder().setValue(2))
                            .setToughness(Int32Value.newBuilder().setValue(2))
                            .setDamage(2),
                    ).addPersistentAnnotations(
                        AnnotationInfo
                            .newBuilder()
                            .setId(300)
                            .addType(AnnotationType.AddAbility_af5a)
                            .addAffectedIds(201)
                            .addDetails(
                                KeyValuePairInfo
                                    .newBuilder()
                                    .setKey("grpid")
                                    .setType(KeyValuePairValueType.Int32)
                                    .addValueInt32(104),
                            ),
                    ).build()

            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
            try {
                val bear =
                    hydrated.bridge
                        .getGame()
                        .shouldNotBeNull()
                        .players[1]
                        .getZone(ForgeZoneType.Battlefield)
                        .cards
                        .single { it.name == "Grizzly Bears" }
                bear.hasKeyword("Indestructible") shouldBe true
                bear.damage shouldBe 2
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("player attachment is restored") {
            val shadowGrpId = TestCardRegistry.ensureCardRegistered("Shadow of the Second Sun")
            val gsm =
                battlefieldGsm()
                    .addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(201)
                            .setGrpId(shadowGrpId)
                            .setType(GameObjectType.Card)
                            .setZoneId(7)
                            .setOwnerSeatId(1)
                            .setControllerSeatId(1)
                            .addCardTypes(CardType.Enchantment)
                            .addSubtypes(SubType.Aura),
                    ).addPersistentAnnotations(
                        AnnotationInfo
                            .newBuilder()
                            .setId(300)
                            .addType(AnnotationType.Attachment)
                            .setAffectorId(201)
                            .addAffectedIds(1),
                    ).build()

            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
            try {
                val game = hydrated.bridge.getGame().shouldNotBeNull()
                val shadow =
                    game.players[0]
                        .getZone(ForgeZoneType.Battlefield)
                        .cards
                        .single()
                shadow.entityAttachedTo shouldBe game.players[0]
                hydrated.fidelity.features
                    .single { it.feature == "attachments" }
                    .status shouldBe "carried"
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("planeswalker toughness-like field is not treated as creature toughness") {
            val chandraGrpId = TestCardRegistry.ensureCardRegistered("Chandra, Torch of Defiance")
            val gsm =
                battlefieldGsm()
                    .addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(201)
                            .setGrpId(chandraGrpId)
                            .setType(GameObjectType.Card)
                            .setZoneId(7)
                            .setOwnerSeatId(1)
                            .setControllerSeatId(1)
                            .addCardTypes(CardType.Planeswalker)
                            .setToughness(Int32Value.newBuilder().setValue(4)),
                    ).addPersistentAnnotations(
                        AnnotationInfo
                            .newBuilder()
                            .setId(301)
                            .addType(AnnotationType.Counter_803b)
                            .addAffectedIds(201)
                            .addDetails(
                                KeyValuePairInfo
                                    .newBuilder()
                                    .setKey("count")
                                    .setType(KeyValuePairValueType.Int32)
                                    .addValueInt32(4),
                            ).addDetails(
                                KeyValuePairInfo
                                    .newBuilder()
                                    .setKey("counter_type")
                                    .setType(KeyValuePairValueType.Int32)
                                    .addValueInt32(7),
                            ),
                    ).build()

            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
            try {
                hydrated.bridge
                    .getGame()
                    .shouldNotBeNull()
                    .players[0]
                    .getZone(ForgeZoneType.Battlefield)
                    .cards
                    .single()
                    .type.isPlaneswalker shouldBe true
                hydrated.fidelity.features
                    .single { it.feature == "characteristics" }
                    .status shouldBe "carried"
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("copied Room token is explicitly unavailable") {
            TestCardRegistry.repo.register(990_003, "Restricted Office // Lecture Hall")
            val gsm =
                battlefieldGsm()
                    .addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(201)
                            .setGrpId(990_003)
                            .setType(GameObjectType.Token)
                            .setZoneId(7)
                            .setOwnerSeatId(2)
                            .setControllerSeatId(2)
                            .setIsCopy(true)
                            .addCardTypes(CardType.Enchantment)
                            .addSubtypes(SubType.Room),
                    ).build()

            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
            try {
                hydrated.fidelity.features.single { it.feature == "unresolved_cards" }.let {
                    it.status shouldBe "missing"
                    it.instanceIds shouldBe listOf(201)
                }
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("combat state and attachments hydrate before declare blockers") {
            val attackerGrpId = TestCardRegistry.ensureCardRegistered("Raging Goblin")
            val blockerGrpId = TestCardRegistry.ensureCardRegistered("Grizzly Bears")
            val auraGrpId = 71_124
            TestCardRegistry.repo.register(auraGrpId, "Mystic Subdual")
            val reconfigureGrpId = 81_081
            TestCardRegistry.repo.register(reconfigureGrpId, "Inchblade Companion")
            val battlefieldZoneId = 7
            val attackerId = 201
            val blockerId = 101
            val auraId = 301
            val equipmentId = 302
            val gsm =
                GameStateMessage
                    .newBuilder()
                    .setTurnInfo(
                        TurnInfo
                            .newBuilder()
                            .setPhase(Phase.Combat_a549)
                            .setStep(Step.DeclareBlock_a2cb)
                            .setTurnNumber(4)
                            .setActivePlayer(2)
                            .setPriorityPlayer(1)
                            .setDecisionPlayer(1),
                    ).addPlayers(PlayerInfo.newBuilder().setSystemSeatNumber(1).setLifeTotal(3))
                    .addPlayers(PlayerInfo.newBuilder().setSystemSeatNumber(2).setLifeTotal(20))
                    .addZones(
                        ZoneInfo
                            .newBuilder()
                            .setZoneId(battlefieldZoneId)
                            .setType(ZoneType.Battlefield)
                            .addObjectInstanceIds(blockerId)
                            .addObjectInstanceIds(attackerId),
                    ).addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(blockerId)
                            .setGrpId(blockerGrpId)
                            .setType(GameObjectType.Card)
                            .setZoneId(battlefieldZoneId)
                            .setOwnerSeatId(1)
                            .setControllerSeatId(1)
                            .setBlockState(BlockState.Blocking)
                            .setBlockInfo(BlockInfo.newBuilder().addAttackerIds(attackerId)),
                    ).addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(attackerId)
                            .setGrpId(attackerGrpId)
                            .setType(GameObjectType.Card)
                            .setZoneId(battlefieldZoneId)
                            .setOwnerSeatId(2)
                            .setControllerSeatId(2)
                            .setAttackState(AttackState.Attacking),
                    ).addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(auraId)
                            .setGrpId(auraGrpId)
                            .setType(GameObjectType.Card)
                            .setZoneId(battlefieldZoneId)
                            .setOwnerSeatId(2)
                            .setControllerSeatId(2)
                            .addCardTypes(CardType.Enchantment)
                            .addSubtypes(SubType.Aura),
                    ).addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(equipmentId)
                            .setGrpId(reconfigureGrpId)
                            .setType(GameObjectType.Card)
                            .setZoneId(battlefieldZoneId)
                            .setOwnerSeatId(2)
                            .setControllerSeatId(2)
                            .addCardTypes(CardType.Artifact_a80b)
                            .addSubtypes(SubType.Equipment),
                    ).addPersistentAnnotations(
                        AnnotationInfo
                            .newBuilder()
                            .setId(302)
                            .addType(AnnotationType.Attachment)
                            .setAffectorId(auraId)
                            .addAffectedIds(blockerId),
                    ).addPersistentAnnotations(
                        AnnotationInfo
                            .newBuilder()
                            .setId(303)
                            .addType(AnnotationType.Attachment)
                            .setAffectorId(equipmentId)
                            .addAffectedIds(blockerId),
                    ).build()

            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
            try {
                val game = hydrated.bridge.getGame().shouldNotBeNull()
                val combat = game.combat.shouldNotBeNull()
                val blocker =
                    game.players[0]
                        .getZone(ForgeZoneType.Battlefield)
                        .cards
                        .single { it.name == "Grizzly Bears" }
                val attacker =
                    game.players[1]
                        .getZone(ForgeZoneType.Battlefield)
                        .cards
                        .single { it.name == "Raging Goblin" }
                val aura =
                    game.players[1]
                        .getZone(ForgeZoneType.Battlefield)
                        .cards
                        .single { it.name == "Mystic Subdual" }
                val equipment =
                    game.players[1]
                        .getZone(ForgeZoneType.Battlefield)
                        .cards
                        .single { it.name == "Inchblade Companion" }

                game.phaseHandler.phase.toString() shouldBe "COMBAT_DECLARE_BLOCKERS"
                combat.isAttacking(attacker) shouldBe true
                combat.isBlocking(blocker) shouldBe true
                combat.getAttackersBlockedBy(blocker).single() shouldBe attacker
                GameStateEvaluator().getScoreForGameState(game, game.players[0]).shouldNotBeNull()
                combat.getBandOfAttacker(attacker).isBlocked shouldBe true
                game.phaseHandler.priorityPlayer shouldBe game.players[0]
                aura.entityAttachedTo shouldBe blocker
                equipment.entityAttachedTo shouldBe blocker
                hydrated.fidelity.features
                    .single { it.feature == "attachments" }
                    .status shouldBe "carried"
            } finally {
                hydrated.bridge.teardownResources()
            }

            val unblockedGsm =
                gsm
                    .toBuilder()
                    .clearGameObjects()
                    .addAllGameObjects(
                        gsm.gameObjectsList.map {
                            it
                                .toBuilder()
                                .clearBlockInfo()
                                .clearBlockState()
                                .build()
                        },
                    ).build()
            val unblocked = SnapshotHydration.hydrateWithReport(unblockedGsm, 1, TestCardRegistry.repo)
            try {
                val game = unblocked.bridge.getGame().shouldNotBeNull()
                val combat = game.combat.shouldNotBeNull()
                combat.getBandOfAttacker(combat.getAttackers().single()).isBlocked shouldBe false
                GameStateEvaluator().getScoreForGameState(game, game.players[0]).shouldNotBeNull()
            } finally {
                unblocked.bridge.teardownResources()
            }
        }

        test("combat keeps only the active player's attackers and blocks of those attackers") {
            val creatureGrpId = TestCardRegistry.ensureCardRegistered("Grizzly Bears")
            val attackerId = 101
            val idleBlockerId = 102
            val idleId = 201
            val idleAttackerId = 202
            val gsm =
                battlefieldGsm()
                    .setTurnInfo(
                        TurnInfo
                            .newBuilder()
                            .setPhase(Phase.Combat_a549)
                            .setStep(Step.DeclareAttack_a2cb)
                            .setTurnNumber(9)
                            .setActivePlayer(1)
                            .setPriorityPlayer(2)
                            .setDecisionPlayer(2),
                    ).addGameObjects(
                        creatureObject(attackerId, creatureGrpId, 1)
                            .setAttackState(AttackState.Attacking)
                            .setAttackInfo(AttackInfo.newBuilder().setTargetId(2)),
                    ).addGameObjects(
                        creatureObject(idleBlockerId, creatureGrpId, 1)
                            .setBlockState(BlockState.Blocking)
                            .setBlockInfo(BlockInfo.newBuilder().addAttackerIds(idleId)),
                    ).addGameObjects(creatureObject(idleId, creatureGrpId, 2))
                    .addGameObjects(
                        creatureObject(idleAttackerId, creatureGrpId, 2)
                            .setAttackState(AttackState.Attacking)
                            .setAttackInfo(AttackInfo.newBuilder().setTargetId(1)),
                    ).build()

            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 2, TestCardRegistry.repo)
            try {
                val game = hydrated.bridge.getGame().shouldNotBeNull()
                val combat = game.combat.shouldNotBeNull()
                combat.attackers.map { it.controller } shouldBe listOf(game.players[0])
                combat.allBlockers.shouldBeEmpty()
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        for ((step, phase) in hydratedSteps) {
            test("the opponent's ${step.name.substringBefore('_')} step hydrates as $phase on the opponent's turn") {
                val hydrated = SnapshotHydration.hydrateWithReport(stepGsm(step).build(), 1, TestCardRegistry.repo)
                try {
                    val game = hydrated.bridge.getGame().shouldNotBeNull()
                    assertSoftly {
                        game.phaseHandler.phase.name shouldBe phase
                        game.phaseHandler.playerTurn shouldBe game.players[1]
                        game.phaseHandler.priorityPlayer shouldBe game.players[0]
                        game.phaseHandler.turn shouldBe 9
                        hydrated.fidelity.features
                            .single { it.feature == "phase" }
                            .status shouldBe "carried"
                    }
                    GameStateEvaluator().getScoreForGameState(game, game.players[0]).shouldNotBeNull()
                } finally {
                    hydrated.bridge.teardownResources()
                }
            }
        }

        test("steps after blocks keep the combat, and a later step drops a stale attack") {
            val creatureGrpId = TestCardRegistry.ensureCardRegistered("Grizzly Bears")
            val expectedAttackers =
                mapOf(
                    Step.FirstStrikeDamage_a2cb to 1,
                    Step.CombatDamage_a2cb to 1,
                    Step.EndCombat_a2cb to 1,
                    Step.End_a2cb to 0,
                )
            for ((step, attackers) in expectedAttackers) {
                val gsm =
                    stepGsm(step)
                        .addGameObjects(
                            creatureObject(201, creatureGrpId, 2)
                                .setAttackState(AttackState.Attacking)
                                .setAttackInfo(AttackInfo.newBuilder().setTargetId(1)),
                        ).addGameObjects(
                            creatureObject(101, creatureGrpId, 1)
                                .setBlockState(BlockState.Blocking)
                                .setBlockInfo(BlockInfo.newBuilder().addAttackerIds(201)),
                        ).build()
                val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
                try {
                    val game = hydrated.bridge.getGame().shouldNotBeNull()
                    assertSoftly {
                        game.combat
                            ?.attackers
                            .orEmpty()
                            .size shouldBe attackers
                        game.combat
                            ?.allBlockers
                            .orEmpty()
                            .size shouldBe attackers
                    }
                } finally {
                    hydrated.bridge.teardownResources()
                }
            }
        }

        test("beginning of combat drops a stale attack, has a combat and can be evaluated") {
            val gsm =
                stepGsm(Step.BeginCombat_a2cb)
                    .addGameObjects(
                        creatureObject(201, TestCardRegistry.ensureCardRegistered("Grizzly Bears"), 2)
                            .setAttackState(AttackState.Attacking)
                            .setAttackInfo(AttackInfo.newBuilder().setTargetId(1)),
                    ).build()
            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
            try {
                val game = hydrated.bridge.getGame().shouldNotBeNull()
                game.combat
                    .shouldNotBeNull()
                    .attackers
                    .shouldBeEmpty()
                GameStateEvaluator().getScoreForGameState(game, game.players[0]).shouldNotBeNull()
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("an attack on a permanent that left the battlefield does not threaten its controller") {
            val gsm =
                stepGsm(Step.CombatDamage_a2cb)
                    .addGameObjects(
                        creatureObject(201, TestCardRegistry.ensureCardRegistered("Grizzly Bears"), 2)
                            .setAttackState(AttackState.Attacking)
                            .setAttackInfo(AttackInfo.newBuilder().setTargetId(105)),
                    ).build()
            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
            try {
                val game = hydrated.bridge.getGame().shouldNotBeNull()
                val combat = game.combat.shouldNotBeNull()
                assertSoftly {
                    combat.attackers.size shouldBe 1
                    combat.getAttackersOf(game.players[0]).shouldBeEmpty()
                }
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("a declare-attackers step without attackers is asked as a main-phase question") {
            val gsm = stepGsm(Step.DeclareAttack_a2cb, activeSeat = 1).build()
            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
            try {
                val game = hydrated.bridge.getGame().shouldNotBeNull()
                assertSoftly {
                    game.phaseHandler.phase shouldBe PhaseType.MAIN1
                    game.phaseHandler.playerTurn shouldBe game.players[0]
                    hydrated.fidelity.features
                        .single { it.feature == "phase" }
                        .status shouldBe "approximated"
                }
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("combat without an active player in the turn info keeps the attacking seat's attackers") {
            val creatureGrpId = TestCardRegistry.ensureCardRegistered("Grizzly Bears")
            // The defender decides blocks; its own creature still shows an attack from its last turn.
            val gsm =
                battlefieldGsm()
                    .setTurnInfo(
                        TurnInfo
                            .newBuilder()
                            .setPhase(Phase.Combat_a549)
                            .setStep(Step.DeclareBlock_a2cb)
                            .setTurnNumber(9)
                            .setDecisionPlayer(2),
                    ).addGameObjects(
                        creatureObject(101, creatureGrpId, 1)
                            .setAttackState(AttackState.Attacking)
                            .setAttackInfo(AttackInfo.newBuilder().setTargetId(2)),
                    ).addGameObjects(
                        creatureObject(201, creatureGrpId, 2)
                            .setBlockState(BlockState.Blocking)
                            .setBlockInfo(BlockInfo.newBuilder().addAttackerIds(101)),
                    ).addGameObjects(
                        creatureObject(202, creatureGrpId, 2)
                            .setAttackState(AttackState.Attacking)
                            .setAttackInfo(AttackInfo.newBuilder().setTargetId(1)),
                    ).build()

            for (attackerOnly in listOf(true, false)) {
                val board =
                    if (attackerOnly) {
                        gsm
                            .toBuilder()
                            .clearGameObjects()
                            .addAllGameObjects(gsm.gameObjectsList.filter { it.instanceId != 202 })
                            .build()
                    } else {
                        gsm
                    }
                val hydrated = SnapshotHydration.hydrateWithReport(board, 2, TestCardRegistry.repo)
                try {
                    val game = hydrated.bridge.getGame().shouldNotBeNull()
                    val combat = game.combat.shouldNotBeNull()
                    combat.attackers.map { it.controller } shouldBe listOf(game.players[0])
                    combat.allBlockers.map { it.controller } shouldBe listOf(game.players[1])
                } finally {
                    hydrated.bridge.teardownResources()
                }
            }
        }

        test("life totals survive a life-loss replacement already on the battlefield") {
            val bloodletterGrpId = TestCardRegistry.ensureCardRegistered("Bloodletter of Aclazotz")
            val gsm =
                GameStateMessage
                    .newBuilder()
                    .setTurnInfo(
                        TurnInfo
                            .newBuilder()
                            .setPhase(Phase.Main1_a549)
                            .setActivePlayer(1)
                            .setTurnNumber(7),
                    ).addPlayers(PlayerInfo.newBuilder().setSystemSeatNumber(1).setLifeTotal(18))
                    .addPlayers(PlayerInfo.newBuilder().setSystemSeatNumber(2).setLifeTotal(9))
                    .addZones(ZoneInfo.newBuilder().setZoneId(7).setType(ZoneType.Battlefield))
                    .addGameObjects(creatureObject(101, bloodletterGrpId, 1))
                    .build()

            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
            try {
                val game = hydrated.bridge.getGame().shouldNotBeNull()
                game.players.map { it.life } shouldBe listOf(18, 9)
                game.isGameOver shouldBe false
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("a permanent that names a card as it enters hydrates without a named card") {
            val chariotGrpId = TestCardRegistry.ensureCardRegistered("Skyseer's Chariot")
            val gsm =
                battlefieldGsm()
                    .addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(101)
                            .setGrpId(chariotGrpId)
                            .setType(GameObjectType.Card)
                            .setZoneId(7)
                            .setOwnerSeatId(1)
                            .setControllerSeatId(1)
                            .addCardTypes(CardType.Artifact_a80b)
                            .addSubtypes(SubType.Vehicle),
                    ).build()

            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
            try {
                val game = hydrated.bridge.getGame().shouldNotBeNull()
                cardIn(game.players[0], ForgeZoneType.Battlefield, "Skyseer's Chariot").hasNamedCard() shouldBe false
                val namedCard = hydrated.fidelity.features.single { it.feature == "named_card" }
                namedCard.status shouldBe "approximated"
                namedCard.instanceIds shouldBe listOf(101)
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("a permanent's entry replacement does not apply to permanents placed after it") {
            // Containment Priest exiles a nontoken creature that enters without being cast.
            fun permanent(
                instanceId: Int,
                name: String,
                seat: Int,
            ) = GameObjectInfo
                .newBuilder()
                .setInstanceId(instanceId)
                .setGrpId(TestCardRegistry.ensureCardRegistered(name))
                .setType(GameObjectType.Card)
                .setZoneId(7)
                .setOwnerSeatId(seat)
                .setControllerSeatId(seat)
                .addCardTypes(CardType.Creature)
            val gsm =
                battlefieldGsm()
                    .addGameObjects(permanent(201, "Containment Priest", 1))
                    .addGameObjects(permanent(202, "Grizzly Bears", 1))
                    .addGameObjects(permanent(203, "Grizzly Bears", 2))
                    .build()

            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
            try {
                val game = hydrated.bridge.getGame().shouldNotBeNull()
                assertSoftly {
                    game.players[0].getCardsIn(ForgeZoneType.Battlefield).map { it.name } shouldBe
                        listOf("Containment Priest", "Grizzly Bears")
                    game.players[1].getCardsIn(ForgeZoneType.Battlefield).map { it.name } shouldBe listOf("Grizzly Bears")
                    game.players.flatMap { it.getCardsIn(ForgeZoneType.Exile) } shouldBe emptyList()
                    // The replacement applies again once placement is over.
                    cardIn(game.players[0], ForgeZoneType.Battlefield, "Containment Priest")
                        .replacementEffects
                        .single()
                        .isSuppressed shouldBe false
                }
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("a creature placed after Essence of the Wild enters as its copy") {
            // Copy replacements shape how a permanent enters; placement keeps them active.
            fun permanent(
                instanceId: Int,
                name: String,
            ) = GameObjectInfo
                .newBuilder()
                .setInstanceId(instanceId)
                .setGrpId(TestCardRegistry.ensureCardRegistered(name))
                .setType(GameObjectType.Card)
                .setZoneId(7)
                .setOwnerSeatId(1)
                .setControllerSeatId(1)
                .addCardTypes(CardType.Creature)
            val gsm =
                battlefieldGsm()
                    .addGameObjects(permanent(201, "Essence of the Wild"))
                    .addGameObjects(permanent(202, "Grizzly Bears"))
                    .build()

            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
            try {
                val game = hydrated.bridge.getGame().shouldNotBeNull()
                game.players[0].getCardsIn(ForgeZoneType.Battlefield).map { it.name } shouldBe
                    listOf("Essence of the Wild", "Essence of the Wild")
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("a token copy of a modal double-faced creature in a graveyard hydrates without it") {
            // A token that leaves the battlefield ceases to exist, so Forge's settled state drops it.
            val gsm =
                battlefieldGsm()
                    .addZones(
                        ZoneInfo
                            .newBuilder()
                            .setZoneId(8)
                            .setType(ZoneType.Graveyard)
                            .setOwnerSeatId(2),
                    ).addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(201)
                            .setGrpId(TestCardRegistry.ensureCardRegistered("Eddie Brock"))
                            .setType(GameObjectType.Token)
                            .setIsCopy(true)
                            .setZoneId(8)
                            .setOwnerSeatId(2)
                            .setControllerSeatId(2)
                            .addSuperTypes(SuperType.Legendary)
                            .addCardTypes(CardType.Creature)
                            .addSubtypes(SubType.Human)
                            .power(3, 3)
                            .setOthersideGrpId(TestCardRegistry.ensureCardRegistered("Venom, Lethal Protector")),
                    ).build()

            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
            try {
                hydrated.bridge
                    .getGame()
                    .shouldNotBeNull()
                    .players[1]
                    .getCardsIn(ForgeZoneType.Graveyard)
                    .map { it.name } shouldBe emptyList()
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("a token copy of a modal double-faced creature hydrates on the battlefield") {
            val frontGrpId = TestCardRegistry.ensureCardRegistered("Eddie Brock")
            val backGrpId = TestCardRegistry.ensureCardRegistered("Venom, Lethal Protector")
            val gsm =
                battlefieldGsm()
                    .addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(201)
                            .setGrpId(frontGrpId)
                            .setType(GameObjectType.Token)
                            .setIsCopy(true)
                            .setZoneId(7)
                            .setOwnerSeatId(2)
                            .setControllerSeatId(2)
                            .addSuperTypes(SuperType.Legendary)
                            .addCardTypes(CardType.Creature)
                            .addSubtypes(SubType.Human)
                            .power(3, 3)
                            .setOthersideGrpId(backGrpId),
                    ).addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(202)
                            .setGrpId(backGrpId)
                            .setType(GameObjectType.Mdfcback)
                            .setIsCopy(true)
                            .setZoneId(7)
                            .setOwnerSeatId(2)
                            .setControllerSeatId(2)
                            .setParentId(201)
                            .addSuperTypes(SuperType.Legendary)
                            .addCardTypes(CardType.Creature)
                            .power(5, 5)
                            .setOthersideGrpId(frontGrpId),
                    ).build()

            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
            try {
                val game = hydrated.bridge.getGame().shouldNotBeNull()
                cardIn(game.players[1], ForgeZoneType.Battlefield, "Eddie Brock").isToken shouldBe true
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("a token copy of a melded permanent hydrates as one token") {
            val gsm =
                battlefieldGsm()
                    .addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(201)
                            .setGrpId(TestCardRegistry.ensureCardRegistered("Brisela, Voice of Nightmares"))
                            .setType(GameObjectType.Token)
                            .setIsCopy(true)
                            .setZoneId(7)
                            .setOwnerSeatId(2)
                            .setControllerSeatId(2)
                            .addSuperTypes(SuperType.Legendary)
                            .addCardTypes(CardType.Creature)
                            .power(9, 10),
                    ).build()

            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
            try {
                val battlefield =
                    hydrated.bridge
                        .getGame()
                        .shouldNotBeNull()
                        .players[1]
                        .getCardsIn(ForgeZoneType.Battlefield)
                assertSoftly {
                    // A melded pair would add its partner card.
                    battlefield.size shouldBe 1
                    battlefield.single().isToken shouldBe true
                }
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("a token copy of one meld half hydrates as one token") {
            val gsm =
                battlefieldGsm()
                    .addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(201)
                            .setGrpId(TestCardRegistry.ensureCardRegistered("Bruna, the Fading Light"))
                            .setType(GameObjectType.Token)
                            .setIsCopy(true)
                            .setZoneId(7)
                            .setOwnerSeatId(2)
                            .setControllerSeatId(2)
                            .addSuperTypes(SuperType.Legendary)
                            .addCardTypes(CardType.Creature)
                            .power(5, 7),
                    ).build()

            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
            try {
                val battlefield =
                    hydrated.bridge
                        .getGame()
                        .shouldNotBeNull()
                        .players[1]
                        .getCardsIn(ForgeZoneType.Battlefield)
                assertSoftly {
                    battlefield.size shouldBe 1
                    battlefield.single().isToken shouldBe true
                }
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("a card whose name begins with a puzzle option word is built as itself") {
            // "Meld" would switch Melded Moxite to a meld state it does not have; "Renowned" would make the smith renowned.
            val names = listOf("Melded Moxite", "Renowned Weaponsmith")
            val gsm =
                battlefieldGsm()
                    .apply {
                        names.forEachIndexed { i, name ->
                            addGameObjects(
                                GameObjectInfo
                                    .newBuilder()
                                    .setInstanceId(201 + i)
                                    .setGrpId(TestCardRegistry.ensureCardRegistered(name))
                                    .setType(GameObjectType.Card)
                                    .setZoneId(7)
                                    .setOwnerSeatId(1)
                                    .setControllerSeatId(1),
                            )
                        }
                    }.build()

            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
            try {
                val game = hydrated.bridge.getGame().shouldNotBeNull()
                val moxite = cardIn(game.players[0], ForgeZoneType.Battlefield, "Melded Moxite")
                assertSoftly {
                    moxite.currentStateName shouldBe CardStateName.Original
                    moxite.isBackSide shouldBe false
                    cardIn(game.players[0], ForgeZoneType.Battlefield, "Renowned Weaponsmith").isRenowned shouldBe false
                }
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("library names that begin with a puzzle option word are written as card names") {
            optionSafeLibraryLine("p0library=Melded Moxite;Renowned Weaponsmith") shouldBe "p0library=melded Moxite;renowned Weaponsmith"
        }

        test("a token without a unique token script survives the settled state copy") {
            val illusionGrpId = 990_004
            TestCardRegistry.repo.register(illusionGrpId, "Illusion")
            val gsm =
                battlefieldGsm()
                    .addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(201)
                            .setGrpId(illusionGrpId)
                            .setType(GameObjectType.Token)
                            .setZoneId(7)
                            .setOwnerSeatId(1)
                            .setControllerSeatId(1)
                            .addCardTypes(CardType.Creature)
                            .addSubtypes(SubType.Illusion)
                            .addColor(CardColor.Blue_a3b0)
                            .setPower(Int32Value.newBuilder().setValue(1))
                            .setToughness(Int32Value.newBuilder().setValue(1))
                            .setHasSummoningSickness(true),
                    ).build()

            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
            try {
                val game = hydrated.bridge.getGame().shouldNotBeNull()
                val token = cardIn(game.players[0], ForgeZoneType.Battlefield, "Illusion Token")
                token.isToken shouldBe true
                token.isSplitCard shouldBe false
                TestCardRegistry.repo.grpIdOf(token) shouldBe illusionGrpId
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        test("committed attackers survive mana-sensitive card placement") {
            val attackerGrpId = TestCardRegistry.ensureCardRegistered("Raging Goblin")
            val manaCreatureGrpId = TestCardRegistry.ensureCardRegistered("Llanowar Elves")
            val replacementLandGrpId = TestCardRegistry.ensureCardRegistered("Temple Garden")
            val defenderGrpId = TestCardRegistry.ensureCardRegistered("Chandra, Torch of Defiance")
            val battlefieldZoneId = 7
            val attackerId = 201
            val gsm =
                GameStateMessage
                    .newBuilder()
                    .setTurnInfo(
                        TurnInfo
                            .newBuilder()
                            .setPhase(Phase.Combat_a549)
                            .setStep(Step.DeclareAttack_a2cb)
                            .setTurnNumber(4)
                            .setActivePlayer(1)
                            .setPriorityPlayer(2)
                            .setDecisionPlayer(2),
                    ).addPlayers(PlayerInfo.newBuilder().setSystemSeatNumber(1).setLifeTotal(20))
                    .addPlayers(PlayerInfo.newBuilder().setSystemSeatNumber(2).setLifeTotal(20))
                    .addZones(
                        ZoneInfo
                            .newBuilder()
                            .setZoneId(battlefieldZoneId)
                            .setType(ZoneType.Battlefield)
                            .setOwnerSeatId(1)
                            .addObjectInstanceIds(attackerId),
                    ).addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(attackerId)
                            .setGrpId(attackerGrpId)
                            .setType(GameObjectType.Card)
                            .setZoneId(battlefieldZoneId)
                            .setOwnerSeatId(1)
                            .setControllerSeatId(1)
                            .setAttackState(AttackState.Attacking)
                            .setAttackInfo(AttackInfo.newBuilder().setTargetId(204)),
                    ).addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(202)
                            .setGrpId(manaCreatureGrpId)
                            .setType(GameObjectType.Card)
                            .setZoneId(battlefieldZoneId)
                            .setOwnerSeatId(1)
                            .setControllerSeatId(1),
                    ).addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(203)
                            .setGrpId(replacementLandGrpId)
                            .setType(GameObjectType.Card)
                            .setZoneId(battlefieldZoneId)
                            .setOwnerSeatId(1)
                            .setControllerSeatId(1),
                    ).addGameObjects(
                        GameObjectInfo
                            .newBuilder()
                            .setInstanceId(204)
                            .setGrpId(defenderGrpId)
                            .setType(GameObjectType.Card)
                            .setZoneId(battlefieldZoneId)
                            .setOwnerSeatId(2)
                            .setControllerSeatId(2),
                    ).addPersistentAnnotations(
                        AnnotationInfo
                            .newBuilder()
                            .setId(301)
                            .addType(AnnotationType.Counter_803b)
                            .addAffectedIds(204)
                            .addDetails(
                                KeyValuePairInfo
                                    .newBuilder()
                                    .setKey("count")
                                    .setType(KeyValuePairValueType.Int32)
                                    .addValueInt32(4),
                            ).addDetails(
                                KeyValuePairInfo
                                    .newBuilder()
                                    .setKey("counter_type")
                                    .setType(KeyValuePairValueType.Int32)
                                    .addValueInt32(7),
                            ),
                    ).build()

            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 2, TestCardRegistry.repo)
            try {
                val game = hydrated.bridge.getGame().shouldNotBeNull()
                game.phaseHandler.phase.toString() shouldBe "COMBAT_DECLARE_ATTACKERS"
                game.phaseHandler.turn shouldBe 4
                game.phaseHandler.priorityPlayer shouldBe game.players[1]
                val combat = game.combat.shouldNotBeNull()
                val attacker = combat.getAttackers().single()
                attacker.name shouldBe "Raging Goblin"
                combat.getBandOfAttacker(attacker).isBlocked shouldBe null
                combat.getDefenderByAttacker(attacker).name shouldBe "Chandra, Torch of Defiance"
                GameStateEvaluator().getScoreForGameState(game, game.players[1]).shouldNotBeNull()
                cardIn(game.players[0], ForgeZoneType.Battlefield, "Llanowar Elves").isTapped shouldBe false
                cardIn(game.players[0], ForgeZoneType.Battlefield, "Temple Garden").isTapped shouldBe false
                val phase = hydrated.fidelity.features.single { it.feature == "phase" }
                phase.status shouldBe "carried"
                phase.detail shouldBe null
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        session(
            "hydrated game matches source on zones, flags, counters, damage, attachments, life, ids",
            puzzle =
                """
                [metadata]
                Name:Snapshot Round Trip
                Goal:Win
                Turns:5
                Difficulty:Easy

                [state]
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=17
                AILife=9

                humanhand=Lightning Bolt
                humanbattlefield=Mountain|Id:101|Tapped;Mountain|Id:102;Goblin Fireslinger|Id:103|SummonSick|Counters:P1P1=2;Pacifism|Id:104|AttachedTo:201
                humangraveyard=Shock
                aibattlefield=Grizzly Bears|Id:201|Damage:1
                humanlibrary=Mountain;Mountain;Mountain
                ailibrary=Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val sourceBridge = bridge
            val sourceGame = sourceBridge.getGame().shouldNotBeNull()
            val snap = GsmSnapshot.capture(sourceGame, sourceBridge, "roundtrip", 0)
            val wireGsm =
                StateMapper
                    .buildFromSnapshot(snap, 0, "roundtrip", sourceBridge, viewingSeatId = 1)
                    .gsm
            val goblinIid =
                wireGsm.gameObjectsList
                    .first { TestCardRegistry.repo.findNameByGrpId(it.grpId) == "Goblin Fireslinger" }
                    .instanceId
            val gsm =
                wireGsm
                    .toBuilder()
                    .clearGameObjects()
                    .addAllGameObjects(
                        wireGsm.gameObjectsList.map { obj ->
                            if (obj.instanceId != goblinIid) {
                                obj
                            } else {
                                obj
                                    .toBuilder()
                                    .setPower(Int32Value.newBuilder().setValue(obj.power.value - 1))
                                    .setToughness(Int32Value.newBuilder().setValue(obj.toughness.value - 1))
                                    .build()
                            }
                        },
                    ).build()

            val hydratedSnapshot =
                SnapshotHydration.hydrateWithReport(
                    gsm = gsm,
                    consultSeat = 1,
                    cardRepository = TestCardRegistry.repo,
                )
            val hydrated = hydratedSnapshot.bridge
            try {
                val hydratedGame = hydrated.getGame().shouldNotBeNull()

                fun names(
                    playerIndex: Int,
                    zone: ForgeZoneType,
                    game: forge.game.Game,
                ) = game.players[playerIndex]
                    .getZone(zone)
                    .cards
                    .map { it.name }
                    .sorted()

                for (playerIndex in 0..1) {
                    hydratedGame.players[playerIndex].life shouldBe sourceGame.players[playerIndex].life
                    for (zone in listOf(ForgeZoneType.Battlefield, ForgeZoneType.Graveyard)) {
                        names(playerIndex, zone, hydratedGame) shouldBe names(playerIndex, zone, sourceGame)
                    }
                }
                names(0, ForgeZoneType.Hand, hydratedGame) shouldBe names(0, ForgeZoneType.Hand, sourceGame)

                val hydratedBattlefield = hydratedGame.players[0].getZone(ForgeZoneType.Battlefield).cards
                hydratedBattlefield.count { it.name == "Mountain" && it.isTapped } shouldBe 1
                val goblin = hydratedBattlefield.first { it.name == "Goblin Fireslinger" }
                goblin.isSick shouldBe true
                goblin.getCounters(CounterEnumType.P1P1) shouldBe 2
                goblin.netPower shouldBe 2
                goblin.netToughness shouldBe 2

                val pacifism =
                    hydratedGame.players[0].battlefield.card("Pacifism")
                val bear =
                    hydratedGame.players[1].battlefield.card("Grizzly Bears")
                bear.damage shouldBe 1
                pacifism.entityAttachedTo shouldBe bear

                hydratedSnapshot.fidelity.features.first { it.feature == "marked_damage" }.let {
                    it.status shouldBe "carried"
                    it.count shouldBe 1
                }
                hydratedSnapshot.fidelity.features.first { it.feature == "attachments" }.let {
                    it.status shouldBe "carried"
                    it.count shouldBe 1
                }
                hydratedSnapshot.fidelity.features
                    .first { it.feature == "characteristics" }
                    .status shouldBe "carried"

                hydratedGame.phaseHandler.phase.toString() shouldBe sourceGame.phaseHandler.phase.toString()

                // Id space: every visible source Card in a carried zone resolves
                // through the hydrated registry to a same-name card.
                val hydratedCardsByForgeId =
                    hydratedGame.players
                        .flatMap { p ->
                            listOf(ForgeZoneType.Battlefield, ForgeZoneType.Hand, ForgeZoneType.Graveyard)
                                .flatMap { z -> p.getZone(z).cards }
                        }.associateBy { it.id }
                val zonesById = gsm.zonesList.associateBy { it.zoneId }
                val carried = setOf(ZoneType.Battlefield, ZoneType.Hand, ZoneType.Graveyard)
                val sourceVisible =
                    gsm.gameObjectsList.filter { obj ->
                        obj.type == GameObjectType.Card &&
                            zonesById[obj.zoneId]?.type in carried &&
                            TestCardRegistry.repo.findNameByGrpId(obj.grpId) != null
                    }
                sourceVisible.map { it.instanceId }.shouldContain(
                    gsm.gameObjectsList
                        .first { TestCardRegistry.repo.findNameByGrpId(it.grpId) == "Lightning Bolt" }
                        .instanceId,
                )
                for (obj in sourceVisible) {
                    val forgeId = hydrated.getForgeCardId(InstanceId(obj.instanceId)).shouldNotBeNull()
                    hydratedCardsByForgeId shouldContainKey forgeId.value
                    hydratedCardsByForgeId
                        .getValue(forgeId.value)
                        .name shouldBe TestCardRegistry.repo.findNameByGrpId(obj.grpId)
                }
            } finally {
                hydrated.teardownResources()
            }
        }

        // Boards whose shape is reached in play; the static boards live in CarriedCardStateRoundTripTest.
        // Full control keeps the board in place; auto-pass would advance or end the game first.
        for (board in roundTripBoards) {
            session("round trip preserves carried card state: ${board.name}", puzzle = board.puzzle, fullControl = true) {
                board.reach(this)
                assertRoundTripPreservesCarriedState(bridge)
            }
        }
    })

private val roundTripBoards =
    listOf(
        RoundTripBoard(
            "Reconfigure equipment and aura on one creature",
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=Mountain;Grizzly Bears|Id:101;Rabbit Battery|Id:102;Pacifism|Id:103|AttachedTo:101
            humanlibrary=Mountain;Mountain;Mountain
            ailibrary=Forest;Forest;Forest
            """,
            // Forge's puzzle importer cannot attach a Reconfigure creature, so attach it in play.
            reach = {
                activateAbility("Rabbit Battery", abilityIndex = 0).shouldBeTrue()
                selectTargets(listOf(human.battlefield.iid("Grizzly Bears")))
                // An activated ability rides Forge's stack, not its stack zone, so pass until that stack resolves.
                val game = bridge.getGame().shouldNotBeNull()
                repeat(3) { if (!game.stack.isEmpty) passPriority() }
                cardIn(game.players[0], ForgeZoneType.Battlefield, "Rabbit Battery").isAttachedToEntity.shouldBeTrue()
            },
        ),
        RoundTripBoard(
            "bestowed creature on a creature",
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanhand=Boon Satyr
            humanbattlefield=Forest;Forest;Forest;Forest;Forest;Grizzly Bears
            humanlibrary=Forest;Forest;Forest
            ailibrary=Forest;Forest;Forest
            """,
            reach = {
                val satyrIid = human.hand.iid("Boon Satyr")
                val offers = allMessages.last { it.hasActionsAvailableReq() }.actionsAvailableReq.actionsList
                submitAction(offers.single { it.instanceId == satyrIid && it.actionType == ActionType.Cast && it.alternativeGrpId != 0 })
                selectTargets(listOf(human.battlefield.iid("Grizzly Bears")))
                val game = bridge.getGame().shouldNotBeNull()
                repeat(3) { if (!game.stack.isEmpty) passPriority() }
                cardIn(game.players[0], ForgeZoneType.Battlefield, "Boon Satyr").isBestowed.shouldBeTrue()
            },
        ),
        RoundTripBoard(
            "attacker on a planeswalker beside mana-sensitive permanents",
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=Raging Goblin|Id:101;Llanowar Elves|Id:102;Temple Garden|Id:103
            aibattlefield=Chandra, Torch of Defiance|Id:201|Counters:LOYALTY=4
            humanlibrary=Forest;Forest;Forest
            ailibrary=Forest;Forest;Forest
            """,
            // The puzzle format resolves an attack target only when the defender is listed first.
            reach = {
                passUntil(maxPasses = 5) { allMessages.any { it.hasDeclareAttackersReq() } }.shouldBeTrue()
                val goblin = human.battlefield.iid("Raging Goblin")
                declareAttackers(
                    listOf(goblin),
                    mapOf(
                        goblin to planeswalkerDamageRecipient(ai.battlefield.iid("Chandra, Torch of Defiance")),
                    ),
                )
                val game = bridge.getGame().shouldNotBeNull()
                game.combat
                    .shouldNotBeNull()
                    .getDefenderByAttacker(cardIn(game.players[0], ForgeZoneType.Battlefield, "Raging Goblin"))
                    .name shouldBe "Chandra, Torch of Defiance"
            },
        ),
    )

/** The catalog grpId the snapshot shows for one face of a multi-face card. */
private fun faceGrpId(faceName: String): Int =
    TestCardRegistry.repo.findGrpIdByNameAnyFace(faceName).shouldNotBeNull().also {
        TestCardRegistry.repo.findNameByGrpId(it) shouldBe faceName
    }

private fun creatureObject(
    iid: Int,
    grpId: Int,
    seat: Int,
): GameObjectInfo.Builder =
    GameObjectInfo
        .newBuilder()
        .setInstanceId(iid)
        .setGrpId(grpId)
        .setType(GameObjectType.Card)
        .setZoneId(7)
        .setOwnerSeatId(seat)
        .setControllerSeatId(seat)
        .addCardTypes(CardType.Creature)
        .setPower(Int32Value.newBuilder().setValue(2))
        .setToughness(Int32Value.newBuilder().setValue(2))

private fun auraObject(
    iid: Int,
    grpId: Int,
    seat: Int,
): GameObjectInfo.Builder =
    GameObjectInfo
        .newBuilder()
        .setInstanceId(iid)
        .setGrpId(grpId)
        .setType(GameObjectType.Card)
        .setZoneId(7)
        .setOwnerSeatId(seat)
        .setControllerSeatId(seat)
        .addCardTypes(CardType.Enchantment)
        .addSubtypes(SubType.Aura)

private fun attachmentAnnotation(
    sourceIid: Int,
    targetId: Int,
): AnnotationInfo.Builder =
    AnnotationInfo
        .newBuilder()
        .setId(300)
        .addType(AnnotationType.Attachment)
        .setAffectorId(sourceIid)
        .addAffectedIds(targetId)

private fun battlefieldGsm(zoneId: Int = 7): GameStateMessage.Builder =
    GameStateMessage
        .newBuilder()
        .setTurnInfo(TurnInfo.newBuilder().setActivePlayer(1).setTurnNumber(3))
        .addPlayers(PlayerInfo.newBuilder().setSystemSeatNumber(1).setLifeTotal(20))
        .addPlayers(PlayerInfo.newBuilder().setSystemSeatNumber(2).setLifeTotal(20))
        .addZones(ZoneInfo.newBuilder().setZoneId(zoneId).setType(ZoneType.Battlefield))

private fun GameObjectInfo.Builder.power(
    power: Int,
    toughness: Int,
): GameObjectInfo.Builder =
    setPower(Int32Value.newBuilder().setValue(power))
        .setToughness(Int32Value.newBuilder().setValue(toughness))

private val hydratedSteps =
    mapOf(
        Step.Upkeep_a2cb to "UPKEEP",
        Step.Draw_a2cb to "DRAW",
        Step.BeginCombat_a2cb to "COMBAT_BEGIN",
        Step.FirstStrikeDamage_a2cb to "COMBAT_FIRST_STRIKE_DAMAGE",
        Step.CombatDamage_a2cb to "COMBAT_DAMAGE",
        Step.EndCombat_a2cb to "COMBAT_END",
        Step.End_a2cb to "END_OF_TURN",
        Step.Cleanup_a2cb to "CLEANUP",
    )

/** An empty board in [step] of the active seat's turn, with priority for seat 1. */
private fun stepGsm(
    step: Step,
    activeSeat: Int = 2,
): GameStateMessage.Builder =
    battlefieldGsm()
        .setTurnInfo(
            TurnInfo
                .newBuilder()
                .setPhase(
                    when {
                        step in setOf(Step.Upkeep_a2cb, Step.Draw_a2cb) -> Phase.Beginning_a549
                        step in setOf(Step.End_a2cb, Step.Cleanup_a2cb) -> Phase.Ending_a549
                        else -> Phase.Combat_a549
                    },
                ).setStep(step)
                .setTurnNumber(9)
                .setActivePlayer(activeSeat)
                .setPriorityPlayer(1)
                .setDecisionPlayer(1),
        )
