package leyline.copilot

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import leyline.bridge.types.SeatId
import leyline.game.codes.DetailKeys
import leyline.game.snapshot.GsmSnapshot
import leyline.testkit.SessionTest
import leyline.testkit.TestCardRegistry
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.KeyValuePairInfo
import wotc.mtgo.gre.external.messaging.Messages.ManaColor
import wotc.mtgo.gre.external.messaging.Messages.ManaInfo
import wotc.mtgo.gre.external.messaging.Messages.ManaSpecType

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

        session(
            "lasting mana stays lasting and mana with another property is approximated",
            puzzle = board("Hill Giant", "Mountain;Snow-Covered Mountain;Ancient Ziggurat"),
            fullControl = true,
        ) {
            fun entry(
                source: String,
                spec: ManaSpecType? = null,
            ) = ManaInfo
                .newBuilder()
                .setManaId(1)
                .setColor(ManaColor.Red_afc9)
                .setSrcInstanceId(human.battlefield.iid(source))
                .setCount(1)
                .also { mana -> spec?.let { mana.addSpecs(ManaInfo.Spec.newBuilder().setType(it)) } }
                .build()

            fun details(key: String) =
                AnnotationInfo
                    .newBuilder()
                    .addType(AnnotationType.ManaDetails)
                    .addAffectedIds(1)
                    .addDetails(KeyValuePairInfo.newBuilder().setKey(key).addValueInt32(1))
                    .build()

            val state =
                StateMapper
                    .buildFromSnapshot(GsmSnapshot.capture(game(), bridge, "consult", 0), 0, "consult", bridge, viewingSeatId = 1)
                    .gsm

            fun rebuilt(
                mana: ManaInfo,
                row: AnnotationInfo? = null,
            ): Pair<String, Boolean> {
                val gsm = state.toBuilder()
                gsm.playersBuilderList.single { it.systemSeatNumber == 1 }.addManaPool(mana)
                row?.let { gsm.addPersistentAnnotations(it) }
                val hydrated = SnapshotHydration.hydrateWithReport(gsm.build(), 1, TestCardRegistry.repo)
                try {
                    val pool =
                        hydrated.bridge
                            .getPlayer(SeatId(1))
                            .shouldNotBeNull()
                            .manaPool
                    return hydrated.fidelity.features
                        .single { it.feature == "mana_pool" }
                        .status to pool.single().isPersistentMana
                } finally {
                    hydrated.bridge.teardownResources()
                }
            }
            assertSoftly {
                rebuilt(entry("Mountain")) shouldBe ("carried" to false)
                rebuilt(entry("Mountain", ManaSpecType.DoesNotEmpty)) shouldBe ("carried" to true)
                rebuilt(entry("Mountain"), details(DetailKeys.MANA_SPEC_TYPE_DOES_NOT_EMPTY)) shouldBe ("carried" to true)
                rebuilt(entry("Mountain", ManaSpecType.FromCreature)) shouldBe ("approximated" to false)
                rebuilt(entry("Snow-Covered Mountain")) shouldBe ("approximated" to false)
                rebuilt(entry("Ancient Ziggurat")) shouldBe ("approximated" to false)
                rebuilt(entry("Mountain"), details("another rider")) shouldBe ("approximated" to false)
            }
        }
    })
