package leyline.game.mapping

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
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

        test("a Phyrexian symbol is in the offered cost and is auto-tapped with mana while a source is left for it") {
            for ((lands, taps) in listOf(listOf("Forest", "Forest", "Plains", "Plains") to 4, listOf("Forest", "Forest", "Plains") to 3)) {
                val (b, game, _) =
                    startWithBoard { _, human, _ ->
                        // Ajani, Sleeper Agent {1}{G}{G/W/P}{W}; Gut Shot {R/P}.
                        addCard("Ajani, Sleeper Agent", human, ZoneType.Hand)
                        addCard("Gut Shot", human, ZoneType.Hand)
                        lands.forEach { addCard(it, human) }
                    }
                withClue("${lands.size} lands") {
                    val ajani = castOffers(b, game, "Ajani, Sleeper Agent").first.single()
                    val gutShot = castOffers(b, game, "Gut Shot").first.single()
                    assertSoftly {
                        ajani.manaCostList.map { it.colorList to it.count } shouldContain
                            (listOf(ManaColor.Green_afc9, ManaColor.White_afc9, ManaColor.Phyrexian_afc9) to 1)
                        ajani.autoTapSolution.autoTapActionsCount shouldBe taps
                        gutShot.manaCostList.map { it.colorList to it.count } shouldBe
                            listOf(listOf(ManaColor.Red_afc9, ManaColor.Phyrexian_afc9) to 1)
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
                    val (active, inactive) = castOffers(b, game, "Mind Grind")
                    if (taps == null) {
                        // Two lands cannot pay X = 1, so the cast is not offered at all.
                        active.shouldBeEmpty()
                        inactive.single().hasAutoTapSolution().shouldBeFalse()
                    } else {
                        active.single().autoTapSolution.autoTapActionsCount shouldBe taps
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
