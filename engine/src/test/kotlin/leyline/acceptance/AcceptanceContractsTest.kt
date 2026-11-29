package leyline.acceptance

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import leyline.UnitTag
import leyline.testkit.ProtocolContract

class AcceptanceContractsTest :
    FunSpec({
        tags(UnitTag)

        val scenario = AcceptanceScenario("land-spell-face", null, null, null, null, null, emptyList())

        fun contract(
            suite: String = "warmup",
            id: String = "land-spell-face",
        ) = ProtocolContract.parse(
            """
            name: probe
            scenario: {suite: $suite, id: $id}
            frames:
              - id: start
                events:
                  - id: start
                    type: ResolutionStart
            """.trimIndent(),
        )

        test("contracts key on the suite file stem even when the suite's YAML name differs") {
            val plan =
                planAcceptanceContracts(listOf("probe.yaml" to { contract() })) { stem ->
                    if (stem == "warmup") AcceptanceSuite("renamed", null, listOf(scenario)) else null
                }
            plan.byScenario.getValue("warmup" to "land-spell-face") shouldHaveSize 1
            plan.broken.shouldBeEmpty()
        }

        test("unloadable contracts and unknown suites or scenarios are reported by file") {
            val plan =
                planAcceptanceContracts(
                    listOf(
                        "malformed.yaml" to { ProtocolContract.parse("name: broken") },
                        "suite.yaml" to { contract(suite = "missing") },
                        "scenario.yaml" to { contract(id = "missing") },
                    ),
                ) { stem -> if (stem == "warmup") AcceptanceSuite("warmup", null, listOf(scenario)) else null }
            assertSoftly {
                plan.byScenario.size shouldBe 0
                plan.broken shouldContainKey "malformed.yaml"
                plan.broken.getValue("suite.yaml") shouldContain "unknown suite missing"
                plan.broken.getValue("scenario.yaml") shouldContain "unknown scenario warmup/missing"
            }
        }
    })
