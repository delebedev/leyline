package leyline.board.annotations

import forge.game.ability.AbilityKey
import forge.game.event.GameEventCardAttachment
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import leyline.bridge.types.SeatId
import leyline.copilot.SnapshotConsult
import leyline.copilot.SnapshotHydration
import leyline.testkit.BoardTest
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.ActionsAvailableReq
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage

/**
 * Attachment annotation pipeline: verifies that aura/equipment attachment
 * events produce the correct transient (AttachmentCreated) and persistent
 * (Attachment) annotations in the GSM.
 */
class AttachmentAnnotationTest :
    BoardTest({

        for ((name, seat) in listOf("Curse of Hospitality" to SeatId(1), "Curse of Exhaustion" to SeatId(2))) {
            test("$name attaches to seat ${seat.value} on both annotation rails") {
                val board =
                    startWithBoard { _, human, _ ->
                        addCard("Grizzly Bears", human)
                        addCard(name, human)
                    }
                val curse = board.human.battlefield.card(name)
                val target = checkNotNull(board.bridge.getPlayer(seat))
                val iid = board.instanceId(curse.id)
                val gsm = board.snapshotDiff { curse.attachToEntity(target, null) }
                curse.entityAttachedTo shouldBe target
                val attached = gsm.persistentAnnotationsList.single { AnnotationType.Attachment in it.typeList && it.affectorId == iid }
                val cleared = board.snapshotDiff { curse.unattachFromEntity(target) }
                assertSoftly {
                    gsm.annotationsList
                        .single { AnnotationType.AttachmentCreated in it.typeList && it.affectorId == iid }
                        .affectedIdsList shouldBe listOf(seat.value)
                    attached.affectedIdsList shouldBe listOf(seat.value)
                    cleared.diffDeletedPersistentAnnotationIdsList shouldContain attached.id
                }
            }
        }

        test("a Curse already attached at game start stays on the same player in a consult") {
            val board =
                startPuzzleAtMain1(
                    """
                    [metadata]
                    Name:A Curse already attached
                    Goal:Survive
                    Turns:2
                    [state]
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanbattlefield=Curse of Exhaustion|EnchantingPlayer:AI
                    humanlibrary=Plains
                    ailibrary=Plains
                    """.trimIndent(),
                )
            val iid = board.human.battlefield.iid("Curse of Exhaustion")
            board.human.battlefield
                .card("Curse of Exhaustion")
                .entityAttachedTo shouldBe board.ai
            val gsm =
                board
                    .bundleBuilder()
                    .prepareFullState(board.game, board.counter.nextGsId())
                    .result.gsm
            val attachment =
                gsm.persistentAnnotationsList.singleOrNull { AnnotationType.Attachment in it.typeList && it.affectorId == iid }
            attachment?.affectedIdsList shouldBe listOf(2)

            val repo = board.bridge.cardRepository
            val rebuilt = SnapshotHydration.hydrateWithReport(gsm, 1, repo)
            try {
                val source = checkNotNull(rebuilt.bridge.getPlayer(SeatId(1))).battlefield.card("Curse of Exhaustion")
                source.entityAttachedTo shouldBe checkNotNull(rebuilt.bridge.getPlayer(SeatId(2)))
            } finally {
                rebuilt.bridge.teardownResources()
            }

            val passOnly =
                GREToClientMessage
                    .newBuilder()
                    .setType(GREMessageType.ActionsAvailableReq_695e)
                    .setGameStateId(gsm.gameStateId)
                    .setMsgId(1)
                    .setActionsAvailableReq(
                        ActionsAvailableReq.newBuilder().addActions(Action.newBuilder().setActionType(ActionType.Pass)),
                    ).build()
            val consult = SnapshotConsult.consult(gsm, passOnly, 1, repo)
            assertSoftly {
                consult.fidelity.delivery shouldBe "valid"
                consult.proposal.intent shouldBe "pass"
            }
        }

        test("attachment produces transient and persistent annotations") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Grizzly Bears", human, ZoneType.Battlefield)
                    addCard("Pacifism", human, ZoneType.Hand)
                }
            val game = board.game
            val human = board.human
            val creature = human.getZone(ZoneType.Battlefield).cards.first { it.isCreature }
            val auraCard = human.getZone(ZoneType.Hand).cards.first()

            game.action.moveToPlay(auraCard, null, AbilityKey.newMap())
            val gsm =
                board.snapshotDiff {
                    game.fireEvent(GameEventCardAttachment(auraCard, null, creature))
                }

            // The manually fired attachment event doesn't move the aura through a real
            // attach, so resolve its iid by card id rather than by battlefield lookup.
            val auraIid = board.instanceId(auraCard.id)
            val creatureIid = human.battlefield.iid("Grizzly Bears")

            val attachCreated =
                gsm.annotationsList.firstOrNull {
                    AnnotationType.AttachmentCreated in it.typeList
                }
            assertSoftly {
                attachCreated.shouldNotBeNull()
                attachCreated.affectedIdsList shouldBe listOf(creatureIid)
                attachCreated.affectorId shouldBe auraIid
            }

            val attachPersistent =
                gsm.persistentAnnotationsList.firstOrNull {
                    AnnotationType.Attachment in it.typeList
                }
            assertSoftly {
                attachPersistent.shouldNotBeNull()
                attachPersistent.affectedIdsList shouldBe listOf(creatureIid)
                attachPersistent.affectorId shouldBe auraIid
                attachPersistent.id shouldBeGreaterThan 0
            }
        }

        test("detach does not produce AttachmentCreated") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Grizzly Bears", human, ZoneType.Battlefield)
                    addCard("Pacifism", human, ZoneType.Hand)
                }
            val game = board.game
            val human = board.human
            val creature = human.getZone(ZoneType.Battlefield).cards.first { it.isCreature }
            val auraCard = human.getZone(ZoneType.Hand).cards.first()

            game.action.moveToPlay(auraCard, null, AbilityKey.newMap())
            val gsm =
                board.snapshotDiff {
                    game.fireEvent(GameEventCardAttachment(auraCard, creature, null))
                }

            gsm.annotationsList
                .firstOrNull {
                    AnnotationType.AttachmentCreated in it.typeList
                }.shouldBeNull()
        }
    })
