package leyline.acceptance

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import leyline.AcceptanceTag
import leyline.IntegrationTag
import leyline.testkit.ProtocolContract
import leyline.testkit.verifyRejectsMutations
import leyline.tooling.artifact.SyntheticArtifactIdentity
import leyline.tooling.artifact.openSyntheticArtifactRun
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDateTime

/**
 * Runs every discovered acceptance scenario once. Each protocol contract under
 * `conformance/contracts/` is then checked as its own test against the messages its
 * scenario emitted, including the generic mutation check, so contracts add no scenario runs.
 */
class AcceptanceSuitesTest :
    FunSpec({
        tags(AcceptanceTag, IntegrationTag)

        val executor = MatchdoorAcceptanceExecutor()
        val suiteFilter = csvProperty("acceptance.suites")
        val scenarioFilter = csvProperty("acceptance.scenarios")
        val emitScry = System.getProperty("acceptance.scry").toBoolean()
        val contracts = ProtocolContract.files().map(ProtocolContract::load).groupBy { it.suite to it.scenario }
        val contractsOnly = System.getProperty("acceptance.contracts").toBoolean()
        val allSuites = discoverSuiteNames()
        val suiteNames = allSuites.filter { suiteFilter == null || it in suiteFilter }
        val unknown = contracts.keys.filter { (suite, _) -> suite !in allSuites }
        require(unknown.isEmpty()) { "protocol contracts name unknown suites: $unknown" }

        require(suiteNames.isNotEmpty()) {
            "No acceptance suites matched acceptance.suites=${suiteFilter.orEmpty()}"
        }

        val suites =
            suiteNames.map { suiteName ->
                val suite = AcceptanceSuiteLoader.load(suiteName)
                if (suiteFilter == null && scenarioFilter == null) {
                    val missing =
                        contracts.keys.filter {
                            it.first == suiteName &&
                                suite.scenarios.none { scenario -> scenario.id == it.second }
                        }
                    require(missing.isEmpty()) { "protocol contracts name unknown scenarios: $missing" }
                }
                suite.copy(
                    scenarios =
                        suite.scenarios.filter {
                            (scenarioFilter == null || it.id in scenarioFilter) && (!contractsOnly || (suiteName to it.id) in contracts)
                        },
                )
            }

        require(suites.any { it.scenarios.isNotEmpty() }) {
            "No acceptance scenarios matched acceptance.scenarios=${scenarioFilter.orEmpty()}"
        }

        suites.forEach { suite ->
            suite.scenarios.forEach { scenario ->
                val scenarioContracts = contracts[suite.name to scenario.id].orEmpty()
                var emitted: List<GREToClientMessage>? = null
                test("${suite.name} — ${scenario.id}") {
                    val onComplete = { messages: List<GREToClientMessage> ->
                        if (scenarioContracts.isNotEmpty()) emitted = messages
                        if (emitScry) writeScryRun(suite.name, scenario.id, messages)
                    }
                    executor.runScenario(scenario, onComplete) shouldBe scenario.steps.size
                }
                for (contract in scenarioContracts) {
                    test("${suite.name} — ${scenario.id} — contract: ${contract.name}") {
                        val messages = checkNotNull(emitted) { "${suite.name}/${scenario.id} emitted no messages" }
                        contract.verifyRejectsMutations(messages)
                    }
                }
            }
        }
    })

private fun writeScryRun(
    suite: String,
    scenario: String,
    messages: List<GREToClientMessage>,
) {
    val seed = 42L
    val runLabel = "$suite:$scenario"
    val matchId = "acceptance-$suite-$scenario-s$seed"
    val outDir = AcceptancePaths.resolve("engine", exists = Files::isDirectory).resolve("build/acceptance-scry").toFile()
    outDir.mkdirs()
    val logFile = File(outDir, "$matchId.log")
    val artifactRun =
        openSyntheticArtifactRun(
            logFile = logFile,
            identity =
                SyntheticArtifactIdentity(
                    matchId = matchId,
                    runLabel = runLabel,
                    seed = seed,
                    generatedAt = LocalDateTime.now(),
                    runKind = "acceptance",
                ),
        )
    try {
        artifactRun.writeBundle(messages)
    } finally {
        artifactRun.finish(ingestTo = Path.of(System.getProperty("user.home"), ".scry", "games"))
    }
}

private fun discoverSuiteNames(): List<String> {
    val dir = AcceptancePaths.resolve("data/puzzles/sets", notFoundMessage = "data/puzzles/sets not found", exists = Files::isDirectory)
    return Files.newDirectoryStream(dir, "*.yaml").use { stream ->
        stream.map { it.fileName.toString().removeSuffix(".yaml") }.sorted()
    }
}

private fun csvProperty(name: String): Set<String>? =
    System
        .getProperty(name)
        ?.split(',')
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() }
        ?.toSet()
        ?.takeIf { it.isNotEmpty() }
