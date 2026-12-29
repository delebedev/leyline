package leyline.behavior.cards

import forge.game.card.CounterEnumType
import forge.game.phase.PhaseType
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeInRange
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import leyline.game.codes.DetailKeys
import leyline.testkit.SessionTest
import leyline.testkit.detail
import leyline.testkit.detailInt
import leyline.testkit.detailString
import leyline.tooling.headless.MatchFlowHarness
import leyline.tooling.headless.ScriptedAction
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

/**
 * A chosen number reaches the player as a `number` `ChoiceResult` row, whoever chose it; a
 * number chosen at random as a row with no domain, `Choice_Options` 1 and sentiment 5.
 */
class NumberChoiceResultTest :
    SessionTest({
        fun MatchFlowHarness.choiceRows(): List<AnnotationInfo> =
            allMessages
                .filter { it.hasGameStateMessage() }
                .flatMap { it.gameStateMessage.annotationsList }
                .filter { AnnotationType.ChoiceResult in it.typeList }

        fun aiCasts(
            spell: String,
            lands: String,
        ) = """
            ActivePlayer=AI
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=Serra Angel;Grizzly Bears
            humanlibrary=Mountain;Mountain;Mountain
            aihand=$spell
            aibattlefield=$lands
            ailibrary=Forest;Forest;Forest
            """.trimIndent()

        // protocol: ChoiceResult.number-domain, ChoiceResult.chooser-seat
        session(
            "the opponent's Expel the Interlopers number is one number row",
            turns = 3,
            puzzle = aiCasts("Expel the Interlopers", "Plains;Plains;Plains;Plains;Plains"),
        ) {
            // The AI's own controller chooses, so the AI plays without a script.
            passUntil { ai.getZone(ZoneType.Graveyard).cards.any { it.name == "Expel the Interlopers" } && game().stack.isEmpty }
            val rows = choiceRows()
            rows shouldHaveSize 1
            assertSoftly {
                rows.single().affectedIdsList shouldBe listOf(2)
                rows.single().detailString(DetailKeys.CHOICE_DOMAIN) shouldBe "number"
                rows.single().detailInt(DetailKeys.CHOICE_VALUE) shouldBeInRange 0..10
                rows.single().detailInt(DetailKeys.CHOICE_SENTIMENT) shouldBe 2
            }
        }

        // An amount of mana to pay (ChooseAnyNumber) gets no row, whoever pays.
        for ((payer, active, battlefield) in listOf(
            Triple("the opponent's", "Human", "aibattlefield=Island;Grizzly Bears|Id:201;Errant Minion|Id:202|AttachedTo:201"),
            Triple("the player's own", "AI", "humanbattlefield=Island;Grizzly Bears|Id:201;Errant Minion|Id:202|AttachedTo:201"),
        )) {
            session(
                "$payer Errant Minion payment is an amount to pay and has no row",
                turns = 3,
                puzzle =
                    """
                    ActivePlayer=$active
                    ActivePhase=Main2
                    HumanLife=20
                    AILife=20
                    humanlibrary=Mountain;Mountain;Mountain
                    $battlefield
                    ailibrary=Forest;Forest;Forest
                    """.trimIndent(),
            ) {
                nextNumericInput(1)
                passUntil { game().phaseHandler.turn == 2 && game().phaseHandler.phase.isAfter(PhaseType.UPKEEP) && game().stack.isEmpty }
                (human.life + ai.life) shouldBeLessThan 40
                choiceRows().shouldBeEmpty()
            }
        }

        // An amount of energy to pay is chosen as a plain number but is an amount to pay: no row.
        session(
            "the player's own Harnessed Lightning energy payment has no row",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Harnessed Lightning
                humanbattlefield=Mountain;Mountain
                humanlibrary=Mountain;Mountain;Mountain
                aibattlefield=Grizzly Bears
                ailibrary=Forest;Forest;Forest
                """.trimIndent(),
        ) {
            nextNumericInput(2)
            castSpellByName("Harnessed Lightning") shouldBe true
            selectTargets(listOf(instanceIdOf("Grizzly Bears", ai)))
            passUntilResolved()
            assertSoftly {
                human.getCounters(CounterEnumType.ENERGY) shouldBe 1
                ai.getZone(ZoneType.Graveyard).cards.map { it.name } shouldBe listOf("Grizzly Bears")
                choiceRows().shouldBeEmpty()
            }
        }

        session(
            "the opponent's Galvanic Discharge energy payment has no row",
            turns = 3,
            puzzle = aiCasts("Galvanic Discharge", "Mountain"),
        ) {
            passUntil { ai.getZone(ZoneType.Graveyard).cards.any { it.name == "Galvanic Discharge" } && game().stack.isEmpty }
            ai.getCounters(CounterEnumType.ENERGY) shouldBeLessThan 3
            choiceRows().shouldBeEmpty()
        }

        session(
            "the player's own Talion number is one number row",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanhand=Talion, the Kindly Lord
                humanbattlefield=Island;Swamp;Island;Swamp
                humanlibrary=Mountain;Mountain;Mountain
                ailibrary=Forest;Forest;Forest
                """.trimIndent(),
        ) {
            nextNumericInput(7)
            castSpellByName("Talion, the Kindly Lord") shouldBe true
            passUntilResolved()
            val rows = choiceRows()
            rows shouldHaveSize 1
            assertSoftly {
                rows.single().affectorId shouldBe instanceIdOf("Talion, the Kindly Lord", human)
                rows.single().affectedIdsList shouldBe listOf(1)
                rows.single().detailString(DetailKeys.CHOICE_DOMAIN) shouldBe "number"
                rows.single().detailInt(DetailKeys.CHOICE_VALUE) shouldBe 7
            }
        }

        // protocol: ChoiceResult.random-number
        session(
            "the opponent's random Haktos number is one row with no domain",
            turns = 3,
            puzzle = aiCasts("Haktos the Unscarred", "Mountain;Mountain;Plains;Plains"),
            aiScript = listOf(ScriptedAction.CastSpell("Haktos the Unscarred")),
        ) {
            passUntil { ai.getZone(ZoneType.Battlefield).cards.any { it.name == "Haktos the Unscarred" } && game().stack.isEmpty }
            val haktos = ai.getZone(ZoneType.Battlefield).cards.single { it.name == "Haktos the Unscarred" }
            val rows = choiceRows()
            rows shouldHaveSize 1
            assertSoftly {
                rows.single().affectorId shouldBe instanceIdOf("Haktos the Unscarred", ai)
                rows.single().affectedIdsList shouldBe listOf(2)
                rows.single().detail(DetailKeys.CHOICE_DOMAIN) shouldBe null
                rows.single().detailInt(DetailKeys.CHOICE_VALUE) shouldBe haktos.chosenNumber
                rows.single().detailInt(DetailKeys.CHOICE_OPTIONS) shouldBe 1
                rows.single().detailInt(DetailKeys.CHOICE_SENTIMENT) shouldBe 5
            }
        }

        session(
            "Goblin Game resolves with an opponent at 1 life and the match goes on",
            puzzle =
                """
                [metadata]
                Name:Goblin Game at one life
                Players:3
                Goal:Win
                Turns:3

                [state]
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=1
                p2life=20
                humanhand=Goblin Game
                humanbattlefield=Mountain;Mountain;Mountain;Mountain;Mountain;Mountain;Mountain
                humanlibrary=Mountain;Mountain;Mountain
                ailibrary=Forest;Forest;Forest
                p2library=Forest;Forest;Forest
                """.trimIndent(),
        ) {
            nextNumericInput(3)
            castSpellByName("Goblin Game") shouldBe true
            passUntilResolved()

            // Both opponents can only hide one item, so both are fewest.
            assertSoftly {
                game().registeredPlayers.map { it.life } shouldBe listOf(17, 0, 9)
                game().registeredPlayers[1].hasLost() shouldBe true
                game().isGameOver shouldBe false
            }
        }
    })
