package leyline.tooling.offerdiff

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import java.io.File

class KnownGapsTest :
    FunSpec({
        tags(UnitTag)

        val bolt = "Lightning Bolt | Hand | ProjectionDrop | DealDamage | Spell {R}"
        val naiad = "Nimbus Naiad | Hand | ProjectionDrop | PermanentCreature | Spell Bestow {4}{U}"

        test("a run that finds exactly the listed gaps passes") {
            KnownGaps.compare(setOf(bolt, naiad), listOf("# comment", "$bolt #1", "$naiad #2")).passed shouldBe true
        }

        test("a gap the list does not name fails the run") {
            KnownGaps.compare(setOf(bolt, naiad), listOf("$bolt #1")).unlisted shouldBe listOf(naiad)
        }

        test("a listed gap that no longer reproduces fails the run") {
            val comparison = KnownGaps.compare(setOf(bolt), listOf("$bolt #1", "$naiad #2"))
            assertSoftly {
                comparison.unlisted.shouldBeEmpty()
                comparison.stale shouldBe listOf(KnownGaps.Entry(naiad, 2))
                comparison.passed shouldBe false
            }
        }

        test("a line without an issue, an unsorted list and a duplicate are malformed") {
            KnownGaps.compare(setOf(bolt, naiad), listOf("$naiad #2", bolt, "$naiad #3")).malformed shouldBe
                listOf("no issue link: $bolt", "gap lines are not sorted", "duplicate gap: $naiad")
        }

        test("the checked-in known gaps are well formed") {
            val lines = File("../data/offer-diff-pool/known-gaps.txt").readLines()
            KnownGaps.parse(lines).second.shouldBeEmpty()
        }
    })
