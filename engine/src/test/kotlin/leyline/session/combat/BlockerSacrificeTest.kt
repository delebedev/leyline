package leyline.session.combat

import forge.game.phase.PhaseType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import leyline.testkit.MatchFlowHarness
import leyline.testkit.ScriptedAction
import leyline.testkit.SessionTest
import leyline.testkit.settingsMessage
import wotc.mtgo.gre.external.messaging.Messages.ManaColor
import wotc.mtgo.gre.external.messaging.Messages.SmartStopsSetting

class BlockerSacrificeTest :
    SessionTest({
        val attacks = listOf(ScriptedAction.Attack(listOf("Centaur Courser")), ScriptedAction.PassPriority)

        fun board(permanents: String) =
            """
            ActivePlayer=AI
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=Grizzly Bears;$permanents
            humanlibrary=Forest;Forest;Forest;Forest
            aibattlefield=Centaur Courser
            ailibrary=Mountain;Mountain;Mountain;Mountain
            """.trimIndent()

        fun MatchFlowHarness.block(): Int {
            val blocker = human.battlefield.iid("Grizzly Bears")
            declareBlockers(mapOf(blocker to ai.battlefield.iid("Centaur Courser")))
            return blocker
        }

        for (altar in listOf("Ashnod's Altar", "Phyrexian Altar")) {
            session("the attacker stays blocked after sacrificing to $altar", board(altar), aiScript = attacks, turns = 3) {
                val blocker = block()
                game().phaseHandler.phase shouldBe PhaseType.COMBAT_DECLARE_BLOCKERS
                val color = if (altar == "Phyrexian Altar") ManaColor.Red_afc9 else null
                activateMana(altar, selectedColor = color) shouldBe true
                respondToEffectCost(listOf(blocker))
                human.graveyard.card("Grizzly Bears")
                passUntil { game().phaseHandler.playerTurn == human } shouldBe true
                assertSoftly {
                    human.life shouldBe 20
                    playLand("Forest") shouldBe true
                }
            }
        }

        val wurm = "Engulfing Slagwurm"
        session(
            "sacrifice a blocker before the attacker's trigger destroys it",
            board("Ashnod's Altar").replace("Centaur Courser", wurm),
            aiScript = listOf(ScriptedAction.Attack(listOf(wurm)), ScriptedAction.PassPriority),
            turns = 3,
        ) {
            val blocker = human.battlefield.iid("Grizzly Bears")
            declareBlockers(mapOf(blocker to ai.battlefield.iid(wurm)))
            game()
                .stack
                .peekAbility()
                .hostCard.name shouldBe wurm
            activateMana("Ashnod's Altar") shouldBe true
            respondToEffectCost(listOf(blocker))
            human.graveyard.card("Grizzly Bears")
            passUntil { game().phaseHandler.playerTurn == human } shouldBe true
            human.life shouldBe 20
        }

        session("passing the sacrifice window deals combat damage", board("Ashnod's Altar"), aiScript = attacks, turns = 3) {
            block()
            game().phaseHandler.phase shouldBe PhaseType.COMBAT_DECLARE_BLOCKERS
            passPriority()
            human.graveyard.card("Grizzly Bears")
            playLand("Forest") shouldBe true
        }

        session("smart stops off keeps mana-only combat automatic", board("Ashnod's Altar"), aiScript = attacks, turns = 3) {
            updateSettings(settingsMessage { smartStopsSetting = SmartStopsSetting.Disable_a188 })
            block()
            human.graveyard.card("Grizzly Bears")
            playLand("Forest") shouldBe true
        }

        val saproling = "t:Saproling,P:1,T:1,Types:Creature-Saproling,Color:Green,Keywords:,Image:g_1_1_saproling"
        for (sources in listOf("Forest", "Utopia Mycon;$saproling")) {
            session("ineligible blockers pass silently with $sources", board(sources), aiScript = attacks, turns = 3) {
                block()
                human.graveyard.card("Grizzly Bears")
                playLand("Forest") shouldBe true
            }
        }
    })
