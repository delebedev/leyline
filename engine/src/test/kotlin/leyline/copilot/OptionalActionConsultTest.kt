package leyline.copilot

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.ints.shouldBeInRange
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import leyline.bridge.types.SeatId
import leyline.game.mapping.PromptIds
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.TestCardRegistry
import leyline.tooling.headless.HeadlessResponseMode
import leyline.tooling.simclient.SnapshotProposalSource
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.Prompt

/** Yes/no offers and X announcements are Forge AI's to answer; the copilot adds nothing but a marked default. */
class OptionalActionConsultTest :
    SessionTest({
        fun board(
            battlefield: String,
            hand: String,
            library: String,
            theirs: String = "Grizzly Bears",
        ) = """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=$battlefield
            humanhand=$hand
            humanlibrary=$library
            aibattlefield=$theirs
            ailibrary=Mountain;Mountain;Mountain
            """.trimIndent()

        val shortLibrary = "Island;Island;Island"
        val longLibrary = List(12) { "Island" }.joinToString(";")

        /** The seat's whole deck, so a rebuilt library is as long as the real one. */
        fun MatchFlowHarness.deck() =
            human.allCards
                .filterNot {
                    it.isToken || it.name == "Puzzle Goal"
                }.map { TestCardRegistry.ensureCardRegistered(it.name) }

        fun MatchFlowHarness.offers() = allMessages.filter { it.hasOptionalActionMessage() }

        fun MatchFlowHarness.offer(play: MatchFlowHarness.() -> Unit): GREToClientMessage {
            holdNextOptionalAction()
            play()
            passUntil(maxPasses = 4) { offers().isNotEmpty() } shouldBe true
            return offers().last()
        }

        fun MatchFlowHarness.sourceOf(prompt: GREToClientMessage) =
            PromptDecisionAdvisor(ForgeAiPolicy({ bridge }, SeatId(1)))
                .decide(prompt)
                .shouldBeInstanceOf<PromptDecisionResult.Chosen>()
                .source

        fun MatchFlowHarness.rebuiltSourceOf(prompt: GREToClientMessage) =
            SnapshotProposalSource(this)
                .decide(prompt)
                .result
                .shouldBeInstanceOf<PromptDecisionResult.Chosen>()
                .source

        fun MatchFlowHarness.expectForgeAnswer(
            prompt: GREToClientMessage,
            accept: Boolean,
        ) = assertSoftly {
            sourceOf(prompt) shouldBe PromptDecisionSource.ForgeAi
            for (source in listOf("live", "snapshot")) {
                withClue(source) { consult(source, prompt, deck()).accept shouldBe accept }
            }
        }

        session(
            "Forbidden Ritual is not repeated without end",
            puzzle = board("Swamp;Swamp;Swamp;Swamp", "Forbidden Ritual", shortLibrary),
            fullControl = true,
        ) {
            val prompt =
                offer {
                    castSpellByName("Forbidden Ritual") shouldBe true
                    selectTargets(listOf(2))
                    passUntil(maxPasses = 4) { allMessages.any { it.hasSelectNReq() } }
                    deliver(consult("live", allMessages.last { it.hasSelectNReq() }))
                }
            expectForgeAnswer(prompt, accept = false)
            deliver(consult("live", prompt))
            passUntilResolved()
            assertSoftly {
                offers().size shouldBe 1
                human.getZone(ZoneType.Graveyard).cards.map { it.name } shouldContain "Forbidden Ritual"
            }
        }

        session(
            "Kindle the Carnage is not repeated with an empty hand",
            puzzle = board("Mountain;Mountain;Mountain", "Kindle the Carnage;Hill Giant", shortLibrary),
            fullControl = true,
        ) {
            val prompt = offer { castSpellByName("Kindle the Carnage") shouldBe true }
            expectForgeAnswer(prompt, accept = false)
            deliver(consult("live", prompt))
            passUntilResolved()
            assertSoftly {
                offers().size shouldBe 1
                human.getZone(ZoneType.Graveyard).cards.map { it.name } shouldContain "Kindle the Carnage"
            }
        }

        for ((library, accept) in listOf(shortLibrary to false, longLibrary to true)) {
            session(
                "an optional effect is answered by Forge AI: ${if (accept) "yes" else "no"}",
                puzzle = board("Island;Island", "Song of Stupefaction", library),
                fullControl = true,
            ) {
                val prompt =
                    offer {
                        castSpellByName("Song of Stupefaction") shouldBe true
                        selectTargets(listOf(ai.battlefield.iid("Grizzly Bears")))
                    }
                expectForgeAnswer(prompt, accept)
            }
        }

        for ((library, accept) in listOf("Island" to false, longLibrary to true)) {
            session(
                "an optional trigger is answered by Forge AI: ${if (accept) "yes" else "no"}",
                puzzle = board("Primordial Sage;Forest;Forest", "Runeclaw Bear", library),
                fullControl = true,
            ) {
                expectForgeAnswer(offer { castSpellByName("Runeclaw Bear") shouldBe true }, accept)
            }
        }

        session(
            "an offer without a Forge question behind it gets the marked default",
            puzzle = board("Island", "Watery Grave", shortLibrary),
            fullControl = true,
        ) {
            val prompt = offer { playLand("Watery Grave") shouldBe true }
            assertSoftly {
                sourceOf(prompt) shouldBe PromptDecisionSource.Default
                for (source in listOf("live", "snapshot")) {
                    withClue(source) { consult(source, prompt, deck()).accept shouldBe true }
                }
            }
        }

        /** Consults whose answer is a default, on the running game and rebuilt, both of them yes. */
        fun MatchFlowHarness.expectDefaultYes(prompt: GREToClientMessage) =
            assertSoftly {
                rebuiltSourceOf(prompt) shouldBe PromptDecisionSource.Default
                for (source in listOf("live", "snapshot")) {
                    withClue(source) { consult(source, prompt, deck()).accept shouldBe true }
                }
            }

        session(
            "a commander's return is not answered by the commander's own trigger",
            puzzle = board("Primordial Sage;Forest;Forest", "Runeclaw Bear", "Island"),
            fullControl = true,
        ) {
            val trigger = offer { castSpellByName("Runeclaw Bear") shouldBe true }
            val commander = trigger.toBuilder().setPrompt(Prompt.newBuilder().setPromptId(PromptIds.COMMANDER_RETURN_TO_COMMAND)).build()
            assertSoftly {
                rebuiltSourceOf(trigger) shouldBe PromptDecisionSource.ForgeAi
                rebuiltSourceOf(commander) shouldBe PromptDecisionSource.Default
                consult("snapshot", commander, deck()).accept shouldBe true
            }
        }

        session(
            "an offer to cast a card is not answered by what the card asks as it resolves",
            forgeCatalog = true,
            puzzle = board("The Infamous Cruelclaw", "Mountain", "Ad Nauseam;Mountain;Mountain;Mountain", theirs = ""),
        ) {
            val prompt =
                offer {
                    passUntil(maxPasses = 20) { phase() == "COMBAT_DECLARE_ATTACKERS" } shouldBe true
                    declareAttackers(listOf(human.battlefield.iid("The Infamous Cruelclaw")))
                    passUntil(maxPasses = 12) { offers().isNotEmpty() }
                }
            expectDefaultYes(prompt)
        }

        session(
            "a card's offer to cast itself is not answered by the trigger that makes it",
            forgeCatalog = true,
            puzzle =
                board("Flamewake Phoenix;Mountain;Mountain;Mountain;Swamp;Swamp", "Shock", longLibrary) +
                    "\nhumangraveyard=Syrix, Carrier of the Flame",
        ) {
            offer {
                castSpellByName("Shock") shouldBe true
                selectTargets(listOf(human.battlefield.iid("Flamewake Phoenix")))
            }
            respondToOptionalAction(accept = true, holdNext = true)
            offers().size shouldBe 2
            expectDefaultYes(offers().last())
        }

        session(
            "each player's own offer is weighed by the ability that is repeated",
            forgeCatalog = true,
            puzzle =
                "[metadata]\nName:Zagorka\nGoal:Survive\nTurns:5\n[state]\n" +
                    board("Hill Giant", "", longLibrary, theirs = "Zagorka, Mother of Sanctum"),
        ) {
            val prompt = offer { passUntil(maxPasses = 40) { offers().isNotEmpty() } }
            expectForgeAnswer(prompt, accept = false)
            rebuiltSourceOf(prompt) shouldBe PromptDecisionSource.ForgeAi
        }

        session(
            "an optional replacement is answered by Forge AI on the running game",
            puzzleFile = "data/puzzles/sculpting-steel-copy.pzl",
            responseMode = HeadlessResponseMode.PolicyVisible,
        ) {
            val prompt = offer { castSpellByName("Sculpting Steel") shouldBe true }
            assertSoftly {
                sourceOf(prompt) shouldBe PromptDecisionSource.ForgeAi
                consult("live", prompt).accept shouldBe true
            }
        }

        session(
            "X of an ability is not read from the spell its permanent was cast with",
            puzzle = board(List(7) { "Island" }.joinToString(";"), "Mishra's Helix", shortLibrary, theirs = "Forest;Forest;Forest"),
            fullControl = true,
        ) {
            castSpellByName("Mishra's Helix") shouldBe true
            passUntilResolved()
            holdNextNumericInput()
            activateAbility("Mishra's Helix") shouldBe true
            val prompt = allMessages.last { it.hasNumericInputReq() }
            assertSoftly {
                sourceOf(prompt) shouldBe PromptDecisionSource.ForgeAi
                for (source in listOf("live", "snapshot")) {
                    withClue(source) { consult(source, prompt, deck()).numericValue!! shouldBeInRange 1..2 }
                }
            }
        }
    })
