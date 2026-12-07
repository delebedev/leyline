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
import leyline.bridge.bootstrap.GameBootstrap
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
            // No Food on the board, so its mana ability adds none.
            val state = PlayProbeState("Bag End Banquet", ZoneType.Battlefield)
            val result = probe.runAll(listOf(state)).single()
            val mana = result.plays.single { it.play.startsWith("ActivateMana ") }
            assertSoftly {
                result.verdict shouldBe CardPoolPlayProbe.Verdict.Failed
                mana.findings shouldContainExactly
                    listOf(CardPoolPlayProbe.Finding(CardPoolPlayProbe.Step.Play, CardPoolPlayProbe.Kind.NoChange, "no mana"))
                CardPoolPlayProbe.keys(result) shouldBe setOf("Bag End Banquet | Battlefield | ${mana.play} | NoChange | no mana")
            }
        }

        test("the strict run fails on an unlisted finding and on a listed one that no longer reproduces") {
            val dir = Files.createTempDirectory("play-probe").toFile()
            val list = dir.resolve("known-gaps.txt")

            fun run(): Int =
                CardPoolPlayProbeTool.run(
                    listOf(
                        "--cards",
                        "Bag End Banquet",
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
            list.writeText(list.readText() + "Bag End Banquet | Battlefield | Cast | Exception #2\n")
            val stale = run()
            assertSoftly {
                found.single() shouldStartWith "Bag End Banquet | Battlefield | ActivateMana "
                found.single() shouldEndWith " | NoChange | no mana #?"
                unlisted shouldBe 1
                listed shouldBe 0
                stale shouldBe 1
            }
        }

        test("a counter-removal cost starts the permanent with counters to pay it") {
            GameBootstrap.initializeCardDatabase(quiet = true)
            assertSoftly {
                CardPoolPlayProbe.costCounters("Relic Amulet") shouldBe mapOf("CHARGE" to 3)
                CardPoolPlayProbe.costCounters("Grizzly Bears") shouldBe emptyMap()
            }
        }

        test("a cost selection takes as many as it allows, and a colour per mana is answered each time it is asked") {
            val results =
                probe.runAll(
                    listOf(PlayProbeState("Haunted Dead", ZoneType.Graveyard), PlayProbeState("Baxter Building", ZoneType.Battlefield)),
                )
            val discard = results[0].plays.single()
            val combination = results[1].plays.single { it.play.contains("any combination") }
            assertSoftly {
                discard.findings.shouldBeEmpty()
                discard.trail.first() shouldBe "SelectNreq select-n:100+101"
                combination.findings.shouldBeEmpty()
                // Four colours for the play, four more when it is taken again on the next turn.
                combination.followSteps shouldContainExactly listOf("next turn", "again")
                combination.trail.count { it.startsWith("SelectNreq ") } shouldBe 8
            }
        }

        test("a play that changed nothing is retried with another answer, which the row reports") {
            // X answered 3 finds no creature card of mana value 3 in the graveyard; X = 2 returns Grizzly Bears.
            val play =
                probe
                    .runAll(listOf(PlayProbeState("Jet Collector", ZoneType.Battlefield)))
                    .single()
                    .plays
                    .single()
            assertSoftly {
                play.findings.shouldBeEmpty()
                play.variant shouldBe 1
                play.trail.first() shouldBe "NumericInputReq numeric-input:2"
            }
        }

        test("a play that wins the game has settled") {
            val play =
                probe
                    .runAll(listOf(PlayProbeState("Door to Nothingness", ZoneType.Battlefield)))
                    .single()
                    .plays
                    .single()
            assertSoftly {
                play.findings.shouldBeEmpty()
                play.followSteps shouldContainExactly listOf("game over")
            }
        }

        test("a play that ends the game with the player losing fails as GameOver") {
            // Each land it puts onto the battlefield draws a card, until the player draws from an empty library.
            val play =
                probe
                    .runAll(listOf(PlayProbeState("Cultivator Colossus", ZoneType.Hand)))
                    .single()
                    .plays
                    .single { it.play == "Cast" }
            play.findings shouldContainExactly
                listOf(CardPoolPlayProbe.Finding(CardPoolPlayProbe.Step.Play, CardPoolPlayProbe.Kind.GameOver, ""))
        }

        test("a yes/no request that would loop is declined, and the play settles") {
            // Each copy may be copied again; the player's targets keep the copies coming back to it.
            val play =
                probe
                    .runAll(listOf(PlayProbeState("Chain of Smog", ZoneType.Hand)))
                    .single()
                    .plays
                    .single()
            assertSoftly {
                play.findings.shouldBeEmpty()
                play.trail.last() shouldBe "OptionalActionMessage optional-action:no"
            }
        }

        test("a play whose only visible change is to counters is not NoChange") {
            // Removing 121 charge counters takes the extra turn, which nothing else shows before the turn ends.
            val play =
                probe
                    .runAll(listOf(PlayProbeState("Aetherflux Car", ZoneType.Battlefield)))
                    .single()
                    .plays
                    .single { it.play.contains("extra turn") }
            play.findings.shouldBeEmpty()
        }

        test("a state that sets its own counters gets no cost counters") {
            fun tag(state: PlayProbeState): String? = Regex("""Relic Amulet\|Counters:[A-Za-z0-9=,]*""").find(probe.puzzle(state))?.value
            assertSoftly {
                tag(PlayProbeState("Relic Amulet", ZoneType.Battlefield)) shouldBe "Relic Amulet|Counters:CHARGE=3"
                tag(PlayProbeState("Relic Amulet", ZoneType.Battlefield, cardTags = listOf("Counters:CHARGE=1"))) shouldBe
                    "Relic Amulet|Counters:CHARGE=1"
            }
        }

        test("a row and the summary list the ability identity lookups that were not a clean answer") {
            val dir = Files.createTempDirectory("play-probe").toFile()
            CardPoolPlayProbeTool.run(
                listOf("--cards", "Quantum Riddler", "--zones", "hand", "--card-catalog", "forge", "--out-dir", dir.path),
            )
            val warp =
                dir
                    .resolve("results.jsonl")
                    .readLines()
                    .single { it.contains("Cast alt Warp") }
            val summary = dir.resolve("summary.json").readText()
            val key = "fallback spawning-trigger/spawning-sole-trigger"
            assertSoftly {
                Regex(""""$key":(\d+)""").find(warp)?.groupValues?.get(1) shouldBe "1"
                Regex(""""$key":\{[^}]*}""").find(summary)?.value shouldBe "\"$key\":{\"count\":1,\"cards\":[\"Quantum Riddler\"]}"
            }
        }
    })
