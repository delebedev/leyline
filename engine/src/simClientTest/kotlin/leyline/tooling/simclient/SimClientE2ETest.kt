package leyline.tooling.simclient

import com.google.common.eventbus.Subscribe
import forge.game.event.GameEvent
import forge.util.AITimeoutTracker
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.SimClientTag
import leyline.bridge.bootstrap.GameBootstrap
import leyline.bridge.types.SeatId
import leyline.copilot.ForgeAiPolicy
import leyline.copilot.SimDecision
import leyline.game.data.ForgeCardRepository
import leyline.game.generator.PuzzleSource
import leyline.game.mapping.PromptIds
import leyline.game.mapping.ZoneIds
import leyline.testkit.MatchFlowHarness
import leyline.testkit.detailInt
import leyline.testkit.gameStateMessages
import leyline.testkit.settingsMessage
import leyline.testkit.stop
import leyline.tooling.artifact.SyntheticArtifactWriter
import leyline.tooling.headless.HeadlessResponseMode
import leyline.tooling.headless.TestCardRegistry
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.SettingScope
import wotc.mtgo.gre.external.messaging.Messages.SettingStatus
import wotc.mtgo.gre.external.messaging.Messages.Step
import wotc.mtgo.gre.external.messaging.Messages.StopType
import java.nio.file.Files
import java.util.Collections

/**
 * Verifies simclient response routing and ordering through the shared runtime.
 */
