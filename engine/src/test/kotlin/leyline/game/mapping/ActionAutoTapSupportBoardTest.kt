package leyline.game.mapping

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import leyline.game.snapshot.SnapshotCapture
import leyline.game.state.GameBridge
import leyline.testkit.BoardTest
import leyline.testkit.SessionTest
import leyline.testkit.humanPlayer
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

class ActionAutoTapSupportBoardTest :
    BoardTest({

        test("X spells with a payable fixed part carry an auto-tap solution for that part") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Fireball", human, ZoneType.Hand)
                    addCard("Crackle with Power", human, ZoneType.Hand)
                    addCard("Shock", human, ZoneType.Hand)
                    repeat(3) { addCard("Mountain", human) }
                }
            val mountains =
                game.humanPlayer
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .map { b.instanceId(it) }
                    .toSet()

            assertSoftly {
                for ((name, taps) in listOf("Fireball" to 1, "Crackle with Power" to 2, "Shock" to 1)) {
                    withClue(name) {
                        val solution = castOffers(b, game, name).first.single().autoTapSolution
                        solution.autoTapActionsCount shouldBe taps
                        solution.autoTapActionsList.all { it.instanceId in mountains }.shouldBeTrue()
                        solution.autoTapActionsList
                            .flatMap { it.manaPaymentOption.manaList }
                            .all { it.color == ManaColor.Red_afc9 }
                            .shouldBeTrue()
                    }
                }
            }
        }

        test("an X that can't be 0 is planned at its minimum") {
            for ((lands, taps) in listOf(2 to null, 3 to 3)) {
                val (b, game, _) =
                    startWithBoard { _, human, _ ->
                        // Mind Grind {X}{U}{B}: X can't be 0.
                        addCard("Mind Grind", human, ZoneType.Hand)
                        addCard("Island", human)
                        repeat(lands - 1) { addCard("Swamp", human) }
                    }
                withClue("$lands lands") {
                    val cast = castOffers(b, game, "Mind Grind").first.single()
                    if (taps == null) {
                        cast.hasAutoTapSolution().shouldBeFalse()
                    } else {
                        cast.autoTapSolution.autoTapActionsCount shouldBe taps
                    }
                }
            }
        }
    })

private fun castOffers(
    b: GameBridge,
    game: forge.game.Game,
    cardName: String,
): Pair<List<Action>, List<Action>> {
    val card =
        game.players
            .flatMap { it.getZone(ZoneType.Hand).cards }
            .first { it.name == cardName }
    val instanceId = b.instanceId(card)
    val req = ActionMapper.buildFromSnapshot(SessionTest.HUMAN_SEAT, SnapshotCapture.run(game, b, "test", 0), b)
    return req.actionsList.filter { it.actionType == ActionType.Cast && it.instanceId == instanceId } to
        req.inactiveActionsList.filter { it.actionType == ActionType.Cast && it.instanceId == instanceId }
}
