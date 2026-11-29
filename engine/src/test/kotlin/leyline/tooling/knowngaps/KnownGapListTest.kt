package leyline.tooling.knowngaps

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import leyline.UnitTag

class KnownGapListTest :
    FunSpec({
        tags(UnitTag)

        val hidden = "HiddenCandidates | A#resolve | choose_cards | SelectNResolution"
        val unmapped = "UnmappedValue | B#resolve | choose_type | StaticSubtypeChoice"
        val misfit = "FamilyMisfit | C#resolve | choose_cards | RevealChoose"

        test("reports observed gaps the list does not name and listed gaps the run did not observe") {
            val list = KnownGapList.parse(listOf("# comment", "", "$hidden #1", "$unmapped #2"))

            val report = list.reconcile(listOf(unmapped, misfit, unmapped))

            assertSoftly {
                list.malformed shouldBe emptyList()
                report.unlisted shouldBe listOf(misfit)
                report.stale shouldBe listOf(hidden)
                report.failed shouldBe true
                list.reconcile(listOf(hidden, unmapped)).failed shouldBe false
            }
        }

        test("a line without an issue, a duplicate or an unsorted line fails the list") {
            assertSoftly {
                KnownGapList.parse(listOf(hidden)).malformed shouldBe listOf("no issue link: $hidden")
                KnownGapList.parse(listOf("$hidden #1", "$hidden #1")).malformed shouldBe listOf("duplicate gap: $hidden")
                KnownGapList.parse(listOf("$unmapped #2", "$hidden #1")).malformed shouldBe listOf("gap lines are not sorted")
                KnownGapList
                    .parse(listOf("$hidden #1"))
                    .reconcile(emptyList())
                    .copy(stale = emptyList())
                    .failed shouldBe false
                KnownGapList.parse(listOf(hidden)).reconcile(listOf(hidden)).failed shouldBe true
            }
        }

        test("a draft lists every observed gap once, sorted, with an unknown issue") {
            KnownGapList.draft(listOf(unmapped, hidden, unmapped)) shouldBe "$hidden #?\n$unmapped #?\n"
        }
    })
