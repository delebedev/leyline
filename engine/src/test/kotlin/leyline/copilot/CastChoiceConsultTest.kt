package leyline.copilot

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.TestCardRegistry
import leyline.tooling.simclient.SnapshotProposalSource
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage

/** Choices asked while a spell is being cast, which a rebuilt board does not host as a cast. */
class CastChoiceConsultTest :
    SessionTest({
        fun board(
            hand: String,
            battlefield: String,
        ) = """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=$battlefield
            humanhand=$hand
            humanlibrary=${List(40) { "Island" }.joinToString(";")}
            aibattlefield=Hill Giant
            ailibrary=${List(40) { "Mountain" }.joinToString(";")}
            """.trimIndent()

        fun lands(count: Int) = List(count) { "Mountain" }.joinToString(";")

        session("a rebuilt board gives the same kicker answer as the live game", puzzle = board("Burst Lightning", lands(5))) {
            castSpellByName("Burst Lightning") shouldBe true
            val prompt = allMessages.last { it.hasCastingTimeOptionsReq() }
            val live = consult("live", prompt)
            val snapshot = consult("snapshot", prompt)
            assertSoftly {
                live.intent shouldBe "optional_cost"
                live.responses.shouldNotBeEmpty()
                snapshot.responses shouldBe live.responses
            }
        }

        fun MatchFlowHarness.snapshotX(prompt: GREToClientMessage): PromptDecisionResult.Chosen =
            SnapshotProposalSource(this).decide(prompt).result.shouldBeInstanceOf<PromptDecisionResult.Chosen>()

        for ((mana, x) in listOf(1 to 0, 7 to 6)) {
            session("with $mana mana a Blaze is consulted for X = $x", puzzle = board("Blaze", lands(mana)), fullControl = true) {
                holdNextNumericInput()
                castSpellByName("Blaze") shouldBe true
                val prompt = allMessages.last { it.hasNumericInputReq() }
                val snapshot = snapshotX(prompt)
                assertSoftly {
                    consult("live", prompt).numericValue shouldBe x
                    snapshot.decision shouldBe SimDecision.NumericInput(x)
                    snapshot.source shouldBe PromptDecisionSource.ForgeAi
                }
            }
        }

        fun MatchFlowHarness.castWithModes(
            card: String,
            vararg modes: Int,
        ): GREToClientMessage {
            castSpellByName(card) shouldBe true
            val options =
                allMessages
                    .last { it.hasCastingTimeOptionsReq() }
                    .castingTimeOptionsReq.castingTimeOptionReqList
                    .single()
                    .modalReq.modalOptionsList
            respondModalChoice(modes.map { options[it].grpId })
            return allMessages.last { it.hasSelectTargetsReq() }
        }

        val graveyardCast = board("", lands(7)).replace("humanhand=", "humangraveyard=Devil's Play")
        session("a flashback X is what the flashback cost leaves", puzzle = graveyardCast, fullControl = true) {
            holdNextNumericInput()
            castFromGraveyard("Devil's Play") shouldBe true
            val prompt = allMessages.last { it.hasNumericInputReq() }
            assertSoftly {
                consult("live", prompt).numericValue shouldBe 4
                snapshotX(prompt).decision shouldBe SimDecision.NumericInput(4)
            }
        }

        val twoPlayerModes = board("Kozilek's Command", "Wastes;Wastes;Wastes;Wastes")
        for (source in listOf("live", "snapshot")) {
            session(
                "Kozilek's Command makes and draws for its own player in a $source consult",
                puzzle = twoPlayerModes,
                fullControl = true,
            ) {
                nextNumericInput(2)
                val tokens = castWithModes("Kozilek's Command", 0, 1)
                val first = consult(source, tokens)
                selectTargets(listOf(1))
                val scry = allMessages.last { it.hasSelectTargetsReq() }
                val second = consult(source, scry)
                assertSoftly {
                    first.targetGroups shouldBe mapOf("1" to listOf(1))
                    second.targetGroups shouldBe mapOf("2" to listOf(1))
                }
            }

            session(
                "Boros Charm gives double strike to the creature Forge's AI picks in a $source consult",
                puzzle = board("Boros Charm", "Plains;Mountain;Grizzly Bears;Serra Angel"),
                fullControl = true,
            ) {
                val prompt = castWithModes("Boros Charm", 2)
                consult(source, prompt).targetGroups shouldBe mapOf("1" to listOf(human.battlefield.iid("Serra Angel")))
            }
        }

        /** The [group]th target of [card] cast with [modes], asked of both consults; earlier targets are Forge AI's. */
        fun modeTarget(
            name: String,
            card: String,
            modes: List<Int>,
            group: Int,
            battlefield: String,
            opponent: String,
            target: MatchFlowHarness.() -> Int,
        ) {
            val puzzle = board(card, battlefield).replace("aibattlefield=Hill Giant", "aibattlefield=$opponent")
            session(name, puzzle = puzzle, fullControl = true) {
                castWithModes(card, *modes.toIntArray())
                repeat(group - 1) {
                    val earlier = consult("live", allMessages.last { it.hasSelectTargetsReq() })
                    selectTargets(earlier.targetGroups.values.single())
                }
                val prompt = allMessages.last { it.hasSelectTargetsReq() }
                val expected = mapOf("$group" to listOf(target()))
                val deck = List(40) { TestCardRegistry.repo.findGrpIdByName("Island")!! }
                assertSoftly {
                    consult("live", prompt).targetGroups shouldBe expected
                    consult("snapshot", prompt, deck).targetGroups shouldBe expected
                }
            }
        }

        modeTarget(
            "Dromoka's Command puts its counter on the player's own creature",
            card = "Dromoka's Command",
            modes = listOf(1, 2), // Without an instant to aim at, the first printed mode is not offered.
            group = 1,
            battlefield = "Forest;Plains;Grizzly Bears",
            opponent = "Hill Giant",
        ) { human.battlefield.iid("Grizzly Bears") }

        modeTarget(
            "Bushwhack fights the creature its own can kill",
            card = "Bushwhack",
            modes = listOf(1),
            group = 2,
            battlefield = "Forest;Hill Giant",
            opponent = "Craw Wurm;Grizzly Bears",
        ) { ai.battlefield.iid("Grizzly Bears") }

        modeTarget(
            "Wretched Confluence draws twice for its own player",
            card = "Wretched Confluence",
            modes = listOf(0, 0, 1),
            group = 2,
            battlefield = lands(5).replace("Mountain", "Swamp"),
            opponent = "Hill Giant",
        ) { 1 }

        modeTarget(
            "Applied Biomancy alone returns the opponent's creature",
            card = "Applied Biomancy",
            modes = listOf(1),
            group = 1,
            battlefield = "Forest;Island;Grizzly Bears",
            opponent = "Hill Giant",
        ) { ai.battlefield.iid("Hill Giant") }

        modeTarget(
            "Applied Biomancy returns the opponent's creature after its pump",
            card = "Applied Biomancy",
            modes = listOf(0, 1),
            group = 2,
            battlefield = "Forest;Island;Grizzly Bears",
            opponent = "Hill Giant",
        ) { ai.battlefield.iid("Hill Giant") }

        modeTarget(
            "Ashling's Command damages the opponent's creatures when its first mode is not offered",
            card = "Ashling's Command",
            modes = listOf(0, 1),
            group = 2,
            battlefield = "Island;Island;Island;Mountain;Mountain;Grizzly Bears",
            opponent = "Hill Giant",
        ) { 2 }

        session("a mode the prompt does not identify still gets a legal target", puzzle = twoPlayerModes, fullControl = true) {
            nextNumericInput(2)
            val prompt = castWithModes("Kozilek's Command", 0, 1)
            val opponentOnly =
                prompt
                    .toBuilder()
                    .apply { selectTargetsReqBuilder.getTargetsBuilder(0).removeTargets(0) }
                    .build()
            consult("snapshot", opponentOnly).targetGroups shouldBe mapOf("1" to listOf(2))
        }
    })
