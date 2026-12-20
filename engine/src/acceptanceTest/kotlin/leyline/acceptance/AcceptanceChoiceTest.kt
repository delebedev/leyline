package leyline.acceptance

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.string.shouldContain
import leyline.AcceptanceTag
import leyline.IntegrationTag

class AcceptanceChoiceTest :
    FunSpec({
        tags(AcceptanceTag, IntegrationTag)

        val executor = MatchdoorAcceptanceExecutor()

        test("rejects an unscripted optional replacement even when the default copies the intended permanent") {
            val scenario =
                AcceptanceSuiteLoader.load("optional-interactions").scenarios.single { it.id == "sculpting-steel-copy-sol-ring" }
            val steps =
                scenario.steps.filterNot { step ->
                    step is OptionalActionStep ||
                        (step is PassUntilStep && step.conditions.any { it is PromptCondition && it.prompt == "OptionalActionMessage" })
                }

            val failure = shouldThrow<IllegalStateException> { executor.runScenario(scenario.copy(steps = steps)) }
            val message = failure.message.orEmpty()
            assertSoftly {
                message shouldContain "sculpting-steel-copy-sol-ring step"
                message shouldContain "unexpected automatic choice AllowYes for OptionalActionMessage"
                message shouldContain "seat=1"
                message shouldContain "Use an explicit optional_action step."
            }
        }

        test("rejects an unscripted opening-hand actions request even when the default takes the intended put") {
            val scenario = AcceptanceSuiteLoader.load("mechanics-protocol").scenarios.single { it.id == "opening-hand-battlefield-put" }
            val steps = scenario.steps.filterNot { it is OpeningHandActionsStep }

            val failure = shouldThrow<IllegalStateException> { executor.runScenario(scenario.copy(steps = steps)) }
            val message = failure.message.orEmpty()
            assertSoftly {
                message shouldContain "unexpected automatic choice OpeningHandAction for ActionsAvailableReq#114"
                message shouldContain "Use an explicit opening_hand_actions step."
            }
        }

        test("rejects an unscripted numeric input even when the default gives the intended count") {
            val scenario = AcceptanceSuiteLoader.load("repeatable-keyword-payments").scenarios.single { it.id == "replicate-0" }
            val steps = scenario.steps.filterNot { it is NumericInputStep }

            val failure = shouldThrow<IllegalStateException> { executor.runScenario(scenario.copy(steps = steps)) }
            val message = failure.message.orEmpty()
            assertSoftly {
                message shouldContain "replicate-0 step 1 (cast Shattering Spree)"
                message shouldContain "unexpected automatic choice 0 for NumericInputReq"
                message shouldContain "seat=1"
                message shouldContain "Use an explicit numeric_input step."
            }
        }

        test("rejects an unscripted optional-cost request for a cascaded spell") {
            val scenario = AcceptanceSuiteLoader.load("mechanics-protocol").scenarios.single { it.id == "cascade-kicker-declined" }
            val steps = scenario.steps.takeWhile { it !is ChooseStep } + scenario.steps.first { it is ResolveStackStep }

            val failure = shouldThrow<IllegalStateException> { executor.runScenario(scenario.copy(steps = steps)) }
            failure.message.orEmpty() shouldContain
                "unexpected optional-cost request for Burst Lightning. Use an explicit choose: { optional_cost: ... } step."
        }

        test("rejects a scenario that ends at an unanswered optional-cost request") {
            val scenario = AcceptanceSuiteLoader.load("mechanics-protocol").scenarios.single { it.id == "cascade-kicker-declined" }
            val steps = scenario.steps.takeWhile { it !is ChooseStep }

            val failure = shouldThrow<IllegalStateException> { executor.runScenario(scenario.copy(steps = steps)) }
            failure.message.orEmpty() shouldContain "step 2 (cast"
            failure.message.orEmpty() shouldContain "unexpected optional-cost request for Burst Lightning."
        }

        test("rejects a scenario that ends at a second optional request") {
            val scenario =
                AcceptanceSuiteLoader
                    .load("optional-interactions")
                    .scenarios
                    .single { it.id == "reconnaissance-consecutive-optional-actions" }
            val steps = scenario.steps.take(scenario.steps.indexOfLast { it is OptionalActionStep })

            val failure = shouldThrow<IllegalStateException> { executor.runScenario(scenario.copy(steps = steps)) }
            failure.message.orEmpty() shouldContain "scenario ended with an unanswered choice for OptionalActionMessage"
        }
    })
