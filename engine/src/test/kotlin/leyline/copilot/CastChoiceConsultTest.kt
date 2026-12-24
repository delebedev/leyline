package leyline.copilot

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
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
            humanlibrary=Island;Island;Island;Island
            aibattlefield=Hill Giant
            ailibrary=Mountain;Mountain;Mountain
            """.trimIndent()

        fun lands(count: Int) = List(count) { "Mountain" }.joinToString(";")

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
