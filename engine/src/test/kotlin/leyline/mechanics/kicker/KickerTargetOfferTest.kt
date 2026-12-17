package leyline.mechanics.kicker

import io.kotest.matchers.collections.shouldHaveSize
import leyline.testkit.BoardTest
import leyline.testkit.BundleBuilderTestSupport
import wotc.mtgo.gre.external.messaging.Messages.ActionType

/**
 * A kicker spell whose kicked mode has different targets than its unkicked mode.
 *
 * Tear Asunder ({1}{G}, kicker {1}{B}): "Exile target artifact or enchantment. If this
 * spell was kicked, exile target nonland permanent instead." The kicker is chosen
 * before targets (CR 601.2b-c), so with no artifact or enchantment on the battlefield
 * the spell can still be cast kicked at a creature.
 */
class KickerTargetOfferTest :
    BoardTest({

        fun board(
            aiBattlefield: String,
            lands: String = "Forest;Forest;Swamp;Swamp",
        ) = """
            [metadata]
            Name:Kicker target offer - Tear Asunder
            Goal:Win
            Turns:5
            Difficulty:Tutorial
            Description:Tear Asunder kicked can exile a creature when no artifact or enchantment exists.

            [state]
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20

            humanhand=Tear Asunder
            humanbattlefield=$lands
            humanlibrary=Forest;Forest;Forest
            aibattlefield=$aiBattlefield
            ailibrary=Mountain;Mountain;Mountain
            """.trimIndent()

        test("Tear Asunder is offered when only a kicked target exists") {
            val (b, _, _) = startPuzzleAtMain1(board("Grizzly Bears"))
            val actions = BundleBuilderTestSupport.buildActions(b)

            actions.actionsList.filter { it.actionType == ActionType.Cast } shouldHaveSize 1
        }

        test("control: Tear Asunder is offered when an artifact is on the battlefield") {
            val (b, _, _) = startPuzzleAtMain1(board("Grizzly Bears;Darksteel Relic"))
            val actions = BundleBuilderTestSupport.buildActions(b)

            actions.actionsList.filter { it.actionType == ActionType.Cast } shouldHaveSize 1
        }

        test("control: Tear Asunder is not offered when only a kicked target exists and the kicker cannot be paid") {
            val (b, _, _) = startPuzzleAtMain1(board("Grizzly Bears", lands = "Forest;Forest;Swamp"))
            val actions = BundleBuilderTestSupport.buildActions(b)

            actions.actionsList.filter { it.actionType == ActionType.Cast } shouldHaveSize 0
        }
    })
