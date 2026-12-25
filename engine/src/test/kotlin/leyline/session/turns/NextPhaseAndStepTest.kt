package leyline.session.turns

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.gameStateMessages
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.Phase
import wotc.mtgo.gre.external.messaging.Messages.Step

/** protocol: Messages.next-step */
class NextPhaseAndStepTest :
    SessionTest({
        fun name(
            phase: Phase,
            step: Step,
        ): String = (if (step == Step.None_a2cb) phase.name else step.name).substringBefore('_')

        /** Every "now > next" pair the messages state, in order, without repeats in a row. */
        fun List<GREToClientMessage>.directions(turn: Int): List<String> =
            gameStateMessages()
                .map { it.turnInfo }
                .filter { it.turnNumber == turn && it.phase != Phase.None_a549 }
                .map { "${name(it.phase, it.step)} > ${name(it.nextPhase, it.nextStep)}" }
                .fold(emptyList()) { seen, row -> if (seen.lastOrNull() == row) seen else seen + row }

        session("a turn with an attack names each following step", puzzle = PUZZLE, turns = 6) {
            val turn = turn()
            attackWithAll()
            passUntil(maxPasses = 40) { turn() == turn + 2 }.shouldBeTrue()

            assertSoftly {
                allMessages.directions(turn) shouldBe
                    listOf(
                        "Main1 > BeginCombat",
                        "BeginCombat > DeclareAttack",
                        "DeclareAttack > EndCombat",
                        "DeclareAttack > DeclareBlock",
                        "DeclareBlock > CombatDamage",
                        "CombatDamage > EndCombat",
                        "EndCombat > Main2",
                        "Main2 > End",
                        "End > Cleanup",
                    )
                allMessages.directions(turn + 1).take(4) shouldBe
                    listOf("Untap > Upkeep", "Upkeep > Draw", "Draw > Main1", "Main1 > BeginCombat")
            }
        }

        session(
            "first strike puts its own damage step before regular damage",
            puzzle = PUZZLE.replace("Grizzly Bears", "White Knight"),
            turns = 6,
        ) {
            val turn = turn()
            attackWithAll()
            passUntil(maxPasses = 20) { phase() == "MAIN2" }

            allMessages.directions(turn).filter { "Damage" in it } shouldBe
                listOf("DeclareBlock > FirstStrikeDamage", "FirstStrikeDamage > CombatDamage")
        }

        session(
            "an added combat follows the main phase that added it",
            puzzle = PUZZLE.replace("humanhand=Shock", "humanhand=Shock;Relentless Assault"),
            turns = 6,
        ) {
            val turn = turn()
            attackWithAll()
            passUntil(maxPasses = 20) { phase() == "MAIN2" }
            resolveSpell("Relentless Assault").shouldBeTrue()

            allMessages.directions(turn).filter { it.startsWith("Main2") } shouldBe listOf("Main2 > End", "Main2 > BeginCombat")
        }

        session("an extra turn runs in the usual order", puzzle = PUZZLE, turns = 6) {
            val turn = turn()
            game().phaseHandler.addExtraTurn(human)
            passUntil(maxPasses = 40) { turn() == turn + 1 && phase() == "MAIN1" }.shouldBeTrue()

            assertSoftly {
                game().phaseHandler.playerTurn shouldBe human
                allMessages.directions(turn + 1) shouldContain "Upkeep > Draw"
                allMessages.directions(turn + 1).last() shouldBe "Main1 > BeginCombat"
            }
        }
    }) {
    private companion object {
        val PUZZLE =
            """
            [metadata]
            Name:Next phase and step
            Goal:Win
            Turns:6

            [state]
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanhand=Shock
            humanbattlefield=Grizzly Bears;Mountain;Mountain;Mountain;Mountain
            humanlibrary=Mountain;Mountain;Mountain;Mountain
            aibattlefield=Forest
            ailibrary=Forest;Forest;Forest;Forest
            """.trimIndent()

        fun MatchFlowHarness.attackWithAll() {
            passUntil(maxPasses = 5) { allMessages.last().hasDeclareAttackersReq() }.shouldBeTrue()
            declareAttackers(humanBattlefieldCreatures().map { it.first })
        }
    }
}
