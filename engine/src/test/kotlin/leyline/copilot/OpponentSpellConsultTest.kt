package leyline.copilot

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import leyline.bridge.types.SeatId
import leyline.testkit.SessionTest
import leyline.testkit.TestCardRegistry
import wotc.mtgo.gre.external.messaging.Messages.GameObjectInfo
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.ZoneType as WireZone

/** The opponent's spell waiting on the stack is public, so a rebuilt board holds it and Forge AI can counter it. */
class OpponentSpellConsultTest :
    SessionTest({
        val board =
            """
            ActivePlayer=AI
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanhand=Hurl into History
            humanbattlefield=Island;Island;Island;Island;Island
            humanlibrary=Island;Island;Island
            aihand=Serra Angel
            aibattlefield=Plains;Plains;Plains;Plains;Plains
            ailibrary=Plains;Plains;Plains
            """.trimIndent()

        fun GameStateMessage.spellId(): Int {
            val stack = zonesList.single { it.type == WireZone.Stack }.zoneId
            return gameObjectsList.single { it.zoneId == stack && it.type == GameObjectType.Card }.instanceId
        }

        session("the opponent's creature spell is on the rebuilt stack, and Hurl into History counters it", puzzle = board) {
            passUntil(maxPasses = 6) { !game().stack.isEmpty }.shouldBeTrue()
            val gsm = state()
            val spell = gsm.spellId()
            val hydrated = SnapshotHydration.hydrateWithReport(gsm, 1, TestCardRegistry.repo)
            try {
                val game = hydrated.bridge.getGame().shouldNotBeNull()
                val opponent = hydrated.bridge.getPlayer(SeatId(2)).shouldNotBeNull()
                val entry = game.stack.single()
                assertSoftly {
                    entry.spellAbility.isSpell shouldBe true
                    entry.spellAbility.hostCard.name shouldBe "Serra Angel"
                    entry.activatingPlayer shouldBe opponent
                    hydrated.bridge.instanceId(entry.spellAbility.hostCard) shouldBe spell
                    game.stackZone.cards.map { it.name } shouldContainExactly listOf("Serra Angel")
                    opponent.getZone(ZoneType.Hand).cards.shouldBeEmpty()
                    hydrated.fidelity.features
                        .single { it.feature == "stack" }
                        .status shouldBe "carried"
                }
            } finally {
                hydrated.bridge.teardownResources()
            }

            // Under the seat's own counterspell the same spell is answered already.
            val prompt = allMessages.last { it.hasActionsAvailableReq() }
            val twoInHand = withSeatOneCard(gsm, 901, WireZone.Hand)
            val answered = withSeatOneCard(twoInHand, 902, WireZone.Stack)
            assertSoftly {
                consult("snapshot", prompt).intent shouldBe "cast"
                SnapshotConsult.consult(twoInHand, prompt, 1, TestCardRegistry.repo).proposal.intent shouldBe "cast"
                SnapshotConsult.consult(answered, prompt, 1, TestCardRegistry.repo).proposal.intent shouldBe "pass"
            }

            castSpellByName("Hurl into History").shouldBeTrue()
            val targets = allMessages.last { it.hasSelectTargetsReq() }
            for (source in listOf("live", "snapshot")) {
                consult(source, targets).targets.map { it.instanceId } shouldBe listOf(spell)
            }
        }

        session("an opponent's spell without a known card is dropped and reported", puzzle = board) {
            passUntil(maxPasses = 6) { !game().stack.isEmpty }.shouldBeTrue()
            val gsm = state()
            val spell = gsm.spellId()
            val unknown =
                gsm
                    .toBuilder()
                    .apply { gameObjectsBuilderList.single { it.instanceId == spell }.grpId = 999_999_999 }
                    .build()
            val hydrated = SnapshotHydration.hydrateWithReport(unknown, 1, TestCardRegistry.repo)
            try {
                assertSoftly {
                    hydrated.bridge
                        .getGame()
                        .shouldNotBeNull()
                        .stack
                        .isEmpty shouldBe true
                    hydrated.fidelity.features.single { it.feature == "stack" }.let {
                        it.status shouldBe "approximated"
                        it.instanceIds shouldBe listOf(spell)
                    }
                }
            } finally {
                hydrated.bridge.teardownResources()
            }
        }
    })

/** [gsm] with another Hurl into History of seat 1 on top of [type]. */
private fun withSeatOneCard(
    gsm: GameStateMessage,
    id: Int,
    type: WireZone,
): GameStateMessage {
    val index = gsm.zonesList.indexOfFirst { it.type == type && (type == WireZone.Stack || it.ownerSeatId == 1) }
    val zone = gsm.getZones(index)
    return gsm
        .toBuilder()
        .setZones(
            index,
            zone
                .toBuilder()
                .clearObjectInstanceIds()
                .addObjectInstanceIds(id)
                .addAllObjectInstanceIds(zone.objectInstanceIdsList),
        ).addGameObjects(
            GameObjectInfo
                .newBuilder()
                .setInstanceId(id)
                .setGrpId(TestCardRegistry.ensureCardRegistered("Hurl into History"))
                .setType(GameObjectType.Card)
                .setZoneId(zone.zoneId)
                .setOwnerSeatId(1)
                .setControllerSeatId(1),
        ).build()
}
