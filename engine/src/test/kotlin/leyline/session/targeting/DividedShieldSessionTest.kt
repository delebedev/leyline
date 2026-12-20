package leyline.session.targeting

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import leyline.game.mapping.PromptIds
import leyline.testkit.SessionTest
import wotc.mtgo.gre.external.messaging.Messages.AllowCancel

/** The player divides a prevention amount among several recipients (CR 615.7). */
class DividedShieldSessionTest :
    SessionTest({
        session(
            "a redirection shield over damage dealt to several recipients at once is divided by its controller",
            puzzleFile = "data/puzzles/distribution-harms-way-shield.pzl",
        ) {
            val pestilence = human.battlefield.iid("Pestilence")
            val bears = human.battlefield.iid("Grizzly Bears")
            val elves = human.battlefield.iid("Llanowar Elves")

            castSpellByName("Harm's Way") shouldBe true
            selectTargets(listOf(2))
            selectTargets(listOf(pestilence))
            val harmsWay = human.graveyard.iid("Harm's Way")

            activateAbility("Pestilence") shouldBe true
            val request = allMessages.last { it.hasDistributionReq() }
            assertSoftly {
                request.prompt.promptId shouldBe PromptIds.DISTRIBUTE_DAMAGE
                request.prompt.parametersList.map { it.numberValue } shouldBe listOf(harmsWay)
                request.distributionReq.targetIdsList shouldContainExactly listOf(1, bears, elves)
                request.distributionReq.minAmount shouldBe 2
                request.distributionReq.maxAmount shouldBe 2
                request.distributionReq.minPerTarget shouldBe 0
                request.allowCancel shouldBe AllowCancel.No_a526
            }

            // Save both creatures and take Pestilence's damage; an even split would let one creature die.
            respondToDistribution(listOf(1 to 0, bears to 1, elves to 1))

            assertSoftly {
                human.getCardsIn(ZoneType.Battlefield).map { it.name } shouldContainExactlyInAnyOrder
                    listOf("Pestilence", "Grizzly Bears", "Llanowar Elves", "Plains", "Swamp")
                human.life shouldBe 19
                ai.life shouldBe 17
            }
        }

        session(
            "a shield share is capped at the damage its recipient takes",
            puzzleFile = "data/puzzles/distribution-harms-way-shield.pzl",
        ) {
            val pestilence = human.battlefield.iid("Pestilence")
            val bears = human.battlefield.iid("Grizzly Bears")
            val elves = human.battlefield.iid("Llanowar Elves")
            castSpellByName("Harm's Way") shouldBe true
            selectTargets(listOf(2))
            selectTargets(listOf(pestilence))
            activateAbility("Pestilence") shouldBe true

            // Grizzly Bears takes 1 damage, so a 2-point share would waste a point of the shield.
            runCatching { respondToDistribution(listOf(1 to 0, bears to 2, elves to 0)) }
            pendingPrompt().shouldNotBeNull().hasDistributionReq() shouldBe true

            // Shield the player and Grizzly Bears; Llanowar Elves dies.
            respondToDistribution(listOf(1 to 1, bears to 1, elves to 0))
            assertSoftly {
                human.getCardsIn(ZoneType.Graveyard).map { it.name } shouldContainExactlyInAnyOrder
                    listOf("Harm's Way", "Llanowar Elves")
                human.life shouldBe 20
                ai.life shouldBe 17
            }
        }

        session(
            "prevention divided among targets while casting is divided by the caster",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Upkeep
                HumanLife=20
                AILife=20

                humanhand=Remedy;Pyroclasm
                humanbattlefield=Grizzly Bears;Llanowar Elves;Plains;Plains;Plains;Mountain;Mountain;Mountain
                humanlibrary=Plains;Plains;Plains
                ailibrary=Island;Island;Island
                """,
        ) {
            val bears = human.battlefield.iid("Grizzly Bears")
            val elves = human.battlefield.iid("Llanowar Elves")

            castSpellByName("Remedy") shouldBe true
            selectTargets(listOf(bears, elves))
            val request = allMessages.last { it.hasDistributionReq() }
            assertSoftly {
                request.prompt.promptId shouldBe PromptIds.DISTRIBUTE_DAMAGE
                request.distributionReq.targetIdsList.toSet() shouldBe setOf(bears, elves)
                request.distributionReq.minAmount shouldBe 5
                request.distributionReq.minPerTarget shouldBe 1
            }
            respondToDistribution(listOf(bears to 4, elves to 1))
            passUntilResolved()

            // Later this turn Pyroclasm deals 2 to each creature.
            advanceToMain1()
            castSpellByName("Pyroclasm") shouldBe true
            passUntilResolved()
            // Each creature's damage meets both shields; the order the player applies them in is asked.
            repeat(2) {
                pendingPrompt()?.takeIf { it.hasSelectNReq() }?.let { respondToSelectN(listOf(it.selectNReq.idsList.first())) }
                passUntilResolved()
            }

            // Bears' 4 shield saves it, Elves' 1 does not. An even 3/2 split saves both.
            human.getCardsIn(ZoneType.Graveyard).map { it.name } shouldContainExactlyInAnyOrder
                listOf("Remedy", "Pyroclasm", "Llanowar Elves")
            human.getCardsIn(ZoneType.Battlefield).map { it.name }.filter { it != "Plains" && it != "Mountain" } shouldContainExactly
                listOf("Grizzly Bears")
        }
    })
