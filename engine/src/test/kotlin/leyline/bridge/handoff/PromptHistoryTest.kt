package leyline.bridge.handoff

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import org.slf4j.LoggerFactory

class PromptHistoryTest :
    FunSpec({
        tags(UnitTag)

        fun request(message: String) = PromptRequest(promptType = "confirm", message = message, options = listOf("Yes", "No"))

        test("defaults outlive routine prompts and count what their own cap evicts") {
            val history = PromptHistory(capacity = 2, defaultCapacity = 2)
            history.record(request("first"), PromptCallStatus.DEFAULTED_POLICY, listOf(0))
            repeat(3) { history.record(request("asked $it"), PromptCallStatus.RESPONDED, listOf(1)) }
            history.record(request("second"), PromptCallStatus.DEFAULTED_POLICY, listOf(0))
            history.record(request("third"), PromptCallStatus.DEFAULTED_POLICY, listOf(0))

            assertSoftly {
                history.defaults.map { it.message } shouldBe listOf("second", "third")
                history.droppedDefaults shouldBe 1
                history.dropped shouldBe 4
                history.snapshot.map { it.message } shouldBe listOf("second", "third")
            }
            history.clear()
            history.dropped shouldBe 0
            history.droppedDefaults shouldBe 0
        }

        test("evicted named automatic answers do not count as dropped defaults") {
            val history = PromptHistory(capacity = 4, defaultCapacity = 1)
            val named =
                request("named").copy(
                    route = ResolvedPromptRoute.AutoResolve(PromptSemantic.Generic, AutomaticAnswerRule.CoinFlipCall),
                )
            history.record(named, PromptCallStatus.DEFAULTED_POLICY, listOf(0))
            history.record(request("unnamed"), PromptCallStatus.DEFAULTED_POLICY, listOf(0))
            history.droppedDefaults shouldBe 0
            history.record(named, PromptCallStatus.DEFAULTED_POLICY, listOf(0))
            history.droppedDefaults shouldBe 1
        }

        test("a gap is logged once as a structured event") {
            val logger = LoggerFactory.getLogger(PromptHistory::class.java) as Logger
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(appender)
            try {
                val history = PromptHistory(capacity = 4)
                repeat(2) { history.recordGap(request("crew"), PromptOptionGap.MissingLabel, emptyList(), null) }
                appender.list
                    .single()
                    .keyValuePairs
                    .associate { it.key to it.value } shouldBe
                    mapOf("event" to "prompt.option_gap", "gap" to "MissingLabel", "prompt_type" to "confirm")
            } finally {
                logger.detachAppender(appender)
            }
        }
    })
