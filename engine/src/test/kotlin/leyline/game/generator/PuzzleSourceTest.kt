package leyline.game.generator

import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import leyline.BoardTag
import leyline.bridge.bootstrap.ForgeCatalog
import leyline.game.generator.PuzzleSource

/**
 * Tests for [leyline.game.generator.PuzzleSource] — puzzle loading and metadata parsing.
 *
 * Metadata parsing is pure string logic (unit group).
 * Puzzle construction requires Forge localization (integration group).
 */
class PuzzleSourceTest :
    FunSpec({

        tags(BoardTag)

        beforeSpec {
            ForgeCatalog.initializeLocalization()
        }

        test("parseMetadata extracts fields") {
            val content =
                """
                [metadata]
                Name:Lightning Bolt Test
                Goal:Win
                Turns:3
                Difficulty:Easy
                
                [state]
                ActivePlayer=Human
                """.trimIndent()

            val meta = PuzzleSource.parseMetadata(content)
            assertSoftly {
                meta.name shouldBe "Lightning Bolt Test"
                meta.goal shouldBe "Win"
                meta.turns shouldBe 3
                meta.difficulty shouldBe "Easy"
            }
        }

        test("commanderNames reads IsCommander cards per side from any zone") {
            val content =
                """
                [state]
                ActivePlayer=Human
                humanbattlefield=Arabella, Abandoned Doll|IsCommander|CommanderCast:1;Plains
                humancommand=Kenrith, the Returned King | IsCommander
                aicommand=Ayula, Queen Among Bears|IsCommander
                aibattlefield=Mountain|Tapped
                """.trimIndent()

            PuzzleSource.commanderNames(content) shouldBe
                PuzzleSource.PuzzleCommanders(
                    human = listOf("Arabella, Abandoned Doll", "Kenrith, the Returned King"),
                    ai = listOf("Ayula, Queen Among Bears"),
                )
        }

        test("parseMetadata handles missing fields") {
            val content =
                """
                [metadata]
                Name:Minimal
                
                [state]
                ActivePlayer=Human
                """.trimIndent()

            val meta = PuzzleSource.parseMetadata(content)
            assertSoftly {
                meta.name shouldBe "Minimal"
                meta.goal.shouldBeNull()
                meta.turns.shouldBeNull()
                meta.difficulty.shouldBeNull()
            }
        }

        test("loadFromResource returns valid puzzle") {
            val puzzle = PuzzleSource.loadFromResource("test-puzzles/lands-only.pzl")
            puzzle.name shouldBe "Lands Only"
        }

        test("loadFromText returns valid puzzle") {
            val content =
                """
                [metadata]
                Name:Inline Test
                Goal:Win
                Turns:5
                
                [state]
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20
                humanlibrary=Forest;Forest;Forest;Forest;Forest
                ailibrary=Mountain;Mountain;Mountain;Mountain;Mountain
                """.trimIndent()

            val puzzle = PuzzleSource.loadFromText(content, "inline-test")
            puzzle.name shouldBe "Inline Test"
        }
    })
