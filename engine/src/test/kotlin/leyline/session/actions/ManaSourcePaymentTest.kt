package leyline.session.actions

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.game.codes.DetailKeys
import leyline.testkit.SessionTest
import leyline.testkit.annotationsOfType
import leyline.testkit.beOnBattlefieldOf
import leyline.testkit.detailInt
import leyline.testkit.settingsMessage
import leyline.testkit.stop
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.SettingScope
import wotc.mtgo.gre.external.messaging.Messages.SettingStatus
import wotc.mtgo.gre.external.messaging.Messages.StopType

class ManaSourcePaymentTest :
    SessionTest({
        listOf("Swamp;Cabal Stronghold;Swamp", "Swamp;Swamp;Swamp").forEach { lands ->
            session(
                "AI casts Arena and resolves its upkeep with $lands",
                puzzle = """
                    ActivePlayer=AI
                    ActivePhase=Main2
                    HumanLife=40
                    AILife=40
                    humanbattlefield=Island
                    humanhand=Opt
                    humanlibrary=Island;Island;Island;Island;Island
                    aibattlefield=$lands
                    aihand=Phyrexian Arena
                    ailibrary=Swamp;Swamp;Swamp;Swamp;Swamp
                    """,
                turns = 5,
            ) {
                // Pause in the opponent's upkeep after its trigger resolves, before its draw step.
                bridge.priorityPolicy.submit(
                    settingsMessage { addStops(stop(StopType.UpkeepStep, SettingScope.Opponents, SettingStatus.Set)) },
                )
                val castTurn = game().phaseHandler.turn
                passUntil(maxPasses = 30) {
                    beOnBattlefieldOf(ai).test("Phyrexian Arena").passed()
                }.shouldBeTrue()
                assertSoftly {
                    game().phaseHandler.turn shouldBe castTurn
                    "Phyrexian Arena" should beOnBattlefieldOf(ai)
                    game().getCardsIn(ZoneType.Stack).size shouldBe 0
                }
                val landIds = ai.getLandsInPlay().map { bridge.instanceId(it) }
                withClue("the client sees all three lands tapped for Arena") {
                    landIds.map { accumulator.objects.getValue(it).isTapped } shouldBe listOf(true, true, true)
                }
                val upkeep = messageSnapshot()
                val libraryBefore = ai.getZone(ZoneType.Library).size()
                val handBefore = ai.getZone(ZoneType.Hand).size()
                passUntil(maxPasses = 30) { ai.life < 40 }.shouldBeTrue()
                assertSoftly {
                    ai.life shouldBe 39
                    val sent = messagesSince(upkeep)
                    val loss = sent.annotationsOfType(AnnotationType.ModifiedLife).single()
                    loss.affectedIdsList shouldBe listOf(OPPONENT_SEAT)
                    loss.detailInt(DetailKeys.LIFE) shouldBe -1
                    sent.annotationsOfType(AnnotationType.DamageDealt_af5a).shouldBeEmpty()
                    ai.getZone(ZoneType.Library).size() shouldBe libraryBefore - 1
                    ai.getZone(ZoneType.Hand).size() shouldBe handBefore + 1
                    game().getCardsIn(ZoneType.Stack).size shouldBe 0
                }
            }
        }
    })
