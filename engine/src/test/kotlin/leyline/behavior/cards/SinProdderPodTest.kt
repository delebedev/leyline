package leyline.behavior.cards

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import leyline.testkit.beInZoneOf

private fun pod(topCard: String) =
    """
    [metadata]
    Name:Sin Prodder pod
    Players:4
    Goal:Win
    Turns:3
    HideGoal:true

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20
    p2life=20
    p3life=20
    humanbattlefield=Sin Prodder
    humanlibrary=$topCard;Island;Island;Island
    ailibrary=Forest;Forest;Forest;Forest
    p2library=Forest;Forest;Forest
    p3library=Forest;Forest;Forest
    """.trimIndent()

/** Sin Prodder asks the opponents of a four-player game in turn until one takes the card. */
class SinProdderPodTest :
    SessionTest({
        data class Outcome(
            val name: String,
            val topCard: String,
            val zone: ZoneType,
            val opponentLives: List<Int>,
        )

        listOf(
            Outcome("the first opponent accepts and alone takes the damage", "Grizzly Bears", ZoneType.Graveyard, listOf(18, 20, 20)),
            // the AI never puts Narcomoeba into its owner's graveyard
            Outcome("every opponent declines and the card goes to hand", "Narcomoeba", ZoneType.Hand, listOf(20, 20, 20)),
        ).forEach { outcome ->
            session("Sin Prodder upkeep: ${outcome.name}", puzzle = pod(outcome.topCard)) {
                passUntil(maxPasses = 60) { turn() > 4 && game().stackZone.size() == 0 }.shouldBeTrue()

                assertSoftly {
                    outcome.topCard should beInZoneOf(outcome.zone, human)
                    game().registeredPlayers.drop(1).map { it.life } shouldBe outcome.opponentLives
                }
            }
        }
    })
