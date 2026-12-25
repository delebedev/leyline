package leyline.copilot

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import leyline.bridge.types.AbilityDefinitionRef
import leyline.bridge.types.EffectId
import leyline.bridge.types.GrpId
import leyline.bridge.types.InstanceId
import leyline.bridge.types.SeatId
import leyline.game.annotations.AnnotationBuilder
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import wotc.mtgo.gre.external.messaging.Messages.GameObjectInfo
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.ZoneType as ProtoZoneType

/** Abilities Urza's Saga gives itself are there on a rebuilt board, as they are in the running game. */
class GainedAbilityConsultTest :
    SessionTest({
        val puzzle =
            """
            [metadata]
            Name:Gained ability consult
            Goal:Survive
            Turns:8
            Difficulty:Tutorial
            Description:Use an ability the Saga has gained.
            [state]
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanhand=Urza's Saga;Raging Goblin
            humanbattlefield=Expedition Map;Mountain;Raging Goblin|Id:9;Presence of Gond|AttachedTo:9
            humanlibrary=Forest;Forest;Forest;Forest
            ailibrary=Forest;Forest;Forest
            """.trimIndent()

        val manaAbility = "{T}: Add {C}."
        val constructAbility = "{2}, {T}: Create a 0/0 colorless Construct"

        fun <T> MatchFlowHarness.rebuilt(
            gsm: GameStateMessage,
            read: (HydratedSnapshot) -> T,
        ): T {
            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, bridge.cardRepository)
            return try {
                read(hydrated)
            } finally {
                hydrated.bridge.teardownResources()
            }
        }

        fun activated(hydrated: HydratedSnapshot): List<String> =
            checkNotNull(hydrated.bridge.getPlayer(SeatId(1)))
                .getZone(ZoneType.Battlefield)
                .cards
                .single { it.name == "Urza's Saga" }
                .spellAbilities
                .filter { it.isActivatedAbility }
                .map { it.toString().take(constructAbility.length) }

        session("A rebuilt Urza's Saga has the abilities its chapters gave it", puzzle = puzzle) {
            playLand("Urza's Saga")
            passUntil(maxPasses = 6) { game().stack.isEmpty }.shouldBeTrue()
            val afterFirst = rebuilt(state(), ::activated)
            passUntil(maxPasses = 40) { game().phaseHandler.turn == 3 && game().stack.isEmpty }.shouldBeTrue()
            val afterSecond = rebuilt(state(), ::activated)

            // A chapter still on the stack has its lore counter, but has given nothing yet.
            val saga = human.getZone(ZoneType.Battlefield).cards.single { it.name == "Urza's Saga" }
            val chapter = saga.triggers.single { it.isChapter && it.chapter == 2 }
            val waiting = state().toBuilder()
            waiting.addGameObjects(
                GameObjectInfo
                    .newBuilder()
                    .setInstanceId(9001)
                    .setType(GameObjectType.Ability)
                    .setGrpId(
                        checkNotNull(bridge.resolveAbilityIdentity(saga, AbilityDefinitionRef.Trigger(chapter.definitionId))).abilityGrpId,
                    ).setParentId(bridge.instanceId(saga))
                    .setZoneId(waiting.zonesList.single { it.type == ProtoZoneType.Stack }.zoneId)
                    .setOwnerSeatId(1)
                    .setControllerSeatId(1),
            )
            waiting.zonesBuilderList.single { it.type == ProtoZoneType.Stack }.addObjectInstanceIds(9001)
            val beforeSecond = rebuilt(waiting.build(), ::activated)

            assertSoftly {
                afterFirst shouldBe listOf(manaAbility)
                beforeSecond shouldBe listOf(manaAbility)
                afterSecond shouldBe listOf(manaAbility, constructAbility)
            }
        }

        session("A gained ability that is not rebuilt is reported", puzzle = puzzle) {
            val goblin = human.battlefield.iid("Raging Goblin")
            val tapForElf = bridge.materializeGrantedAbilityEntries().single().abilityGrpId
            val unknown = 999_999

            fun lost(vararg abilityIds: Int): List<Int> {
                val board = state().toBuilder()
                for (id in abilityIds) {
                    board.addPersistentAnnotations(AnnotationBuilder.addAbility(InstanceId(goblin), GrpId(id), EffectId(7001), 60, goblin))
                }
                return rebuilt(board.build()) { hydrated ->
                    hydrated.fidelity.features
                        .filter { it.feature == "gained_abilities" && it.status == "approximated" }
                        .flatMap { it.instanceIds }
                }
            }

            lost(tapForElf) shouldBe emptyList()
            lost(tapForElf, unknown) shouldBe listOf(goblin)
        }
    })
