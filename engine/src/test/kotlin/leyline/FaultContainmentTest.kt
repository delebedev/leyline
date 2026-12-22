package leyline

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe

class FaultContainmentTest :
    FunSpec({
        tags(UnitTag)

        afterEach { FaultContainment.reporter = null }

        test("a contained fault reaches the host's reporter with the card and what was listed") {
            val heard = mutableListOf<ContainedFault>()
            FaultContainment.reporter = { heard += it }
            val listed =
                FaultContainment.withPolicy(rethrow = false) {
                    FaultContainment.contain("activated abilities", { "Centaur Courser" }, { emptyList<Int>() }) {
                        error("listing fault")
                    }
                }
            listed.shouldBeEmpty()
            heard.shouldContainExactly(
                ContainedFault("Centaur Courser", "activated abilities", "java.lang.IllegalStateException", "listing fault"),
            )
        }

        test("a failing reporter is ignored and the fallback still answers") {
            FaultContainment.reporter = { error("reporter down") }
            FaultContainment.withPolicy(rethrow = false) {
                FaultContainment.contain("castable abilities", { "Giant Growth" }, { 0 }) { error("listing fault") }
            } shouldBe 0
        }

        test("a rethrowing policy throws and reports nothing") {
            val heard = mutableListOf<ContainedFault>()
            FaultContainment.reporter = { heard += it }
            shouldThrow<IllegalStateException> {
                FaultContainment.withPolicy(rethrow = true) {
                    FaultContainment.contain("castable abilities", { "Giant Growth" }, { 0 }) { error("listing fault") }
                }
            }
            heard.shouldBeEmpty()
        }
    })