@Suppress("TierPlacementCheck") // SimClientDriver owns the game-loop interaction exercised here.
class SimClientE2ETest :
    FunSpec({
        tags(SimClientTag)

        for (discovered in listOf("Lightning Bolt", "Sage of the Skies")) {
            test("discovered $discovered continues through its cast work") {
                val harness = MatchFlowHarness(seed = 42L, responseMode = HeadlessResponseMode.PolicyVisible)
                val tempLog = Files.createTempFile("simclient-discover-", ".log").toFile()
                val writer = tempLog.bufferedWriter()
                val playerLog = SyntheticArtifactWriter(out = writer, matchId = "simclient-discover")
                try {
                    val stats =
                        SimClientDriver(
                            harness = harness,
                            log = playerLog,
                            maxTurns = 2,
                            connect = {
                                harness.connectAndKeepPuzzleText(
                                    PuzzleSource
                                        .definitionFromResource("data/puzzles/discover-geological-appraiser.pzl")
                                        .content
                                        .replace("Llanowar Elves", discovered),
                                )
                            },
                        ).runOneGame()

                    stats.completionReason shouldBe "max-turns"
                    harness.allMessages.any {
                        it.hasActionsAvailableReq() && it.prompt.promptId == PromptIds.FREE_CAST_FROM_REVEAL
                    } shouldBe true
                    val states = harness.allMessages.gameStateMessages()
                    if (discovered == "Lightning Bolt") {
                        harness.allMessages.any { it.hasSelectTargetsReq() } shouldBe true
                        states.flatMap { it.annotationsList }.count {
                            AnnotationType.DamageDealt_af5a in it.typeList
                        } shouldBe 1
                    } else {
                        val grpId = harness.bridge.cardRepository.findGrpIdByName(discovered)
                        states
                            .flatMap { it.gameObjectsList }
                            .filter {
                                it.type in setOf(GameObjectType.Card, GameObjectType.Token) &&
                                    it.grpId == grpId &&
                                    it.zoneId == ZoneIds.BATTLEFIELD
                            }.map { it.instanceId }
                            .distinct()
                            .size shouldBe 2
                    }
                } finally {
                    writer.close()
                    runCatching { harness.shutdown() }
                }
            }
        }

        test("a stopped row names a prompt until it is answered, not while the engine works on the answer") {
            val deck = "24 Forest\n36 Grizzly Bears\n"
            TestCardRegistry.ensureDeckRegistered(deck)
            val harness = MatchFlowHarness(seed = 42L, deckList = deck, responseMode = HeadlessResponseMode.PolicyVisible)
            val tempLog = Files.createTempFile("simclient-answered-", ".log").toFile()
            val writer = tempLog.bufferedWriter()
            val deciding = mutableListOf<String?>()
            val working = Collections.synchronizedList(mutableListOf<GameStats>())
            lateinit var driver: SimClientDriver

            fun stoppedNow() =
                driver.addRecordedState(
                    GameStats(
                        turn = 0,
                        gameOver = false,
                        iterations = 0,
                        totalMessages = 0,
                        promptHistogram = emptyMap(),
                        hitIterCap = false,
                    ),
                )
            try {
                driver =
                    SimClientDriver(
                        harness = harness,
                        log = SyntheticArtifactWriter(out = writer, matchId = "simclient-answered"),
                        maxTurns = 8,
                        connect = {
                            harness.connectAndKeep()
                            harness.game().subscribeToEvents(
                                object {
                                    @Subscribe
                                    fun on(
                                        @Suppress("UNUSED_PARAMETER") event: GameEvent,
                                    ) {
                                        working += stoppedNow()
                                    }
                                },
                            )
                        },
                        // Asked for once the answer is chosen, before it is sent.
                        table = {
                            if (deciding.isEmpty()) deciding += stoppedNow().stalledPrompt
                            null
                        },
                    )
                driver.runOneGame()

                assertSoftly {
                    deciding shouldBe listOf("ActionsAvailableReq_695e")
                    working.mapNotNull { it.stalledPrompt }.toSet() shouldBe setOf("IdleNoUnhandledPrompt")
                    working.mapNotNull { it.stalledFingerprint?.substringBefore(':') } shouldContain "last=DeclareAttackersReq_695e"
                }
            } finally {
                writer.close()
                runCatching { harness.shutdown() }
            }
        }

        test("a table stopped at its turn cap reports the cap, not the runner's own concession") {
            val decks =
                listOf(
                    "Isamaru, Hound of Konda" to "Plains",
                    "Talrand, Sky Summoner" to "Island",
                    "Krenko, Mob Boss" to "Mountain",
                    "Ghalta, Primal Hunger" to "Forest",
                ).map { (commander, land) -> commander to "Commander\n1 $commander\n\nDeck\n99 $land" }
            var recorder: TableRecorder? = null
            val harness =
                MatchFlowHarness(
                    seed = 7L,
                    deckList = decks[0].second,
                    opponentDeckList = decks[1].second,
                    variant = "commander",
                    moreAiDecks = decks.drop(2).map { it.second },
                    onGameBound = { game, bridge -> recorder = TableRecorder(game, bridge, decks.map { it.first }) },
                    responseMode = HeadlessResponseMode.PolicyVisible,
                )
            val writer = Files.createTempFile("simclient-table-", ".log").toFile().bufferedWriter()
            try {
                val stats =
                    SimClientDriver(
                        harness = harness,
                        log = SyntheticArtifactWriter(out = writer, matchId = "simclient-table"),
                        maxTurns = 4,
                        table = { recorder },
                    ).runOneGame()
                val table = checkNotNull(stats.table)
                assertSoftly {
                    table.ending shouldBe "max-turns"
                    listOf(table.winnerSeat, stats.winnerSeat, stats.loserSeat) shouldBe listOf(null, null, null)
                    stats.cleanupConcede shouldBe true
                    table.seats.map { it.outOnTurn to it.lossReason } shouldBe List(4) { null to null }
                    table.lastRequest?.askedSeats shouldBe listOf(1)
                    table.lastRequest?.answer shouldNotBe null
                }
            } finally {
                writer.close()
                runCatching { harness.shutdown() }
            }
        }

        test("the policy takes an opening-hand battlefield put and leaves nothing for the default once it is taken") {
            // Seed 1 deals one Leyline Axe.
            val harness =
                MatchFlowHarness(seed = 1L, deckList = "4 Leyline Axe\n56 Plains", responseMode = HeadlessResponseMode.PolicyVisible)
            try {
                harness.holdNextOpeningHandActions()
                harness.connect()
                val prompt = checkNotNull(SimPromptLedger(harness).activePrompt())
                val put = prompt.aarActions().single { it.actionType == ActionType.OpeningHandAction }

                fun answer() = GreedyPromptPolicy(harness).respondToPrompt(prompt, ActionAttemptLedger { null }).value
                val withPut = answer()
                harness.submitOpeningHandResponse(listOf(put))
                assertSoftly {
                    withPut shouldBe SimPromptResponseValue.Decision(SimDecision.PerformAction(put))
                    // The put taken, nothing is left for the default to take.
                    harness.openingHandDefaultAction() shouldBe null
                    harness.human
                        .getZone(forge.game.zone.ZoneType.Battlefield)
                        .cards
                        .map { it.name } shouldBe listOf("Leyline Axe")
                }
            } finally {
                harness.shutdown()
            }
        }

        test("the policy can answer priority in the first upkeep before main phase") {
            GameBootstrap.initializeCardDatabase(quiet = true)
            val harness =
                MatchFlowHarness(
                    seed = 2L,
                    deckList = "Deck\n20 Island\n20 Subtlety\n20 Shardless Agent",
                    opponentDeckList = "Deck\n60 Forest",
                    cardRepositoryOverride = ForgeCardRepository.open(),
                    responseMode = HeadlessResponseMode.PolicyVisible,
                )
            try {
                // The first upkeep is the opponent's, whose stop is off by default.
                harness.connectAndKeep(
                    prioritySettings = settingsMessage { addStops(stop(StopType.UpkeepStep, SettingScope.Opponents, SettingStatus.Set)) },
                )
                harness.phase() shouldBe "UPKEEP"
                harness.pendingPrompt()?.hasActionsAvailableReq() shouldBe true
                harness.passPriority()
                harness.phase() shouldNotBe "UPKEEP"
            } finally {
                harness.shutdown()
            }
        }

        test("headless rows run Forge AI with the raised limit and record its timeouts") {
            val harness = MatchFlowHarness(seed = 42L, responseMode = HeadlessResponseMode.PolicyVisible)
            val tempLog = Files.createTempFile("simclient-ai-timeout-", ".log").toFile()
            val writer = tempLog.bufferedWriter()
            val playerLog = SyntheticArtifactWriter(out = writer, matchId = "simclient-ai-timeout")
            try {
                val stats =
                    SimClientDriver(
                        harness = harness,
                        log = playerLog,
                        maxTurns = 1,
                        connect = {
                            harness.connectAndKeep()
                            val game = harness.bridge.getGame()!!
                            game.AI_TIMEOUT shouldBe MatchFlowHarness.HEADLESS_AI_TIMEOUT_SECONDS
                            // an AI search that outlives its limit during the row; a zero
                            // limit expires as soon as the session ends
                            val key = AITimeoutTracker.key(game.id, 1)
                            AITimeoutTracker.begin(key, 0L, AITimeoutTracker.Decision.ATTACK)
                            AITimeoutTracker.end(key)
                        },
                    ).runOneGame()

                stats.aiTimeoutsByDecision shouldBe mapOf("attack" to 1)
            } finally {
                writer.close()
                runCatching { harness.shutdown() }
                tempLog.delete()
            }
        }

        test("grouped target decisions advance each target group before submit") {
            val harness = MatchFlowHarness(seed = 42L)
            val tempLog = Files.createTempFile("simclient-grouped-targets-", ".log").toFile()
            val writer = tempLog.bufferedWriter()
            val playerLog = SyntheticArtifactWriter(out = writer, matchId = "simclient-grouped-targets")
            try {
                val stats =
                    SimClientDriver(
                        harness = harness,
                        log = playerLog,
                        maxTurns = 2,
                        connect = {
                            harness.connectAndKeepPuzzleText(
                                PuzzleSource.definitionFromResource("data/puzzles/bite-down.pzl").content,
                            )
                        },
                    ).runOneGame()

                val targetIndices =
                    harness.allMessages
                        .filter { it.hasSelectTargetsReq() }
                        .flatMap { it.selectTargetsReq.targetsList.map { selection -> selection.targetIdx } }
                        .distinct()
                targetIndices shouldBe listOf(1, 2)
                stats.completionReason shouldBe "max-turns"
            } finally {
                writer.close()
                runCatching { harness.shutdown() }
            }
        }

        test("bolt-face orders noncombat damage inside its resolution lifecycle before stack exit") {
            val harness = MatchFlowHarness(seed = 42L)
            val tempLog = Files.createTempFile("simclient-bolt-face-", ".log").toFile()
            val writer = tempLog.bufferedWriter()
            val playerLog = SyntheticArtifactWriter(out = writer, matchId = "simclient-bolt-face")
            try {
                SimClientDriver(
                    harness = harness,
                    log = playerLog,
                    maxTurns = 3,
                    connect = {
                        harness.connectAndKeepPuzzleText(
                            PuzzleSource.definitionFromResource("data/puzzles/bolt-face.pzl").content,
                        )
                    },
                ).runOneGame()
                val damageGsms =
                    harness.allMessages
                        .gameStateMessages()
                        .filter { gsm -> gsm.annotationsList.any { AnnotationType.DamageDealt_af5a in it.typeList } }
                damageGsms.shouldHaveSize(1)
                val damageGsm = damageGsms.single()
                val types = damageGsm.annotationsList.flatMap { it.typeList }

                assertSoftly {
                    types shouldBe
                        listOf(
                            AnnotationType.ResolutionStart,
                            AnnotationType.DamageDealt_af5a,
                            AnnotationType.SyntheticEvent,
                            AnnotationType.ModifiedLife,
                            AnnotationType.ResolutionComplete,
                            AnnotationType.ObjectIdChanged,
                            AnnotationType.ZoneTransfer_af5a,
                        )
                    damageGsm.annotationsList
                        .single { AnnotationType.DamageDealt_af5a in it.typeList }
                        .detailInt("type") shouldBe 2
                    damageGsm.turnInfo.step shouldNotBe Step.CombatDamage_a2cb
                }
            } finally {
                writer.close()
                runCatching { harness.shutdown() }
            }
        }

        test("forge-ai policy pays a convoke cast with Done when its plan uses a source the payment does not offer") {
            val harness =
                MatchFlowHarness(
                    seed = 42L,
                )
            val tempLog = Files.createTempFile("simclient-convoke-done-", ".log").toFile()
            val writer = tempLog.bufferedWriter()
            val playerLog = SyntheticArtifactWriter(out = writer, matchId = "simclient-convoke-done")
            try {
                val stats =
                    SimClientDriver(
                        harness = harness,
                        log = playerLog,
                        maxTurns = 2,
                        connect = {
                            harness.connectAndKeepPuzzleText(
                                """
                                [metadata]
                                Name:Convoke Done
                                Goal:Win
                                Turns:1
                                Difficulty:Easy
                                Description:Venerated Loxodon whose mana plan uses Mana Confluence.

                                [state]
                                ActivePlayer=Human
                                ActivePhase=Main1
                                HumanLife=20
                                AILife=20

                                humanhand=Venerated Loxodon
                                humanbattlefield=Plains;Plains;Plains;Plains;Mana Confluence;Savannah Lions
                                humanlibrary=Plains;Plains;Plains
                                ailibrary=Mountain;Mountain;Mountain
                                """.trimIndent(),
                            )
                        },
                        forgeAi = ForgeAiPolicy({ harness.bridge }, SeatId(1)),
                    ).runOneGame()

                val payCosts = harness.allMessages.filter { it.hasPayCostsReq() }
                val loxodon = harness.bridge.cardRepository.findGrpIdByName("Venerated Loxodon")
                withClue("${stats.completionReason} ${stats.promptProgressSamples.map { it.decisionKind }}") {
                    assertSoftly {
                        payCosts.shouldNotBeEmpty()
                        payCosts
                            .first()
                            .payCostsReq.autoTapActionsReq.autoTapSolutionsCount shouldBe 0
                        // The Done is submitted, not left for the payment to time out.
                        stats.noPendingByDecision["pass-priority"] shouldBe null
                        harness.allMessages
                            .gameStateMessages()
                            .flatMap { it.gameObjectsList }
                            .any { it.grpId == loxodon && it.zoneId == ZoneIds.BATTLEFIELD } shouldBe true
                    }
                }
            } finally {
                writer.close()
                runCatching { harness.shutdown() }
            }
        }
    })
