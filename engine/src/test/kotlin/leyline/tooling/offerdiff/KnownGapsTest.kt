package leyline.tooling.offerdiff

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import leyline.UnitTag
import leyline.bridge.Affordability
import java.io.File

class KnownGapsTest :
    FunSpec({
        tags(UnitTag)

        val bolt = "Lightning Bolt | Hand | ProjectionDrop | DealDamage | Spell {R}"
        val naiad = "Nimbus Naiad | Hand | ProjectionDrop | PermanentCreature | Spell Bestow {4}{U}"

        test("a run that finds exactly the listed gaps passes") {
            KnownGaps.compare(setOf(bolt, naiad), listOf("# comment", "$bolt #1", "$naiad #contract")).passed shouldBe true
        }

        test("a gap the list does not name fails the run") {
            KnownGaps.compare(setOf(bolt, naiad), listOf("$bolt #1")).unlisted shouldBe listOf(naiad)
        }

        test("a listed gap that no longer reproduces fails the run") {
            val comparison = KnownGaps.compare(setOf(bolt), listOf("$bolt #1", "$naiad #2"))
            assertSoftly {
                comparison.unlisted.shouldBeEmpty()
                comparison.stale shouldBe listOf(KnownGaps.Entry(naiad, "2"))
                comparison.passed shouldBe false
            }
        }

        test("a line without an issue, an unsorted list and a duplicate are malformed") {
            KnownGaps.compare(setOf(bolt, naiad), listOf("$naiad #2", bolt, "$naiad #3")).malformed shouldBe
                listOf("no issue link: $bolt", "gap lines are not sorted", "duplicate gap: $naiad")
        }

        for (file in listOf("known-gaps.txt", "affordability-known-gaps.txt", "payment-known-gaps.txt")) {
            test("the checked-in $file is well formed") {
                val lines = File("../data/offer-diff-pool/$file").readLines()
                KnownGaps.parse(lines).second.shouldBeEmpty()
            }
        }

        test("an affordability disagreement is one line naming its bases") {
            val result =
                CardPoolOfferDiff.AffordabilityResult(
                    "Card",
                    ZoneType.Hand,
                    1,
                    listOf(
                        CardPoolOfferDiff.AffordabilityDisagreement(
                            CardPoolOfferDiff.Disagreement.EstimateOnly,
                            "Spell:Draw {1}",
                            listOf("Forest", "no Island@1"),
                        ),
                    ),
                )
            KnownGaps.of(result) shouldBe setOf("Card | Hand | EstimateOnly | Spell:Draw {1} | Forest, no Island@1")
        }

        test("a payment-parity row that is not an agreement is one line per verdict naming its bases") {
            fun row(
                base: String,
                verdict: CardPoolPaymentParity.Verdict,
                dead: List<String> = emptyList(),
            ) = CardPoolPaymentParity.Row(
                base,
                "Spell:Draw {1}",
                Affordability.Affordable,
                verdict,
                listOf("Forest"),
                listOf("Island"),
                dead,
            )
            val result =
                CardPoolPaymentParity.Result(
                    "Card",
                    ZoneType.Hand,
                    listOf(
                        row("all", CardPoolPaymentParity.Verdict.Differs),
                        row("basics", CardPoolPaymentParity.Verdict.Differs, dead = listOf("Island")),
                        row("signet", CardPoolPaymentParity.Verdict.Agree),
                        row("lotus", CardPoolPaymentParity.Verdict.NeitherPays),
                        row("tomb", CardPoolPaymentParity.Verdict.NoSolution),
                    ),
                )
            assertSoftly {
                KnownGaps.of(result) shouldBe
                    setOf(
                        "Card | Hand | Differs | Spell:Draw {1} | all, basics",
                        "Card | Hand | DeadSource | Spell:Draw {1} | basics",
                        "Card | Hand | NoSolution | Spell:Draw {1} | tomb",
                    )
                // A strict run gates an offer that does not state the payment made, not a dead source.
                KnownGaps.of(result, breaksOnly = true) shouldBe
                    setOf("Card | Hand | Differs | Spell:Draw {1} | all, basics", "Card | Hand | NoSolution | Spell:Draw {1} | tomb")
            }
        }
    })
