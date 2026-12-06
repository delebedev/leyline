package leyline.tooling.offerdiff

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldStartWith
import leyline.SimClientTag
import leyline.copilot.SimDecision
import leyline.game.data.ForgeCardRepository
import leyline.tooling.headless.MatchFlowHarness
import leyline.tooling.simclient.ActionAttemptLedger
import leyline.tooling.simclient.ActivePrompt
import leyline.tooling.simclient.PromptPayload
import leyline.tooling.simclient.SimPromptResponseValue
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import java.nio.file.Files

/** Plays real games through the match connection, so it runs in the simclient lane. */
@Suppress("TierPlacementCheck") // The probe's driver owns the game-loop interaction exercised here.
class CardPoolPlayProbeTest :
    FunSpec({
        tags(SimClientTag)

        val probe by lazy { CardPoolPlayProbe(ForgeCardRepository.open()) }

        test("the policy answers every answerable family and passes on a family outside them") {
            val policy = PlayThroughPolicy(MatchFlowHarness(seed = 7))

            fun response(type: GREMessageType): Result<SimPromptResponseValue> =
                runCatching {
                    val msg = GREToClientMessage.newBuilder().setType(type).build()
                    policy
                        .respondToPrompt(
                            ActivePrompt(msg, type, 1, 1, type.name, PromptPayload.Other),
                            ActionAttemptLedger { null },
                        ).value
                }
            val pass = SimPromptResponseValue.Decision(SimDecision.PassPriority)
            // An empty request may make the family's answer throw; a family the policy does not know is passed.
            assertSoftly {
                PlayThroughDriver.ANSWERABLE.filter { response(it).getOrNull() == pass }.shouldBeEmpty()
                response(GREMessageType.SelectNgroupReq).getOrNull() shouldBe pass
            }
        }

        test("a cast answers its target prompt from the request and resolves") {
            val result = probe.runAll(listOf(PlayProbeState("Lightning Bolt", ZoneType.Hand))).single()
            val play = result.plays.single()
            assertSoftly {
                result.verdict shouldBe CardPoolPlayProbe.Verdict.Passed
                play.play shouldBe "Cast"
                play.findings.shouldBeEmpty()
                play.trail.first() shouldStartWith "SelectTargetsReq select-targets:"
            }
        }

        test("a play that does not settle within its steps stalls") {
            val play =
                CardPoolPlayProbe(ForgeCardRepository.open(), maxSteps = 1)
                    .runAll(listOf(PlayProbeState("Lightning Bolt", ZoneType.Hand)))
                    .single()
                    .plays
                    .single()
            play.findings.map { it.kind } shouldContainExactly listOf(CardPoolPlayProbe.Kind.Stall)
            play.findings.single().detail shouldStartWith "step limit at "
        }

        test("a tap ability is taken again on the next own turn") {
            val result = probe.runAll(listOf(PlayProbeState("Rushwood Grove", ZoneType.Battlefield))).single()
            val counter = result.plays.single { it.play.startsWith("Activate ") }
            assertSoftly {
                counter.findings.shouldBeEmpty()
                counter.followSteps shouldContainExactly listOf("next turn", "again")
            }
        }

        test("a mana ability that adds no mana on the board as built fails, keyed by card, zone and play") {
            val state = PlayProbeState("Rushwood Grove", ZoneType.Battlefield)
            val result = probe.runAll(listOf(state)).single()
            val mana = result.plays.single { it.play.startsWith("ActivateMana ") }
            assertSoftly {
                result.verdict shouldBe CardPoolPlayProbe.Verdict.Failed
                mana.findings shouldContainExactly
                    listOf(CardPoolPlayProbe.Finding(CardPoolPlayProbe.Step.Play, CardPoolPlayProbe.Kind.NoChange, "no mana"))
                CardPoolPlayProbe.keys(result) shouldBe setOf("Rushwood Grove | Battlefield | ${mana.play} | NoChange | no mana")
            }
        }

        test("the strict run fails on an unlisted finding and on a listed one that no longer reproduces") {
            val dir = Files.createTempDirectory("play-probe").toFile()
            val list = dir.resolve("known-gaps.txt")

            fun run(): Int =
                CardPoolPlayProbeTool.run(
                    listOf(
                        "--cards",
                        "Rushwood Grove",
                        "--zones",
                        "battlefield",
                        "--card-catalog",
                        "forge",
                        "--out-dir",
                        dir.path,
                        "--known-gaps",
                        list.path,
                    ),
                )
            list.writeText("")
            val unlisted = run()
            val found = dir.resolve("gaps.txt").readLines()
            list.writeText(found.joinToString("") { it.replace("#?", "#1") + "\n" })
            val listed = run()
            list.writeText(list.readText() + "Rushwood Grove | Battlefield | Cast | Exception #2\n")
            val stale = run()
            assertSoftly {
                found.single() shouldStartWith "Rushwood Grove | Battlefield | ActivateMana "
                found.single() shouldEndWith " | NoChange | no mana #?"
                unlisted shouldBe 1
                listed shouldBe 0
                stale shouldBe 1
            }
        }
    })
