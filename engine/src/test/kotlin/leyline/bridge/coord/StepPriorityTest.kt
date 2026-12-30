package leyline.bridge.coord

import forge.game.phase.PhaseType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import leyline.testkit.ScriptedAction
import leyline.testkit.SessionTest
import wotc.mtgo.gre.external.messaging.Messages.ActionType

class StepPriorityTest :
    SessionTest({
        for ((source, phase) in listOf("Goblin Rabblemaster" to "Main1", "Braids, Arisen Nightmare" to "Main2")) {
            session(
                "remove $source before its trigger reaches the stack",
                puzzle = stepBoard("AI", phase, source),
                aiScript = emptyList(),
                turns = 3,
            ) {
                assertSoftly {
                    game().phaseHandler.phase.nameForScripts shouldBe phase
                    game().stack.isEmpty shouldBe true
                    accumulator.actions!!.actionsList.any {
                        it.actionType == ActionType.Cast && it.instanceId == human.hand.iid("Unsummon")
                    } shouldBe true
                }
                castSpellUntilSelectTargetsReq("Unsummon")
                selectTargets(listOf(ai.battlefield.iid(source)))
                ai.hand.card(source)
                game().phaseHandler.playerTurn shouldBe human
            }
        }

        session(
            "passing before combat leads to the trigger response",
            puzzle = stepBoard("AI", "Main1", "Goblin Rabblemaster"),
            aiScript = emptyList(),
        ) {
            game().phaseHandler.phase shouldBe PhaseType.MAIN1
            passPriority()
            game().phaseHandler.phase shouldBe PhaseType.COMBAT_BEGIN
            game().stack.isEmpty shouldBe false
        }

        session(
            "unpayable removal and a playable cantrip skip the main phase",
            puzzle = stepBoard("AI", "Main1", "Goblin Rabblemaster", "Murder;Opt"),
            aiScript = emptyList(),
        ) {
            game().phaseHandler.phase shouldBe PhaseType.COMBAT_BEGIN
            game().stack.isEmpty shouldBe false
        }

        session(
            "lethal direct damage protects the precombat window",
            puzzle = stepBoard("AI", "Main1", "Goblin Rabblemaster", "Shock", "Mountain"),
            aiScript = emptyList(),
        ) {
            game().phaseHandler.phase shouldBe PhaseType.MAIN1
            game().stack.isEmpty shouldBe true
        }

        for ((hand, battlefield, phase) in listOf(
            Triple("Disfigure", "Swamp", PhaseType.MAIN1),
            Triple("Forest", "Swamp;Prodigal Pyromancer|Id:1;Basilisk Collar|AttachedTo:1", PhaseType.MAIN1),
            Triple("Forest", "Swamp;Prodigal Pyromancer", PhaseType.COMBAT_BEGIN),
        )) {
            session(
                "check lethal removal before combat with $hand and $battlefield",
                puzzle = stepBoard("AI", "Main1", "Goblin Rabblemaster", hand, battlefield),
                aiScript = emptyList(),
            ) {
                game().phaseHandler.phase shouldBe phase
                game().stack.isEmpty shouldBe (phase == PhaseType.MAIN1)
            }
        }

        session(
            "Blazing Torch deals the damage without the equipped creature's deathtouch",
            puzzle = stepBoard("AI", "Main1", "Lord Skitter, Sewer King", "Forest", "Typhoid Rats|Id:1;Blazing Torch|AttachedTo:1"),
            aiScript = emptyList(),
        ) {
            game().phaseHandler.phase shouldBe PhaseType.COMBAT_BEGIN
            game().stack.isEmpty shouldBe false
        }

        session(
            "damage short of lethal skips upkeep against the draw penalty",
            puzzle = stepBoard("AI", "End of Turn", "Sheoldred, the Apocalypse", "Shock", "Mountain"),
            aiScript = emptyList(),
            turns = 3,
        ) {
            passPriority()
            game().phaseHandler.phase shouldBe PhaseType.DRAW
            game().stack.isEmpty shouldBe false
        }

        session(
            "an executable removal spell can only hit a different creature",
            puzzle = stepBoard("AI", "Main1", "Goblin Rabblemaster;Ornithopter", "Smelt", "Mountain"),
            aiScript = emptyList(),
        ) {
            game().phaseHandler.phase shouldBe PhaseType.COMBAT_BEGIN
            game().stack.isEmpty shouldBe false
        }

        for (source in listOf("Sheoldred, the Apocalypse", "Scrawling Crawler", "Razorkin Needlehead")) {
            session(
                "remove $source before the turn draw",
                puzzle = stepBoard("AI", "End of Turn", source),
                aiScript = emptyList(),
                turns = 3,
            ) {
                passPriority()
                game().phaseHandler.phase shouldBe PhaseType.UPKEEP
                castSpellUntilSelectTargetsReq("Unsummon")
                selectTargets(listOf(ai.battlefield.iid(source)))
                assertSoftly {
                    game().phaseHandler.phase shouldBe PhaseType.MAIN1
                    human.hand.card("Forest")
                    human.life shouldBe 20
                }
            }
        }

        session(
            "a normal draw with removal skips upkeep",
            puzzle = stepBoard("AI", "End of Turn", "Grizzly Bears"),
            aiScript = emptyList(),
            turns = 3,
        ) {
            passPriority()
            game().phaseHandler.phase shouldBe PhaseType.MAIN1
            human.hand.card("Forest")
        }

        session(
            "a spell can save a mandatory attacker before declaration",
            puzzle = stepBoard("Human", "Main1", "Grizzly Bears", battlefield = "Island;Juggernaut"),
            turns = 3,
        ) {
            passPriority()
            game().phaseHandler.phase shouldBe PhaseType.COMBAT_BEGIN
            castSpellUntilSelectTargetsReq("Unsummon")
            selectTargets(listOf(human.battlefield.iid("Juggernaut")))
            human.hand.card("Juggernaut")
            game().phaseHandler.phase shouldBe PhaseType.MAIN1
        }

        session(
            "a mandatory attacker and an unrelated instant go straight to declaration",
            puzzle = stepBoard("Human", "Main1", "Grizzly Bears", "Opt", "Island;Juggernaut"),
        ) {
            val before = messageSnapshot()
            passPriority()
            messagesSince(before).count { it.hasDeclareAttackersReq() } shouldBe 1
        }

        session(
            "a returned artifact can activate on our end step",
            puzzle = stepBoard("Human", "Main2", "Island", "Flickerwisp", "Plains;Plains;Plains;Plains;Mind Stone"),
            turns = 3,
        ) {
            castSpellUntilSelectTargetsReq("Flickerwisp")
            selectTargets(listOf(human.battlefield.iid("Mind Stone")))
            assertSoftly {
                game().phaseHandler.playerTurn shouldBe human
                game().phaseHandler.phase shouldBe PhaseType.END_OF_TURN
                accumulator.actions!!.actionsList.any {
                    it.actionType == ActionType.Activate_add3 && it.instanceId == human.battlefield.iid("Mind Stone")
                } shouldBe true
            }
            activateAbility("Mind Stone") shouldBe true
            human.graveyard.card("Mind Stone")
            human.hand.card("Forest")
        }

        session(
            "an artifact already available in the main phase does not reopen the end step",
            puzzle = stepBoard("Human", "Main2", "Island", "Island", "Plains;Mind Stone"),
            turns = 3,
        ) {
            passPriority()
            game().phaseHandler.playerTurn shouldBe ai
        }

        session(
            "after a flashed creature resolves on our end step it can be removed",
            puzzle = stepBoard("Human", "Main2", "Island;Grizzly Bears", aiHand = "Spectral Sailor"),
            aiScript = listOf(ScriptedAction.PassPriority, ScriptedAction.CastSpell("Spectral Sailor")),
            turns = 3,
        ) {
            passPriority()
            game().stack.isEmpty shouldBe false
            passPriority()
            assertSoftly {
                game().phaseHandler.playerTurn shouldBe human
                game().phaseHandler.phase shouldBe PhaseType.END_OF_TURN
                game().stack.isEmpty shouldBe true
            }
            castSpellUntilSelectTargetsReq("Unsummon")
            selectTargets(listOf(ai.battlefield.iid("Spectral Sailor")))
            ai.hand.card("Spectral Sailor")
        }
    })

private fun stepBoard(
    active: String,
    phase: String,
    opponent: String,
    hand: String = "Unsummon",
    battlefield: String = "Island",
    aiHand: String = "Mountain",
): String =
    """
    ActivePlayer=$active
    ActivePhase=$phase
    HumanLife=20
    AILife=20
    humanhand=$hand
    humanbattlefield=$battlefield
    humanlibrary=Forest;Plains;Mountain;Swamp
    aihand=$aiHand
    aibattlefield=$opponent
    ailibrary=Mountain;Island;Mountain
    """.trimIndent()
