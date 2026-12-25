package leyline.session.turns

import forge.game.phase.PhaseType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest

/** protocol: Priority.own-combat-spells-only */
class OwnCombatBeginningTest :
    SessionTest({
        fun puzzle(
            permanent: String,
            hand: String = "Shock",
            lands: String = "Mountain;Mountain;Mountain;Swamp;Swamp;Swamp",
        ) = """
            [metadata]
            Name:Own beginning of combat
            Goal:Win
            Turns:4

            [state]
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanhand=$hand
            humanbattlefield=$permanent;$lands
            humangraveyard=Hill Giant
            humanlibrary=Mountain;Mountain;Mountain
            aibattlefield=Forest
            ailibrary=Forest;Forest;Forest
            """.trimIndent()

        session("an instant in hand leads straight to attackers", puzzle = puzzle("Grizzly Bears"), turns = 4) {
            passPriority()

            game().phaseHandler.phase shouldBe PhaseType.COMBAT_DECLARE_ATTACKERS
            allMessages.last().hasDeclareAttackersReq().shouldBeTrue()
        }

        session(
            "a spell limited to combat still pauses first",
            puzzle = puzzle("Grizzly Bears", hand = "Shock;Cauldron Dance"),
            turns = 4,
        ) {
            passPriority()

            game().phaseHandler.phase shouldBe PhaseType.COMBAT_BEGIN
            allMessages.last().hasActionsAvailableReq().shouldBeTrue()
        }

        session("a trigger opens the window and a cancelled spell leaves it open", puzzle = puzzle("Goblin Rabblemaster"), turns = 4) {
            check(passUntil(maxPasses = 3) { human.creaturesInPlay.size == 2 && game().stack.isEmpty }) { "the trigger resolves" }
            assertSoftly {
                game().phaseHandler.phase shouldBe PhaseType.COMBAT_BEGIN
                allMessages.last().hasActionsAvailableReq().shouldBeTrue()
            }

            check(castSpellByName("Shock") && allMessages.last().hasSelectTargetsReq()) { "Shock asks for a target" }
            cancelAction()

            assertSoftly {
                game().phaseHandler.phase shouldBe PhaseType.COMBAT_BEGIN
                allMessages.last().hasActionsAvailableReq().shouldBeTrue()
            }
        }

        session(
            "a card to foretell still pauses first",
            puzzle = puzzle("Grizzly Bears", hand = "Saw It Coming", lands = "Island;Island"),
            turns = 4,
        ) {
            passPriority()

            game().phaseHandler.phase shouldBe PhaseType.COMBAT_BEGIN
            allMessages.last().hasActionsAvailableReq().shouldBeTrue()
        }

        session("an ability to activate still pauses first", puzzle = puzzle("Shivan Dragon"), turns = 4) {
            passPriority()

            game().phaseHandler.phase shouldBe PhaseType.COMBAT_BEGIN
            allMessages.last().hasActionsAvailableReq().shouldBeTrue()
        }
    })
