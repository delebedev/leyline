package leyline.mechanics.dieroll

import com.google.common.eventbus.Subscribe
import forge.game.event.GameEventDieResult
import forge.game.player.PlayerView
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.shouldBe
import leyline.game.codes.DetailKeys
import leyline.testkit.SessionTest
import leyline.testkit.annotation
import leyline.testkit.detailInt
import leyline.testkit.detailString
import leyline.tooling.headless.MatchFlowHarness
import wotc.mtgo.gre.external.messaging.Messages.AnnotationInfo
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

/** Records every die Forge reports, in order. */
private class DieRecorder {
    val dice = mutableListOf<GameEventDieResult>()

    @Subscribe
    fun receive(event: GameEventDieResult) {
        dice += event
    }
}

/** Each die Forge rolls is one DieRoll row on the spell or ability that rolled it, ahead of the outcome. */
class DieRollTest :
    SessionTest({
        fun puzzle(
            hand: String,
            battlefield: String,
        ) = """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanhand=$hand
            humanbattlefield=$battlefield
            humanlibrary=Island;Island;Island;Island
            aibattlefield=Hill Giant
            ailibrary=Island;Island;Island;Island
            """.trimIndent()

        val mountains = List(5) { "Mountain" }.joinToString(";")

        fun MatchFlowHarness.rowsMatchForge(act: MatchFlowHarness.() -> Unit): List<AnnotationInfo> {
            val recorder = DieRecorder()
            game().subscribeToEvents(recorder)
            val before = messageSnapshot()
            act()
            val annotations =
                gameStateMessagesSince(before)
                    .map { it.annotationsList }
                    .single { frame -> frame.any { AnnotationType.DieRoll in it.typeList } }
            val rows = annotations.filter { AnnotationType.DieRoll in it.typeList }
            val start = annotations.annotation(AnnotationType.ResolutionStart)
            val types = annotations.map { it.typeList.first() }
            withClue("dice=${recorder.dice} annotations=$types") {
                assertSoftly {
                    rows.map { row ->
                        listOf(DetailKeys.FACES, DetailKeys.NATURAL_RESULT, DetailKeys.RESULT).map { row.detailInt(it) } +
                            row.detailString(DetailKeys.IGNORED)
                    } shouldBe
                        recorder.dice.map {
                            listOf(it.sides(), it.naturalResult(), it.result(), if (it.ignored()) "TRUE" else "FALSE")
                        }
                    rows.forEach {
                        it.affectorId shouldBe start.affectorId
                        it.affectedIdsList shouldBe listOf(1)
                    }
                    types.indexOf(AnnotationType.ResolutionStart) shouldBeLessThan types.indexOf(AnnotationType.DieRoll)
                    types.lastIndexOf(AnnotationType.DieRoll) shouldBeLessThan types.indexOf(AnnotationType.ResolutionComplete)
                }
            }
            return annotations
        }

        // protocol: DieRoll.transient, DieRoll.values, DieRoll.within-resolution
        session("a spell's roll is one row, and its outcome follows the number", puzzle = puzzle("Farideh's Fireball", mountains)) {
            val annotations =
                rowsMatchForge {
                    castSpellByName("Farideh's Fireball")
                    selectTargets(listOf(ai.battlefield.iid("Hill Giant")))
                    passUntilResolved()
                }
            val result = annotations.annotation(AnnotationType.DieRoll).detailInt(DetailKeys.RESULT)
            val types = annotations.map { it.typeList.first() }
            assertSoftly {
                types.indexOf(AnnotationType.DieRoll) shouldBeLessThan types.indexOf(AnnotationType.ModifiedLife)
                human.life shouldBe if (result < 10) 18 else 20
            }
        }

        session("an ignored die has its own row", puzzle = puzzle("Farideh's Fireball", "Pixie Guide;$mountains")) {
            val annotations =
                rowsMatchForge {
                    castSpellByName("Farideh's Fireball")
                    selectTargets(listOf(ai.battlefield.iid("Hill Giant")))
                    passUntilResolved()
                }
            val rows = annotations.filter { AnnotationType.DieRoll in it.typeList }
            rows shouldHaveSize 2
            rows.count { it.detailString(DetailKeys.IGNORED) == "TRUE" } shouldBe 1
        }

        session("a modifier changes only the result", puzzle = puzzle("Diviner's Portent;Island;Island", "Island;Island;Island")) {
            val annotations =
                rowsMatchForge {
                    nextNumericInput(0)
                    castSpellByName("Diviner's Portent")
                    passUntilResolved()
                }
            val row = annotations.annotation(AnnotationType.DieRoll)
            row.detailInt(DetailKeys.RESULT) shouldBe row.detailInt(DetailKeys.NATURAL_RESULT) + 2
        }

        session("a trigger's roll names the trigger", puzzle = puzzle("", "Hoarding Ogre")) {
            rowsMatchForge {
                advanceToCombat()
                declareAllAttackers()
                val before = messageSnapshot()
                passUntil { annotationsSince(before).any { AnnotationType.DieRoll in it.typeList } } shouldBe true
            }
        }

        fun MatchFlowHarness.dieFrames(since: Int): List<List<AnnotationInfo>> =
            gameStateMessagesSince(since)
                .map { it.annotationsList }
                .filter { frame -> frame.any { AnnotationType.DieRoll in it.typeList } }

        // Fourteen cards left in hand make every total 15 or more, which scries.
        // protocol: DieRoll.within-resolution
        session(
            "a roll whose outcome opens a prompt still follows its ResolutionStart",
            puzzle =
                puzzle(
                    "Diviner's Portent;" + List(14) { "Island" }.joinToString(";"),
                    List(4) { "Island" }.joinToString(";"),
                ),
        ) {
            val before = messageSnapshot()
            nextNumericInput(1)
            castSpellByName("Diviner's Portent")
            passUntil(maxPasses = 5) { dieFrames(before).isNotEmpty() } shouldBe true
            val annotations = dieFrames(before).single()
            val types = annotations.map { it.typeList.first() }
            withClue(types) {
                assertSoftly {
                    annotations.annotation(AnnotationType.DieRoll).affectorId shouldBe
                        annotations.annotation(AnnotationType.ResolutionStart).affectorId
                    types.indexOf(AnnotationType.ResolutionStart) shouldBeLessThan types.indexOf(AnnotationType.DieRoll)
                    (AnnotationType.ResolutionComplete in types) shouldBe false
                }
            }
        }

        session(
            "a roll paid as a cost names the card",
            puzzle = puzzle("", "Clay Golem;" + List(6) { "Mountain" }.joinToString(";")),
        ) {
            val golem = human.battlefield.iid("Clay Golem")
            val before = messageSnapshot()
            activateAbility("Clay Golem") shouldBe true
            passUntil(maxPasses = 5) { dieFrames(before).isNotEmpty() } shouldBe true
            val row = dieFrames(before).flatten().single { AnnotationType.DieRoll in it.typeList }
            assertSoftly {
                row.affectorId shouldBe golem
                row.detailInt(DetailKeys.FACES) shouldBe 8
            }
        }

        session(
            "a mana ability's roll during another resolution names its own card",
            fullControl = true,
            forgeCatalog = true,
            puzzle =
                """
                [metadata]
                Name:Rolling to pay
                Goal:Survive
                Turns:6
                Difficulty:Tutorial
                Description:Pay a tax with a mana ability that rolls a die.
                [state]
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanbattlefield=Vexing Puzzlebox;Forest
                humanlibrary=Forest;Forest;Forest;Forest;Forest
                aibattlefield=Smothering Tithe
                ailibrary=Forest;Forest;Forest;Forest;Forest
                """.trimIndent(),
        ) {
            val box = human.battlefield.iid("Vexing Puzzlebox")
            holdNextOptionalAction()
            passUntil(maxPasses = 40) { hasOptionalPayment() } shouldBe true
            val before = messageSnapshot()
            respondToOptionalPayment(pay = true)
            passUntil(maxPasses = 5) { dieFrames(before).isNotEmpty() } shouldBe true
            dieFrames(before).flatten().single { AnnotationType.DieRoll in it.typeList }.affectorId shouldBe box
        }

        session("a roll the rules ask for names nothing", puzzle = puzzle("Hill Giant", mountains)) {
            val before = messageSnapshot()
            game().fireEvent(GameEventDieResult(PlayerView.get(human), null, 6, 4, 4, false))
            passUntil(maxPasses = 5) { dieFrames(before).isNotEmpty() } shouldBe true
            val row = dieFrames(before).flatten().single { AnnotationType.DieRoll in it.typeList }
            row.affectorId shouldBe 0
        }
    })
