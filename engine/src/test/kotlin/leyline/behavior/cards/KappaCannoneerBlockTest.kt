package leyline.behavior.cards

import forge.game.card.CounterEnumType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import leyline.testkit.MatchFlowHarness
import leyline.testkit.ScriptedAction
import leyline.testkit.SessionTest
import leyline.testkit.detailInt
import leyline.testkit.persistentAnnotationsOfType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

/**
 * Kappa Cannoneer attacks through its own "can't be blocked this turn", Unstoppable Plan untaps it in the
 * end step, and the opponent's commander attacks next turn. Kappa may block unless the attacker is a
 * Ring-bearer with less power: "can't be blocked by creatures with greater power".
 */
class KappaCannoneerBlockTest :
    SessionTest({
        fun puzzle(ringBearer: Boolean) =
            """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=40
            AILife=40
            removesummoningsickness=true
            humanhand=Ornithopter;Ornithopter
            humanbattlefield=Kappa Cannoneer|Counters:P1P1=3;Unstoppable Plan;Memnite;Island
            humanlibrary=Island;Island;Island
            aibattlefield=Vivi Ornitier|IsCommander|Counters:P1P1=6${if (ringBearer) "|IsRingBearer" else ""};Island
            ailibrary=Island;Island;Island
            ${if (ringBearer) "ainumringtemptedyou=1" else ""}
            """.trimIndent()

        fun MatchFlowHarness.attackUntapAndAwaitBlockers(): List<Int> {
            val kappa = human.battlefield.card("Kappa Cannoneer")
            repeat(2) {
                castSpellByName("Ornithopter").shouldBeTrue()
                passUntilResolved()
            }
            kappa.getCounters(CounterEnumType.P1P1) shouldBe 5
            passUntil { phase() == "COMBAT_DECLARE_ATTACKERS" }.shouldBeTrue()
            declareAttackers(listOf(human.battlefield.iid("Kappa Cannoneer")))
            passUntil(maxPasses = 40) { pendingPrompt()?.hasDeclareBlockersReq() == true }.shouldBeTrue()
            assertSoftly {
                turn() shouldBe 2
                ai.life shouldBe 31
                kappa.isTapped.shouldBeFalse()
            }
            return pendingPrompt()!!.declareBlockersReq.blockersList.map { it.blockerInstanceId }
        }

        session(
            "Kappa Cannoneer untapped in its end step after attacking unblockably can block next turn",
            puzzle = puzzle(ringBearer = false),
            turns = 3,
            aiScript = listOf(ScriptedAction.Attack(listOf("Vivi Ornitier"))),
        ) {
            val blockers = attackUntapAndAwaitBlockers()
            assertSoftly {
                blockers.count { it == human.battlefield.iid("Kappa Cannoneer") } shouldBe 1
                blockers shouldContain human.battlefield.iid("Memnite")
            }
        }

        session(
            "a Ring-bearer can't be blocked by Kappa Cannoneer with greater power, and the bearer is shown",
            puzzle = puzzle(ringBearer = true),
            turns = 3,
            aiScript = listOf(ScriptedAction.Attack(listOf("Vivi Ornitier"))),
        ) {
            val blockers = attackUntapAndAwaitBlockers()
            val bearer =
                allMessages
                    .persistentAnnotationsOfType(AnnotationType.Designation)
                    .last { it.detailInt("DesignationType") == 14 }
            assertSoftly {
                blockers shouldNotContain human.battlefield.iid("Kappa Cannoneer")
                blockers shouldContain human.battlefield.iid("Memnite")
                bearer.affectedIdsList shouldBe listOf(ai.battlefield.iid("Vivi Ornitier"))
            }
        }
    })
