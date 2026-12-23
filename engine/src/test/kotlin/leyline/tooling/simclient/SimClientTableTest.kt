package leyline.tooling.simclient

import forge.game.GameStage
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import leyline.bridge.types.SeatId
import leyline.testkit.SessionTest
import leyline.tooling.headless.MatchFlowHarness

private val SEATS = listOf("one", "two", "three", "four")

private fun table(
    humanLife: Int,
    hand: String,
) = """
    [metadata]
    Name:Table result
    Players:4
    Goal:Win
    Turns:3
    HideGoal:true

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=$humanLife
    AILife=2
    p2life=2
    p3life=2
    humanhand=$hand
    humanbattlefield=Mountain;Mountain;Mountain
    humanlibrary=Mountain;Mountain;Mountain
    ailibrary=${List(10) { "Island" }.joinToString(";")}
    p2library=${List(10) { "Forest" }.joinToString(";")}
    p3library=${List(10) { "Plains" }.joinToString(";")}
    """.trimIndent()

class SimClientTableTest :
    SessionTest({
        session(
            "a table reports a middle seat going out, then the winner once one seat is left",
            puzzle = table(humanLife = 10, hand = "Shock;Shock;Shock"),
            fullControl = true,
        ) {
            val recorder = TableRecorder(game(), bridge, SEATS)

            fun shock(seat: Int) {
                castSpellByName("Shock") shouldBe true
                selectTargets(listOf(seat))
                passUntilResolved()
            }
            shock(3)
            val oneOut = recorder.result("max-turns")
            assertSoftly {
                oneOut.ending shouldBe "max-turns"
                oneOut.winnerSeat shouldBe null
                oneOut.seats.map { it.outOnTurn } shouldBe listOf(null, null, oneOut.turn, null)
                oneOut.seats[2].lossReason shouldBe "LifeReachedZero"
                tableToJson(oneOut) shouldContain "\"winnerSeat\":null"
            }
            shock(2)
            shock(4)
            val won = recorder.result("natural")
            assertSoftly {
                won.ending shouldBe "winner"
                won.winnerSeat shouldBe 1
                won.seats.count { it.outOnTurn != null } shouldBe 3
            }
        }
        session(
            "a table whose synthetic player loses first has no winner",
            puzzle = table(humanLife = 2, hand = "Shock"),
            fullControl = true,
        ) {
            val recorder = TableRecorder(game(), bridge, SEATS)
            castSpellByName("Shock") shouldBe true
            selectTargets(listOf(1))
            passUntilResolved()
            val result = recorder.result("terminal-intermission")
            assertSoftly {
                result.ending shouldBe "human-out"
                result.winnerSeat shouldBe null
                result.seats.map { it.outOnTurn != null } shouldBe listOf(true, false, false, false)
            }
        }
        test("a lineup seats four decks in order with 40 life and their commanders, and a stopped match is no draw") {
            val decks =
                listOf(
                    "Isamaru, Hound of Konda" to "Plains",
                    "Talrand, Sky Summoner" to "Island",
                    "Krenko, Mob Boss" to "Mountain",
                    "Ghalta, Primal Hunger" to "Forest",
                ).map { (commander, land) -> commander to "Commander\n1 $commander\n\nDeck\n99 $land" }
            var recorder: TableRecorder? = null
            val harness =
                MatchFlowHarness(
                    seed = 7,
                    deckList = decks[0].second,
                    opponentDeckList = decks[1].second,
                    variant = "commander",
                    moreAiDecks = decks.drop(2).map { it.second },
                    onGameBound = { game, bridge -> recorder = TableRecorder(game, bridge, decks.map { it.first }) },
                )
            try {
                harness.connectAndKeep()
                val players = (1..4).map { checkNotNull(harness.bridge.getPlayer(SeatId(it))) }
                assertSoftly {
                    players.map { it.life } shouldBe listOf(40, 40, 40, 40)
                    players.map { player ->
                        player
                            .getZone(ZoneType.Command)
                            .cards
                            .single { it.isCommander }
                            .name
                    } shouldBe
                        decks.map { it.first }
                    checkNotNull(recorder).result("max-turns").seats.map { it.deck } shouldBe decks.map { it.first }
                }
                val game = harness.game()
                harness.shutdown()
                // Shutdown sets this itself, but Forge can still be finishing the mulligans and set it back.
                game.age = GameStage.GameOver
                val stopped = checkNotNull(recorder).result("exception")
                stopped.ending shouldBe "exception"
                stopped.winnerSeat shouldBe null
            } finally {
                harness.shutdown()
            }
        }
    })
