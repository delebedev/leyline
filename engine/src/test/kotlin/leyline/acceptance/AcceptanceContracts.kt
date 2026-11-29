package leyline.acceptance

import leyline.testkit.ProtocolContract

/** Protocol contracts the acceptance run checks, and contract files it cannot check. */
internal class AcceptanceContracts(
    /** Contracts keyed by the suite file stem and scenario id whose run they check. */
    val byScenario: Map<Pair<String, String>, List<ProtocolContract>>,
    /** Contract file name to the reason it cannot be checked. */
    val broken: Map<String, String>,
)

/**
 * Loads each contract and resolves its scenario through [suite], which maps a suite file
 * stem to its loaded suite or null. A contract that fails to load or names an unknown
 * suite or scenario is reported under its file name instead of being dropped.
 */
internal fun planAcceptanceContracts(
    files: List<Pair<String, () -> ProtocolContract>>,
    suite: (String) -> AcceptanceSuite?,
): AcceptanceContracts {
    val byScenario = mutableMapOf<Pair<String, String>, MutableList<ProtocolContract>>()
    val broken = mutableMapOf<String, String>()
    for ((file, load) in files) {
        val contract =
            runCatching(load).getOrElse {
                broken[file] = "cannot load: ${it.message}"
                continue
            }
        val scenarios = suite(contract.suite)?.scenarios
        when {
            scenarios == null -> broken[file] = "names unknown suite ${contract.suite}"
            scenarios.none { it.id == contract.scenario } -> broken[file] = "names unknown scenario ${contract.suite}/${contract.scenario}"
            else -> byScenario.getOrPut(contract.suite to contract.scenario) { mutableListOf() }.add(contract)
        }
    }
    return AcceptanceContracts(byScenario, broken)
}
