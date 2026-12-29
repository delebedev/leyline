package leyline.match

import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import leyline.IntegrationTag
import leyline.bridge.bootstrap.GameBootstrap
import leyline.config.PuzzleDefinition
import leyline.game.PlaybackTerminalFailure
import leyline.testkit.TestCardRegistry
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

/** The host of a match learns that its engine loop crashed without anybody sending a message. */
class MatchFailureEventTest :
    FunSpec({
        tags(IntegrationTag)

        beforeSpec {
            GameBootstrap.initializeCardDatabase(quiet = true)
            TestCardRegistry.ensureRegistered()
        }

        fun duel() = HumanMatchFixture("60 Forest", "60 Mountain")

        val engineCrash = IllegalStateException("engine crash")

        fun crash(match: HumanMatchFixture) {
            shouldThrow<PlaybackTerminalFailure> { match.bridge.cutCoordinator.failDelivery(engineCrash) }
        }

        /** What the host is told after a crash, though nobody sends anything. */
        fun toldAfterCrash(match: HumanMatchFixture): Throwable? {
            check(!match.result.isDone) { "The match ended before the crash" }
            crash(match)
            val told = shouldThrow<ExecutionException> { match.result.get(5, TimeUnit.SECONDS) }
            match.completedOutcomes() shouldBe emptyMap()
            return told.cause?.cause
        }

        listOf(
            "two people" to ::duel,
            "four people" to { commanderTable(setOf(1, 2, 3, 4), dieRollWinner = 1) },
            "one person" to { HumanMatchFixture("60 Forest", "60 Mountain", people = setOf(1)) },
        ).forEach { (people, start) ->
            test("a crashed engine loop fails the result of a match of $people") {
                start().use { match ->
                    match.keepAll()
                    match.awaitGre { it.hasActionsAvailableReq() }
                    toldAfterCrash(match) shouldBe engineCrash
                }
            }
        }

        test("a crashed engine loop fails the result of a watched match") {
            HumanMatchFixture("60 Forest", "60 Mountain", people = emptySet()).use { match ->
                match.awaitGre { it.hasGameStateMessage() }
                toldAfterCrash(match) shouldBe engineCrash
            }
        }

        test("a crashed engine loop fails the result of a puzzle") {
            val position =
                """
                [metadata]
                Name:Crash
                Goal:Win
                Turns:1
                Difficulty:Easy

                [state]
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Forest
                humanlibrary=Forest
                ailibrary=Forest
                """.trimIndent()
            HumanMatchFixture("60 Forest", "60 Forest", people = setOf(1), puzzle = PuzzleDefinition("crash", position)).use { match ->
                match.awaitGre { it.hasActionsAvailableReq() }
                toldAfterCrash(match) shouldBe engineCrash
            }
        }

        test("a host may close the match as soon as it hears of the crash") {
            duel().use { match ->
                match.keepAll()
                match.awaitGre { it.hasActionsAvailableReq() }
                val closed = match.result.handle { _, _ -> match.close() }
                crash(match)
                shouldNotThrowAny { closed.get(5, TimeUnit.SECONDS) }
            }
        }

        test("a concession and a game the rules decide complete the result without a failure") {
            duel().use { match ->
                match.keepAll()
                match.awaitGre { it.hasActionsAvailableReq() }
                match.concede(2)
                match.result.get(5, TimeUnit.SECONDS).winningTeam shouldBe 1
            }
            HumanMatchFixture("60 Mountain", "24 Mountain\n36 Raging Goblin", people = setOf(1)).use { match ->
                match.playOn(untilTurn = 60)
                match.result.get(5, TimeUnit.SECONDS).winningTeam shouldBe 2
            }
        }

        test("closing a running match tells of no failure") {
            val match = duel()
            match.use {
                it.keepAll()
                it.awaitGre { gre -> gre.hasActionsAvailableReq() }
            }
            match.result.isDone shouldBe false
        }
    })
