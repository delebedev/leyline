package leyline.bridge.handoff

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class SeatDepartureTest :
    FunSpec({
        tags(UnitTag)

        test("leaving ends a wait without a deadline and leaves the answer to its owner") {
            val departure = SeatDeparture()
            val answer = CompletableFuture<Int>()
            val waiting = CountDownLatch(1)
            val outcome =
                CompletableFuture.supplyAsync {
                    waiting.countDown()
                    runCatching { departure.await(answer, timeoutMs = null) }
                }
            waiting.await()
            departure.leave()
            (outcome.get(2, TimeUnit.SECONDS).exceptionOrNull() is TimeoutException) shouldBe true
            answer.isDone shouldBe false
        }

        test("an answer that arrived before the player left still counts") {
            val departure = SeatDeparture().apply { leave() }
            departure.await(CompletableFuture.completedFuture(7), timeoutMs = null) shouldBe 7
            shouldThrow<TimeoutException> { departure.await(CompletableFuture<Int>(), timeoutMs = null) }
        }

        test("a failed answer and a passed deadline surface as they do without a departure") {
            val departure = SeatDeparture()
            val failed = CompletableFuture<Int>().apply { completeExceptionally(IllegalStateException("gone")) }
            assertSoftly {
                shouldThrow<ExecutionException> { departure.await(failed, timeoutMs = null) }.cause?.message shouldBe "gone"
                shouldThrow<TimeoutException> { departure.await(CompletableFuture<Int>(), timeoutMs = 5) }
                departure.left shouldBe false
            }
        }
    })
