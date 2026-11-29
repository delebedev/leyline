package leyline.behavior.conformance

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import leyline.ConformanceTag
import leyline.IntegrationTag
import leyline.acceptance.AcceptanceSuiteLoader
import leyline.acceptance.MatchdoorAcceptanceExecutor
import leyline.testkit.ProtocolContract
import leyline.testkit.verifyRejectsMutations

/**
 * Executes every authored protocol contract against its deterministic acceptance scenario.
 * Scenario steps own gameplay intent; YAML owns the emitted protocol obligations.
 * Each contract must accept the emitted messages and reject their generic mutations,
 * so adding a contract requires no Kotlin.
 */
class ProtocolConformanceTest :
    FunSpec({
        tags(IntegrationTag, ConformanceTag)
        val paths = ProtocolContract.files()
        require(paths.isNotEmpty()) { "no protocol contracts" }
        val scenarios = paths.map(ProtocolContract::load).groupBy { it.suite to it.scenario }
        for ((identity, contracts) in scenarios) {
            test("${identity.first}/${identity.second}") {
                val scenario = AcceptanceSuiteLoader.load(identity.first).scenarios.single { it.id == identity.second }
                MatchdoorAcceptanceExecutor().runScenario(scenario) { messages ->
                    val results = contracts.map { it.name to runCatching { it.verifyRejectsMutations(messages) } }
                    assertSoftly {
                        for ((name, result) in results) withClue(name) { result.exceptionOrNull() shouldBe null }
                    }
                } shouldBe scenario.steps.size
            }
        }
    })
