package leyline.copilot

import forge.ai.ComputerUtilMana
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.SeatId
import leyline.game.snapshot.GsmSnapshot
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.TestCardRegistry
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage

class CommanderConsultTest :
    SessionTest({
        fun board(
            commander: String,
            battlefield: String,
        ) = """
            ActivePlayer=Human
            ActivePhase=Main2
            HumanLife=25
            AILife=25
            humancommand=$commander
            humanbattlefield=$battlefield
            humanlibrary=Plains;Plains;Plains;Plains;Plains
            aicommand=Isamaru, Hound of Konda|IsCommander|CommanderCast:2
            aibattlefield=Mountain;Mountain
            ailibrary=Mountain;Mountain;Mountain;Mountain;Mountain
            """.trimIndent()

        fun MatchFlowHarness.state(): GameStateMessage =
            StateMapper
                .buildFromSnapshot(GsmSnapshot.capture(game(), bridge, "consult", 0), 0, "consult", bridge, viewingSeatId = 1)
                .gsm

        for ((casts, lands, intent) in listOf(
            Triple(0, 2, "cast"),
            Triple(1, 4, "cast"),
            Triple(1, 3, "pass"),
        )) {
            session(
                "after $casts casts a two-mana commander with $lands lands is a $intent",
                puzzle = board("Arabella, Abandoned Doll|IsCommander|CommanderCast:$casts", lands(lands)),
                fullControl = true,
            ) {
                val offer = allMessages.last { it.hasActionsAvailableReq() }
                val live = consult("live", offer)
                val snapshot = consult("snapshot", offer)
                assertSoftly {
                    live.intent shouldBe intent
                    snapshot.intent shouldBe live.intent
                    snapshot.card shouldBe live.card
                }
            }
        }

        session(
            "both players' commanders and their earlier casts are rebuilt",
            puzzle = board("Arabella, Abandoned Doll|IsCommander|CommanderCast:1", lands(3)),
            fullControl = true,
        ) {
            val hydrated = SnapshotHydration.hydrateWithReport(state(), 1, TestCardRegistry.repo)
            try {
                val rebuilt =
                    listOf(1, 2).map { seat ->
                        val player = hydrated.bridge.getPlayer(SeatId(seat)).shouldNotBeNull()
                        val commander = player.commanders.single()
                        Triple(commander.name, commander.zone.zoneType, player.getCommanderCast(commander))
                    }
                assertSoftly {
                    rebuilt shouldBe
                        listOf(
                            Triple("Arabella, Abandoned Doll", ZoneType.Command, 1),
                            Triple("Isamaru, Hound of Konda", ZoneType.Command, 2),
                        )
                    val feature = hydrated.fidelity.features.single { it.feature == "commanders" }
                    feature.status shouldBe "carried"
                    feature.count shouldBe 2
                    feature.instanceIds.shouldBeEmpty()
                }
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        for ((lands, payable) in listOf(3 to false, 4 to true)) {
            session(
                "a rebuilt commander cast once before is ${if (payable) "" else "not "}payable with $lands lands",
                puzzle = board("Arabella, Abandoned Doll|IsCommander|CommanderCast:1", lands(lands)),
                fullControl = true,
            ) {
                val hydrated = SnapshotHydration.hydrateWithReport(state(), 1, TestCardRegistry.repo)
                try {
                    val player = hydrated.bridge.getPlayer(SeatId(1)).shouldNotBeNull()
                    val cast =
                        player.commanders
                            .single()
                            .firstSpellAbility
                            .also { it.activatingPlayer = player }
                    ComputerUtilMana.canPayManaCost(cast, player, 0, false) shouldBe payable
                } finally {
                    hydrated.bridge.teardownResources()
                }
            }
        }

        session(
            "a face-down commander does not stop the consult",
            puzzle =
                board("", "${lands(3)};Arcane Signet;Akroma, Angel of Fury|IsCommander|FaceDown")
                    .replace("humancommand=", "humanhand=Hill Giant"),
            fullControl = true,
        ) {
            val hydrated = SnapshotHydration.hydrateWithReport(state(), 1, TestCardRegistry.repo)
            try {
                hydrated.fidelity.features
                    .single { it.feature == "commanders" }
                    .status shouldBe "approximated"
            } finally {
                hydrated.bridge.teardownResources()
            }
            consult("snapshot", allMessages.last { it.hasActionsAvailableReq() }).intent shouldBe "cast"
        }

        session(
            "a commander under another player's control is not that player's commander",
            puzzle =
                board("", "${lands(3)};Arabella, Abandoned Doll|IsCommander")
                    .replace("humancommand=\n", ""),
            fullControl = true,
        ) {
            val commander =
                bridge
                    .getPlayer(SeatId(1))
                    .shouldNotBeNull()
                    .commanders
                    .single()
            val id = bridge.peekInstanceId(ForgeCardId(commander.id)).shouldNotBeNull().value
            val stolen =
                state().toBuilder().also { state ->
                    state.gameObjectsBuilderList.single { it.instanceId == id }.controllerSeatId = 2
                }
            val hydrated = SnapshotHydration.hydrateWithReport(stolen.build(), 1, TestCardRegistry.repo)
            try {
                val feature = hydrated.fidelity.features.single { it.feature == "commanders" }
                assertSoftly {
                    hydrated.bridge
                        .getPlayer(SeatId(2))
                        .shouldNotBeNull()
                        .commanders
                        .map { it.name } shouldBe listOf("Isamaru, Hound of Konda")
                    feature.status shouldBe "approximated"
                    feature.instanceIds shouldBe listOf(id)
                }
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        session(
            "a commander on the battlefield is still a commander",
            puzzle =
                board("", "${lands(3)};Arabella, Abandoned Doll|IsCommander")
                    .replace("humancommand=\n", ""),
            fullControl = true,
        ) {
            val hydrated = SnapshotHydration.hydrateWithReport(state(), 1, TestCardRegistry.repo)
            try {
                val commander =
                    hydrated.bridge
                        .getPlayer(SeatId(1))
                        .shouldNotBeNull()
                        .commanders
                        .single()
                commander.zone.zoneType shouldBe ZoneType.Battlefield
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        session(
            "a commander without a known card is reported as missing",
            puzzle = board("Arabella, Abandoned Doll|IsCommander", lands(3)),
            fullControl = true,
        ) {
            val full = state()
            val commander =
                bridge
                    .getPlayer(SeatId(1))
                    .shouldNotBeNull()
                    .commanders
                    .single()
            val id = bridge.peekInstanceId(ForgeCardId(commander.id)).shouldNotBeNull().value
            val unknown =
                full.toBuilder().also { state ->
                    state.gameObjectsBuilderList.single { it.instanceId == id }.grpId = 999_999_999
                }
            val hydrated = SnapshotHydration.hydrateWithReport(unknown.build(), 1, TestCardRegistry.repo)
            try {
                val feature = hydrated.fidelity.features.single { it.feature == "commanders" }
                assertSoftly {
                    feature.status shouldBe "missing"
                    feature.instanceIds shouldBe listOf(id)
                }
            } finally {
                hydrated.bridge.teardownResources()
            }
        }
    })

private fun lands(count: Int) = (List(count - 1) { "Plains" } + "Mountain").joinToString(";")
