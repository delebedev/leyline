package leyline.session.costs

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import leyline.game.generator.PuzzleSource
import leyline.testkit.SessionTest
import leyline.testkit.SessionTest.Companion.OPPONENT_SEAT
import leyline.testkit.after
import leyline.testkit.annotationsOfType
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

/** Which permanents automatic payment taps for a spell's generic cost, and when floated mana pays it instead. */
class AutomaticManaPaymentTest :
    SessionTest({
        val requiredTomb = PuzzleSource.definitionFromResource("data/puzzles/required-multi-mana-generic-payment.pzl").content

        session(
            "a required two-mana land pays a generic cost with one other land and no floating mana",
            puzzle = requiredTomb,
            fullControl = true,
        ) {
            castSpellByName("Dragon's Hoard").shouldBeTrue()
            passUntilResolved()

            assertSoftly {
                human.battlefield.card("Dragon's Hoard")
                human.battlefield.card("Ancient Tomb").isTapped shouldBe true
                human.getZone(ZoneType.Battlefield).cards.count { it.isLand && it.isTapped } shouldBe 2
                human.manaPool.totalMana() shouldBe 0
                human.life shouldBe 18
            }
        }

        session(
            "a required two-mana land keeps the only source of a colour a held card needs",
            puzzle = requiredTomb.replace("humanhand=Dragon's Hoard", "humanhand=Dragon's Hoard;Shock"),
            fullControl = true,
        ) {
            castSpellByName("Dragon's Hoard").shouldBeTrue()
            passUntilResolved()

            assertSoftly {
                human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .filter { it.isTapped }
                    .map { it.name } shouldContainExactlyInAnyOrder listOf("Terrain Generator", "Ancient Tomb")
                human.manaPool.totalMana() shouldBe 0
            }
        }

        session(
            "one activation of a three-mana chosen-colour source pays a two-mana spell",
            puzzle = PuzzleSource.definitionFromResource("data/puzzles/chosen-color-multi-mana-payment.pzl").content,
            fullControl = true,
        ) {
            val strike =
                accumulator.actions!!.actionsList.single {
                    it.actionType == ActionType.Cast && it.instanceId == human.hand.iid("Lightning Strike")
                }
            strike.autoTapSolution.autoTapActionsList
                .single()
                .instanceId shouldBe human.battlefield.iid("Gilded Lotus")
            castSpellByName("Lightning Strike").shouldBeTrue()
            selectTargets(listOf(OPPONENT_SEAT))
            passUntil { isGameOver() }.shouldBeTrue()

            assertSoftly {
                human.hasWon().shouldBeTrue()
                human.battlefield.card("Gilded Lotus").isTapped shouldBe true
            }
        }

        // Foundry Inspector makes Hedron Archive cost {3}; Azorius Signet needs {1} from another source before it can add {W}{U}.
        val inertMox = PuzzleSource.definitionFromResource("data/puzzles/inert-reflected-mana-signet-payment.pzl").content

        session(
            "mana the player floated first pays a cost beside a source that can produce nothing",
            puzzle = inertMox,
            fullControl = true,
        ) {
            check(activateMana("Raffine's Tower")) { "Raffine's Tower has no mana activation offered" }
            check(activateMana("Azorius Signet")) { "Azorius Signet has no mana activation offered" }
            check(activateMana("Talisman of Hierarchy")) { "Talisman of Hierarchy has no mana activation offered" }
            check(castSpellByName("Hedron Archive")) { "Hedron Archive is not in hand" }
            passUntilResolved()

            assertSoftly {
                human.battlefield.card("Hedron Archive")
                human.battlefield.card("Mox Amber").isTapped shouldBe false
                human.manaPool.totalMana() shouldBe 0
            }
        }

        session(
            "a mana source that can produce nothing does not stop automatic payment",
            puzzle = inertMox,
            fullControl = true,
        ) {
            castSpellByName("Hedron Archive").shouldBeTrue()
            passUntilResolved()

            assertSoftly {
                human.battlefield.card("Hedron Archive")
                human.battlefield.card("Mox Amber").isTapped shouldBe false
                human.manaPool.totalMana() shouldBe 0
            }
        }

        val sculptingSteel = PuzzleSource.definitionFromResource("data/puzzles/sculpting-steel-copy.pzl").content

        session("a commander-colour source with no commander is not tapped", puzzle = sculptingSteel) {
            castSpellByName("Sculpting Steel").shouldBeTrue()

            assertSoftly {
                human.battlefield.card("Arcane Signet").isTapped shouldBe false
                human.manaPool.totalMana() shouldBe 0
            }
        }

        session("floated mana pays without a second activation of its source", puzzle = sculptingSteel) {
            val solRingIid = human.battlefield.iid("Sol Ring")
            activateMana("Sol Ring").shouldBeTrue()
            val messages = after { castSpellByName("Sculpting Steel").shouldBeTrue() }.messages
            val solRingRows = { type: AnnotationType -> messages.annotationsOfType(type).filter { it.affectorId == solRingIid } }

            assertSoftly {
                solRingRows(AnnotationType.ManaPaid).size shouldBe 2
                solRingRows(AnnotationType.AbilityInstanceCreated).size shouldBe 0
                solRingRows(AnnotationType.AbilityInstanceDeleted).size shouldBe 0
                messages.annotationsOfType(AnnotationType.TappedUntappedPermanent).count { solRingIid in it.affectedIdsList } shouldBe 0
                human.battlefield.card("Arcane Signet").isTapped shouldBe false
                human.manaPool.totalMana() shouldBe 0
            }
        }
    })
