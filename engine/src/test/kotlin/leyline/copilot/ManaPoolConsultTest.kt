package leyline.copilot

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import leyline.bridge.types.SeatId
import leyline.game.snapshot.GsmSnapshot
import leyline.testkit.SessionTest
import leyline.testkit.TestCardRegistry

class ManaPoolConsultTest :
    SessionTest({
        fun board(
            hand: String,
            battlefield: String,
        ) = """
            ActivePlayer=Human
            ActivePhase=Main2
            HumanLife=20
            AILife=20
            humanhand=$hand
            humanbattlefield=$battlefield
            humanlibrary=Mountain;Mountain;Mountain;Mountain;Mountain
            aibattlefield=Grizzly Bears
            ailibrary=Mountain;Mountain;Mountain;Mountain;Mountain
            """.trimIndent()

        session("floating mana casts a spell", puzzle = board("Hill Giant", "Mountain;Mountain;Mountain;Mountain"), fullControl = true) {
            repeat(4) { activateMana("Mountain") }
            val offer = allMessages.last { it.hasActionsAvailableReq() }
            val gsm =
                StateMapper
                    .buildFromSnapshot(GsmSnapshot.capture(game(), bridge, "consult", 0), 0, "consult", bridge, viewingSeatId = 1)
                    .gsm
            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
            try {
                val feature = hydrated.fidelity.features.single { it.feature == "mana_pool" }
                assertSoftly {
                    hydrated.bridge
                        .getPlayer(SeatId(1))
                        .shouldNotBeNull()
                        .manaPool
                        .totalMana() shouldBe 4
                    feature.status shouldBe "carried"
                    feature.count shouldBe 4
                }
            } finally {
                hydrated.bridge.teardownResources()
            }
            val live = consult("live", offer)
            val snapshot = consult("snapshot", offer)
            assertSoftly {
                live.intent shouldBe "cast"
                snapshot.intent shouldBe "cast"
                snapshot.card shouldBe live.card
            }
        }

        session(
            "a sacrifice is chosen with mana floating",
            puzzle = board("Village Rites", "Swamp;Swamp;Ornithopter;Hill Giant"),
            fullControl = true,
        ) {
            repeat(2) { activateMana("Swamp") }
            castSpellByName("Village Rites") shouldBe true
            val payment = allMessages.last { it.hasPayCostsReq() }
            val live = consult("live", payment)
            val snapshot = consult("snapshot", payment)
            assertSoftly {
                live.responseIds shouldBe listOf(human.battlefield.iid("Ornithopter"))
                snapshot.responseIds shouldBe live.responseIds
            }
        }
    })
