package leyline.match

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import leyline.IntegrationTag
import leyline.bridge.bootstrap.GameBootstrap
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

        listOf(
            "two people" to ::duel,
            "four people" to { commanderTable(setOf(1, 2, 3, 4), dieRollWinner = 1) },
            "one person" to { HumanMatchFixture("60 Forest", "60 Mountain", people = setOf(1)) },
        ).forEach { (people, start) ->
            test("a crashed engine loop fails the result of a match of $people") {
                start().use { match ->
                    match.keepAll()
                    match.awaitGre { it.hasActionsAvailableReq() }
                    match.result.isDone shouldBe false
                    val crash = IllegalStateException("engine crash")
                    shouldThrow<PlaybackTerminalFailure> { match.bridge.cutCoordinator.failDelivery(crash) }
                    val told = shouldThrow<ExecutionException> { match.result.get(5, TimeUnit.SECONDS) }
                    assertSoftly {
                        told.cause?.cause shouldBe crash
                        match.completedOutcomes() shouldBe emptyMap()
                    }
                }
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
