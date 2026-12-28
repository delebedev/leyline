package leyline.behavior.annotations.copiedobject

import forge.card.CardStateName
import forge.game.card.Card
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import leyline.copilot.SnapshotHydration
import leyline.copilot.state
import leyline.game.codes.DetailKeys
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.allPersistentAnnotations
import leyline.testkit.detailInt
import leyline.testkit.gameStateMessages
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage

class CopyProjectionConsumersTest :
    SessionTest({
        session(
            "a serialized consult rebuilds the copied Llanowar Elves and its mana ability",
            fullControl = true,
            puzzle =
                """
                [state]
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Mirage Mirror;Llanowar Elves;Forest;Forest
                humanlibrary=Forest;Forest;Forest;Forest;Forest
                ailibrary=Mountain;Mountain;Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val mirror = human.battlefield.card("Mirage Mirror")
            val iid = human.battlefield.iid(mirror)
            val elves = human.battlefield.iid("Llanowar Elves")
            activateAbility("Mirage Mirror").shouldBeTrue()
            selectTargets(listOf(elves))
            check(passUntil { mirror.isCloned }) { "Mirage Mirror did not copy Llanowar Elves" }
            assertSoftly {
                mirror.name shouldBe "Llanowar Elves"
                mirror.manaAbilities.size shouldBe 1
            }
            val gsm = state()
            val effective = accumulator.objects.getValue(elves).grpId
            val legacy =
                gsm
                    .toBuilder()
                    .clearPersistentAnnotations()
                    .addAllPersistentAnnotations(gsm.persistentAnnotationsList.filterNot { AnnotationType.CopiedObject in it.typeList })
                    .clearGameObjects()
                    .addAllGameObjects(
                        gsm.gameObjectsList.map { obj ->
                            if (obj.instanceId == iid) {
                                obj
                                    .toBuilder()
                                    .setGrpId(effective)
                                    .clearOverlayGrpId()
                                    .build()
                            } else {
                                obj
                            }
                        },
                    ).build()
            for (snapshot in listOf(gsm, legacy)) {
                withHydratedPermanent(snapshot, iid) { rebuilt ->
                    assertSoftly {
                        rebuilt.name shouldBe "Llanowar Elves"
                        rebuilt.manaAbilities.size shouldBe 1
                    }
                }
            }
        }

        session(
            "a copied Room keeps its parent definition as a locked door opens",
            fullControl = true,
            puzzle =
                """
                [state]
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Mirage Mirror;Unholy Annex|UnlockedRoom:LeftSplit;Swamp;Swamp;Swamp;Swamp;Swamp
                humanlibrary=Swamp;Swamp;Swamp;Swamp;Swamp
                ailibrary=Mountain;Mountain;Mountain;Mountain;Mountain
                """.trimIndent(),
        ) {
            val mirror = human.battlefield.card("Mirage Mirror")
            val iid = human.battlefield.iid(mirror)
            val original = accumulator.objects.getValue(iid).grpId
            val room = human.battlefield.iid("Unholy Annex")
            val roomGrpId = accumulator.objects.getValue(room).grpId
            activateAbility("Mirage Mirror").shouldBeTrue()
            selectTargets(listOf(room))
            check(passUntil { mirror.isCloned }) { "Mirage Mirror did not copy the Room" }
            val obj = accumulator.objects.getValue(iid)
            val layer =
                allMessages.allPersistentAnnotations().firstOrNull {
                    AnnotationType.CopiedObject in it.typeList && it.affectedIdsList == listOf(iid)
                } ?: error("No CopiedObject for the copied Room with both doors locked")
            assertSoftly {
                mirror.isRoom shouldBe true
                mirror.currentStateName shouldBe CardStateName.EmptyRoom
                mirror.unlockedRooms.size shouldBe 0
                obj.grpId shouldBe original
                obj.overlayGrpId shouldBe roomGrpId
                layer.detailInt(DetailKeys.COPY_FROM_GRPID) shouldBe roomGrpId
            }
            withHydratedPermanent(state(), iid) { rebuilt ->
                assertSoftly {
                    rebuilt.isRoom shouldBe true
                    rebuilt.unlockedRooms.size shouldBe 0
                }
            }

            val unlock =
                allMessages
                    .last { it.hasActionsAvailableReq() }
                    .actionsAvailableReq.actionsList
                    .single { it.instanceId == iid && it.actionType == ActionType.CastLeftRoom }
            submitAction(unlock)
            val opened = accumulator.objects.getValue(iid)
            assertSoftly {
                mirror.unlockedRooms.toSet() shouldBe setOf(CardStateName.LeftSplit)
                opened.grpId shouldBe original
                opened.overlayGrpId shouldBe roomGrpId
                allMessages.gameStateMessages().flatMap { it.diffDeletedPersistentAnnotationIdsList } shouldNotContain layer.id
            }
            withHydratedPermanent(state(), iid) { rebuilt ->
                assertSoftly {
                    rebuilt.name shouldBe "Unholy Annex"
                    rebuilt.unlockedRooms.toSet() shouldBe setOf(CardStateName.LeftSplit)
                }
            }
        }
    })

private fun MatchFlowHarness.withHydratedPermanent(
    gsm: GameStateMessage,
    iid: Int,
    assertPermanent: (Card) -> Unit,
) {
    val hydrated = SnapshotHydration.hydrate(GameStateMessage.parseFrom(gsm.toByteArray()), 1, bridge.cardRepository)
    try {
        val game = checkNotNull(hydrated.getGame())
        val rebuilt =
            game.players[0]
                .getZone(ZoneType.Battlefield)
                .cards
                .single { hydrated.instanceId(it) == iid }
        assertPermanent(rebuilt)
    } finally {
        hydrated.teardownResources()
    }
}
