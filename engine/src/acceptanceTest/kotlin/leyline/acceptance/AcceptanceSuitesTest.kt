package leyline.acceptance

import io.kotest.assertions.fail
import io.kotest.core.spec.style.FunSpec
import io.kotest.core.test.Enabled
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
        val contractsOnly = System.getProperty("acceptance.contracts").toBoolean()
        val allSuites = discoverSuiteNames()
        val loadedSuites = mutableMapOf<String, AcceptanceSuite?>()

        fun suite(stem: String): AcceptanceSuite? =
            loadedSuites.getOrPut(stem) { if (stem in allSuites) AcceptanceSuiteLoader.load(stem) else null }

        val contractFiles = ProtocolContract.files()
        require(!contractsOnly || contractFiles.isNotEmpty()) { "no protocol contracts" }
        val contracts =
            planAcceptanceContracts(contractFiles.map { path -> path.fileName.toString() to { ProtocolContract.load(path) } }, ::suite)
        val suiteNames = allSuites.filter { suiteFilter == null || it in suiteFilter }

        require(suiteNames.isNotEmpty()) {
            "No acceptance suites matched acceptance.suites=${suiteFilter.orEmpty()}"
        }

        // Keyed by file stem: contracts name a suite by its file, not its YAML name.
        val suites =
            suiteNames.map { stem ->
                stem to
                    suite(stem)!!.scenarios.filter {
                        (scenarioFilter == null || it.id in scenarioFilter) && (!contractsOnly || (stem to it.id) in contracts.byScenario)
                    }
            }

        require(suites.any { (_, scenarios) -> scenarios.isNotEmpty() }) {
            if (contractsOnly) {
                "No contract scenarios matched acceptance.suites=${suiteFilter.orEmpty()} acceptance.scenarios=${scenarioFilter.orEmpty()}"
            } else {
                "No acceptance scenarios matched acceptance.scenarios=${scenarioFilter.orEmpty()}"
            }
        }

        for ((file, reason) in contracts.broken) {
            test("contract file: $file") { fail("$file $reason") }
        }

        suites.forEach { (stem, scenarios) ->
            scenarios.forEach { scenario ->
                val scenarioContracts = contracts.byScenario[stem to scenario.id].orEmpty()
                var emitted: List<GREToClientMessage>? = null
                test("$stem — ${scenario.id}") {
                    val onComplete = { messages: List<GREToClientMessage> ->
                        if (scenarioContracts.isNotEmpty()) emitted = messages
                        if (emitScry) writeScryRun(stem, scenario.id, messages)
                    }
                    executor.runScenario(scenario, onComplete) shouldBe scenario.steps.size
                }
                for (contract in scenarioContracts) {
                    test("$stem — ${scenario.id} — contract: ${contract.name}")
                        .config(
                            enabledOrReasonIf = {
                                if (emitted != null) Enabled.enabled else Enabled.disabled("scenario test did not complete")
                            },
                        ) { contract.verifyRejectsMutations(emitted!!) }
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
