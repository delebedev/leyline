package leyline.behavior.cards

import forge.game.card.CounterEnumType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import leyline.testkit.allPersistentAnnotations
import wotc.mtgo.gre.external.messaging.Messages.*
import forge.game.zone.ZoneType as ForgeZoneType

/**
 * A copied divide-as-you-choose spell keeps its division when its controller
 * picks new targets for the copy.
 */
class CopiedDividedSpellRetargetTest :
    SessionTest({
        session(
            "copy of an X counter distribution resolves on its new target",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Elusive Otter
                humanbattlefield=Unbound Flourishing;Grizzly Bears;Runeclaw Bear;Forest;Forest;Forest
                humanlibrary=Forest
                ailibrary=Mountain
                """,
        ) {
            val bears = human.battlefield.card("Grizzly Bears")
            val runeclaw = human.battlefield.card("Runeclaw Bear")
            val otterIid = human.hand.iid("Elusive Otter")
            val adventure =
                allMessages
                    .last { it.hasActionsAvailableReq() }
                    .actionsAvailableReq.actionsList
                    .single { it.actionType == ActionType.CastAdventure && it.instanceId == otterIid }

            nextNumericInput(2)
            submitAction(adventure)
            selectTargets(listOf(human.battlefield.iid("Grizzly Bears")))
            respondToDistribution(listOf(human.battlefield.iid("Grizzly Bears") to 2))

            // Unbound Flourishing copies the spell; the copy moves to the other creature.
            passUntil(maxPasses = 10) { allMessages.lastOrNull()?.hasSelectTargetsReq() == true }
            selectTargets(listOf(human.battlefield.iid("Runeclaw Bear")))
            passUntil(maxPasses = 10) { game().stack.isEmpty }

            assertSoftly {
                game().isGameOver shouldBe false
                bears.getCounters(CounterEnumType.P1P1) shouldBe 2
                runeclaw.getCounters(CounterEnumType.P1P1) shouldBe 2
                human.getZone(ForgeZoneType.Exile).cards.any { it.name == "Elusive Otter" } shouldBe true
                allMessages.allPersistentAnnotations().none { AnnotationType.CopiedObject in it.typeList } shouldBe true
            }
        }

        session(
            "copy carries each divided amount to its new targets",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Elusive Otter
                humanbattlefield=Unbound Flourishing;Grizzly Bears;Runeclaw Bear;Savannah Lions;Forest;Forest;Forest
                humanlibrary=Forest
                ailibrary=Mountain
                """,
        ) {
            val bears = human.battlefield.card("Grizzly Bears")
            val runeclaw = human.battlefield.card("Runeclaw Bear")
            val lions = human.battlefield.card("Savannah Lions")
            val otterIid = human.hand.iid("Elusive Otter")
            val adventure =
                allMessages
                    .last { it.hasActionsAvailableReq() }
                    .actionsAvailableReq.actionsList
                    .single { it.actionType == ActionType.CastAdventure && it.instanceId == otterIid }

            nextNumericInput(2)
            submitAction(adventure)
            selectTargets(listOf(human.battlefield.iid("Grizzly Bears"), human.battlefield.iid("Runeclaw Bear")))
            respondToDistribution(listOf(human.battlefield.iid("Grizzly Bears") to 1, human.battlefield.iid("Runeclaw Bear") to 1))

            passUntil(maxPasses = 10) { allMessages.lastOrNull()?.hasSelectTargetsReq() == true }
            selectTargets(listOf(human.battlefield.iid("Runeclaw Bear"), human.battlefield.iid("Savannah Lions")))
            passUntil(maxPasses = 10) { game().stack.isEmpty }

            assertSoftly {
                game().isGameOver shouldBe false
                bears.getCounters(CounterEnumType.P1P1) shouldBe 1
                runeclaw.getCounters(CounterEnumType.P1P1) shouldBe 2
                lions.getCounters(CounterEnumType.P1P1) shouldBe 1
            }
        }

        // Original split: Grizzly Bears 2, Runeclaw Bear 1. A kept target keeps its own amount.
        listOf(
            listOf("Savannah Lions", "Grizzly Bears") to mapOf("Grizzly Bears" to 4, "Runeclaw Bear" to 1, "Savannah Lions" to 1),
            listOf("Runeclaw Bear", "Savannah Lions") to mapOf("Grizzly Bears" to 2, "Runeclaw Bear" to 2, "Savannah Lions" to 2),
        ).forEach { (copyTargets, expected) ->
            session(
                "kept target keeps its own amount of an unequal split: copy targets $copyTargets",
                puzzle = """
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20

                    humanhand=Elusive Otter
                    humanbattlefield=Unbound Flourishing;Grizzly Bears;Runeclaw Bear;Savannah Lions;Forest;Forest;Forest;Forest
                    humanlibrary=Forest
                    ailibrary=Mountain
                    """,
            ) {
                val creatures = expected.keys.associateWith { human.battlefield.card(it) }
                val otterIid = human.hand.iid("Elusive Otter")
                val adventure =
                    allMessages
                        .last { it.hasActionsAvailableReq() }
                        .actionsAvailableReq.actionsList
                        .single { it.actionType == ActionType.CastAdventure && it.instanceId == otterIid }

                nextNumericInput(3)
                submitAction(adventure)
                val bearsIid = human.battlefield.iid("Grizzly Bears")
                val runeclawIid = human.battlefield.iid("Runeclaw Bear")
                selectTargets(listOf(bearsIid, runeclawIid))
                respondToDistribution(listOf(bearsIid to 2, runeclawIid to 1))

                passUntil(maxPasses = 10) { allMessages.lastOrNull()?.hasSelectTargetsReq() == true }
                selectTargets(copyTargets.map { human.battlefield.iid(it) })
                passUntil(maxPasses = 10) { game().stack.isEmpty }

                assertSoftly {
                    game().isGameOver shouldBe false
                    expected.forEach { (name, counters) ->
                        creatures.getValue(name).getCounters(CounterEnumType.P1P1) shouldBe counters
                    }
                }
            }
        }

        session(
            "a copy's new targets must number the original's; a short submission is refused and asked again",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Forked Bolt
                humanbattlefield=Double Vision;Mountain
                aibattlefield=Savannah Lions;Coral Merfolk;Llanowar Elves
                humanlibrary=Mountain;Mountain
                ailibrary=Island;Island
                """,
        ) {
            val lions = ai.battlefield.iid("Savannah Lions")
            val merfolk = ai.battlefield.iid("Coral Merfolk")
            val elves = ai.battlefield.iid("Llanowar Elves")
            castSpellByName("Forked Bolt") shouldBe true
            selectTargets(listOf(lions, merfolk))
            respondToDistribution(listOf(lions to 1, merfolk to 1))

            // Double Vision copies the 1 and 1 split; the copy's retarget request names both targets.
            val retarget = pendingPrompt().shouldNotBeNull()
            retarget.selectTargetsReq.targetsList.single().let {
                it.minTargets shouldBe 2
                it.maxTargets shouldBe 2
            }
            selectTargetsIterative(listOf(elves))
            runCatching { submitTargets() }
            val refusal = allMessages.last { it.type == GREMessageType.IllegalRequest }
            refusal.prompt.parametersList
                .single()
                .numberValue shouldBe FailureReason.InvalidOptionSelection.number
            pendingPrompt().shouldNotBeNull().hasSelectTargetsReq() shouldBe true

            selectTargets(listOf(elves, 2))
            passUntil(maxPasses = 10) { game().stack.isEmpty }

            ai.getCardsIn(ForgeZoneType.Graveyard).map { it.name }.toSet() shouldBe
                setOf("Savannah Lions", "Coral Merfolk", "Llanowar Elves")
            ai.life shouldBe 19
        }

        session(
            "the player chooses which carried amount each new target of a copy takes",
            puzzle = """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humanhand=Arc Lightning
                humanbattlefield=Double Vision;Mountain;Mountain;Mountain
                aibattlefield=Savannah Lions;Coral Merfolk;Llanowar Elves;Grizzly Bears
                humanlibrary=Mountain;Mountain
                ailibrary=Island;Island
                """,
        ) {
            val lions = ai.battlefield.iid("Savannah Lions")
            val merfolk = ai.battlefield.iid("Coral Merfolk")
            val elves = ai.battlefield.iid("Llanowar Elves")
            val bears = ai.battlefield.iid("Grizzly Bears")
            castSpellByName("Arc Lightning") shouldBe true
            selectTargets(listOf(lions, merfolk))
            respondToDistribution(listOf(lions to 2, merfolk to 1))

            selectTargets(listOf(bears, elves))
            // Grizzly Bears, selected first, is asked which carried amount it takes; it takes 1 and survives.
            val choice = pendingPrompt().shouldNotBeNull()
            val offered =
                choice.selectNReq.prompt.parametersList
                    .map { it.stringValue }
            offered shouldBe listOf("2", "1")
            respondToSelectN(listOf(choice.selectNReq.idsList[offered.indexOf("1")]))
            passUntil(maxPasses = 10) { game().stack.isEmpty }

            ai.getCardsIn(ForgeZoneType.Battlefield).map { it.name } shouldBe listOf("Grizzly Bears")
            ai.getCardsIn(ForgeZoneType.Graveyard).map { it.name }.toSet() shouldBe
                setOf("Savannah Lions", "Coral Merfolk", "Llanowar Elves")
        }

        session(
            "the default carried-amount answer keeps the selection-order split",
            puzzleFile = "data/puzzles/copy-divided-retarget-amounts.pzl",
        ) {
            val lions = ai.battlefield.iid("Savannah Lions")
            val merfolk = ai.battlefield.iid("Coral Merfolk")
            val bears = ai.battlefield.iid("Grizzly Bears")
            val giant = ai.battlefield.iid("Hill Giant")
            castSpellByName("Arc Lightning") shouldBe true
            selectTargets(listOf(lions, merfolk))
            respondToDistribution(listOf(lions to 2, merfolk to 1))
            selectTargets(listOf(bears, giant))

            // The first option, which default and timeout answers take, gives Grizzly Bears the first carried amount.
            val choice = pendingPrompt().shouldNotBeNull()
            respondToSelectN(listOf(choice.selectNReq.idsList.first()))
            passUntil(maxPasses = 10) { game().stack.isEmpty }

            ai.getCardsIn(ForgeZoneType.Battlefield).map { it.name } shouldBe listOf("Hill Giant")
            ai.getCardsIn(ForgeZoneType.Graveyard).map { it.name }.toSet() shouldBe
                setOf("Savannah Lions", "Coral Merfolk", "Grizzly Bears")
        }
    })
