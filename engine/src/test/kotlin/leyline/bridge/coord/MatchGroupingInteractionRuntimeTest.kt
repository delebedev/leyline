package leyline.bridge.coord

import forge.game.card.Card
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.bridge.handoff.GroupingCandidateValue
import leyline.bridge.handoff.GroupingInteractionResult
import leyline.bridge.handoff.GroupingInteractionRuntime
import leyline.bridge.handoff.GroupingSourceValue
import leyline.bridge.handoff.GroupingWindowValue
import leyline.bridge.handoff.InteractivePromptBridge
import leyline.bridge.handoff.PromptRecord
import leyline.bridge.handoff.PromptRequest
import leyline.bridge.handoff.PromptSemantic
import leyline.bridge.handoff.ResolvedPromptRoute
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.PromptCandidateKind
import leyline.bridge.types.PromptCandidateRefDto
import leyline.bridge.types.SeatId
import leyline.bridge.types.StackAbilityKey
import leyline.game.bundle.BundleBuilder
import leyline.game.bundle.InvariantCheck
import leyline.game.bundle.InvariantChecker
import leyline.game.bundle.InvariantSelection
import leyline.game.mapping.PromptIds
import leyline.game.state.ProjectionViewer
import leyline.game.state.ProjectionViewerRole
import leyline.testkit.Board
import leyline.testkit.BoardTest
import wotc.mtgo.gre.external.messaging.Messages.AllowCancel
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GroupingContext
import wotc.mtgo.gre.external.messaging.Messages.SubZoneType
import wotc.mtgo.gre.external.messaging.Messages.Visibility
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class MatchGroupingInteractionRuntimeTest :
    BoardTest({
        val puzzle =
            """
            [metadata]
            Name:grouping runtime
            Goal:Win
            Turns:1

            [state]
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=Island
            humanlibrary=Mountain;Forest
            ailibrary=Forest
            """.trimIndent()

        fun cards(board: Board): List<Card> =
            board.human
                .getZone(ZoneType.Library)
                .cards
                .toList()
                .take(2)

        fun request(
            board: Board,
            context: GroupingContext,
        ): PromptRequest {
            val options = cards(board)
            val source =
                board.human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .single()
            val semantic = if (context == GroupingContext.Surveil) PromptSemantic.GroupingSurveil else PromptSemantic.GroupingScry
            return PromptRequest(
                promptType = "choose_cards",
                message = "Arrange cards",
                options = options.map { it.name },
                min = 0,
                max = options.size,
                defaultIndex = 0,
                candidateRefs =
                    options.mapIndexed { index, card ->
                        PromptCandidateRefDto(index, PromptCandidateKind.Card, card.id, ZoneType.Library.name)
                    },
                route = ResolvedPromptRoute.Grouping(semantic, context),
                groupingSource = GroupingSourceValue(ForgeCardId(source.id), 0, false),
            )
        }

        fun awaitPublished(coordinator: MatchCutCoordinator): leyline.bridge.handoff.PublishedGroupingInteraction {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            var published = coordinator.grouping.current()
            while (published == null && System.nanoTime() < deadline) {
                Thread.onSpinWait()
                published = coordinator.grouping.current()
            }
            return checkNotNull(published)
        }

        test("private window chooser guard skips Player-less rosters and rejects another player's seat") {
            val board = startPuzzleAtMain1(puzzle)
            val builder = board.bundleBuilder()
            val window =
                GroupingWindowValue(
                    context = GroupingContext.Scry_a0f6,
                    candidates = cards(board).mapIndexed { index, card -> GroupingCandidateValue(index, ForgeCardId(card.id)) },
                    source = null,
                    defaultOptionIndex = 0,
                    singleCardChoice = false,
                )

            fun route(
                seat: Int,
                role: ProjectionViewerRole,
            ) = BundleBuilder.ViewerRoute(ProjectionViewer(SeatId(seat), role), builder)

            val spectators =
                shouldThrow<IllegalArgumentException> {
                    builder.prepareGroupingWindow(
                        board.game,
                        board.counter,
                        window,
                        listOf(route(1, ProjectionViewerRole.SeatObserver), route(2, ProjectionViewerRole.SeatObserver)),
                    )
                }
            val otherPlayer =
                shouldThrow<IllegalArgumentException> {
                    builder.prepareGroupingWindow(board.game, board.counter, window, listOf(route(2, ProjectionViewerRole.Player)))
                }
            assertSoftly {
                // A Player-less roster reaches the shared state-bearing prompt check, not the chooser guard.
                spectators.message shouldBe "A state-bearing prompt requires one Player viewer"
                otherPlayer.message shouldBe "Private prompt for seat 1 would be sent to seat 2"
            }
        }

        test("Scry candidates reach only the choosing player") {
            val board = startPuzzleAtMain1(puzzle)
            val coordinator = board.bridge.cutCoordinator
            coordinator.registerViewer(SeatId(2))
            coordinator.registerViewer(SeatId(3), ProjectionViewerRole.Observer)
            listOf(SeatId(1), SeatId(2), SeatId(3)).forEach(coordinator::drain)
            val options = cards(board)
            val finished = CountDownLatch(1)
            Thread {
                coordinator.grouping.awaitGrouping(request(board, GroupingContext.Scry_a0f6), options, 3_000)
                finished.countDown()
            }.start()

            val published = awaitPublished(coordinator)
            val chooserMessages = coordinator.drain(SeatId(1)).flatten()
            val group = chooserMessages.single { it.hasGroupReq() }
            val candidateIds = group.groupReq.instanceIdsList
            assertSoftly {
                chooserMessages
                    .filter { it.hasGameStateMessage() }
                    .flatMap { it.gameStateMessage.annotationsList }
                    .filter { AnnotationType.MultistepEffectStarted in it.typeList }
                    .shouldBeEmpty()
                listOf(SeatId(2), SeatId(3)).forEach { viewer ->
                    val batches = coordinator.drain(viewer)
                    InvariantChecker(InvariantSelection.only("viewer identity", InvariantCheck.ViewerIdentity))
                        .apply { batches.forEach(::processAll) }
                        .violations
                        .shouldBeEmpty()
                    batches
                        .flatten()
                        .filter { it.hasGameStateMessage() }
                        .flatMap { it.gameStateMessage.gameObjectsList }
                        .filter { it.instanceId in candidateIds }
                        .shouldBeEmpty()
                }
                coordinator.acceptSettled(groupResp(candidateIds, emptyList()), published.gameStateId) shouldBe true
                finished.await(3, TimeUnit.SECONDS) shouldBe true
            }
        }

        test("Scry publishes private candidates with GroupReq and preserves the exact top order") {
            val board = startPuzzleAtMain1(puzzle)
            val coordinator = board.bridge.cutCoordinator
            coordinator.drain(SeatId(1))
            val options = cards(board)
            val result = AtomicReference<GroupingInteractionResult>()
            val finished = CountDownLatch(1)
            Thread {
                result.set(coordinator.grouping.awaitGrouping(request(board, GroupingContext.Scry_a0f6), options, 3_000))
                finished.countDown()
            }.start()

            val published = awaitPublished(coordinator)
            val batch = coordinator.drain(SeatId(1)).single()
            val state = batch.single { it.hasGameStateMessage() }.gameStateMessage
            val group = batch.single { it.hasGroupReq() }
            val reversed = group.groupReq.instanceIdsList.reversed()
            val exposed = state.gameObjectsList.filter { it.instanceId in group.groupReq.instanceIdsList }

            assertSoftly {
                batch.map { it.type } shouldContainExactly
                    listOf(
                        wotc.mtgo.gre.external.messaging.Messages.GREMessageType.GameStateMessage_695e,
                        wotc.mtgo.gre.external.messaging.Messages.GREMessageType.GroupReq_695e,
                    )
                group.gameStateId shouldBe published.gameStateId
                group.prompt.promptId shouldBe PromptIds.GROUP_SCRY
                group.groupReq.context shouldBe GroupingContext.Scry_a0f6
                group.groupReq.groupSpecsList[1].subZoneType shouldBe SubZoneType.Bottom
                group.allowCancel shouldBe AllowCancel.No_a526
                group.groupReq.sourceId shouldBe
                    board.instanceId(
                        board.human
                            .getZone(ZoneType.Battlefield)
                            .cards
                            .single()
                            .id,
                    )
                exposed.size shouldBe 2
                exposed.all { it.visibility == Visibility.Private && it.viewersList == listOf(1) } shouldBe true
                coordinator.acceptSettled(groupResp(reversed, emptyList()), published.gameStateId) shouldBe true
                finished.await(3, TimeUnit.SECONDS) shouldBe true
                (result.get().topHandles[0] === options[1]) shouldBe true
                (result.get().topHandles[1] === options[0]) shouldBe true
            }
            coordinator.grouping.finalizeArrangement(result.get(), result.get().topHandles, emptyList())
            coordinator.grouping
                .pollArrangement(SeatId(2), GroupingContext.Scry_a0f6)
                .shouldBeNull()
            val arranged =
                coordinator.grouping
                    .pollArrangement(SeatId(1), GroupingContext.Scry_a0f6)
                    .shouldNotBeNull()
            arranged.topIds shouldContainExactly reversed
            coordinator.grouping
                .current()
                .shouldBeNull()
        }

        test("Surveil maps the exact away handle and rejects stale or incomplete partitions") {
            val board = startPuzzleAtMain1(puzzle)
            val coordinator = board.bridge.cutCoordinator
            coordinator.drain(SeatId(1))
            val options = cards(board)
            val result = AtomicReference<GroupingInteractionResult>()
            val finished = CountDownLatch(1)
            Thread {
                result.set(coordinator.grouping.awaitGrouping(request(board, GroupingContext.Surveil), options, 3_000))
                finished.countDown()
            }.start()

            val published = awaitPublished(coordinator)
            val group = coordinator.drain(SeatId(1)).flatten().single { it.hasGroupReq() }
            val ids = group.groupReq.instanceIdsList
            assertSoftly {
                group.prompt.promptId shouldBe PromptIds.GROUP_SURVEIL
                group.groupReq.groupSpecsList[1].zoneType shouldBe wotc.mtgo.gre.external.messaging.Messages.ZoneType.Graveyard
                coordinator.acceptSettled(groupResp(ids, emptyList()), published.gameStateId + 1) shouldBe false
                coordinator.acceptSettled(groupResp(listOf(ids[0]), emptyList()), published.gameStateId) shouldBe
                    false
                coordinator.acceptSettled(groupResp(listOf(ids[0], ids[0]), emptyList()), published.gameStateId) shouldBe
                    false
                coordinator.acceptSettled(groupResp(listOf(ids[0]), listOf(Int.MAX_VALUE)), published.gameStateId) shouldBe
                    false
                coordinator.acceptSettled(groupResp(listOf(ids[0]), listOf(ids[1])), published.gameStateId) shouldBe
                    true
                finished.await(3, TimeUnit.SECONDS) shouldBe true
                (result.get().awayHandles.single() === options[1]) shouldBe true
                coordinator.acceptSettled(groupResp(ids, emptyList()), published.gameStateId) shouldBe false
            }
            coordinator.grouping.finalizeArrangement(result.get(), result.get().topHandles, result.get().awayHandles)
            coordinator.grouping
                .pollArrangement(SeatId(1), GroupingContext.Surveil)
                .shouldNotBeNull()
                .awayIds shouldContainExactly listOf(ids[1])
        }

        test("triggered Grouping uses the exact projected stack ability instead of its host card") {
            val board = startPuzzleAtMain1(puzzle)
            val coordinator = board.bridge.cutCoordinator
            coordinator.drain(SeatId(1))
            val options = cards(board)
            val host =
                board.human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .single()
            val abilityId = 98765
            val triggered =
                request(board, GroupingContext.Surveil).copy(
                    groupingSource = GroupingSourceValue(ForgeCardId(host.id), abilityId, abilityOnStack = true),
                )
            val result = AtomicReference<GroupingInteractionResult>()
            val finished = CountDownLatch(1)
            Thread {
                result.set(coordinator.grouping.awaitGrouping(triggered, options, 3_000))
                finished.countDown()
            }.start()

            val published = awaitPublished(coordinator)
            val group = coordinator.drain(SeatId(1)).flatten().single { it.hasGroupReq() }
            val exactAbilityId =
                board.bridge
                    .projectionStateSnapshot()
                    .identities
                    .keyToInstanceId
                    .getValue(StackAbilityKey.FromAbility(abilityId))
                    .value
            val hostId = board.instanceId(host.id)
            assertSoftly {
                group.groupReq.sourceId shouldBe exactAbilityId
                group.groupReq.sourceId shouldNotBe hostId
                coordinator.acceptSettled(groupResp(group.groupReq.instanceIdsList, emptyList()), published.gameStateId) shouldBe true
                finished.await(3, TimeUnit.SECONDS) shouldBe true
            }
            coordinator.grouping.finalizeArrangement(result.get(), result.get().topHandles, emptyList())
        }

        test("single-card history preserves the binary option domain for top away and timeout") {
            val board = startPuzzleAtMain1(puzzle)
            val card = cards(board).first()
            val singleRequest =
                request(board, GroupingContext.Scry_a0f6).copy(
                    promptType = "confirm",
                    options = listOf("Top of library", "Bottom of library"),
                    min = 1,
                    max = 1,
                    candidateRefs = listOf(PromptCandidateRefDto(0, PromptCandidateKind.Card, card.id, ZoneType.Library.name)),
                )

            fun historyResult(
                away: Boolean,
                timedOut: Boolean,
            ): PromptRecord {
                val promptBridge = InteractivePromptBridge(timeoutMs = 25)
                promptBridge.runtimeBindings =
                    leyline.bridge.handoff.PromptRuntimeBindings(
                        grouping =
                            object : GroupingInteractionRuntime {
                                override fun awaitGrouping(
                                    request: PromptRequest,
                                    candidateHandles: List<Card>,
                                    timeoutMs: Long?,
                                ): GroupingInteractionResult =
                                    GroupingInteractionResult(
                                        interactionId = "grouping-history",
                                        context = GroupingContext.Scry_a0f6,
                                        topHandles = if (away) emptyList() else listOf(card),
                                        awayHandles = if (away) listOf(card) else emptyList(),
                                        timedOut = timedOut,
                                    )

                                override fun finalizeArrangement(
                                    result: GroupingInteractionResult,
                                    finalTopHandles: List<Card>,
                                    awayHandles: List<Card>,
                                ) = Unit
                            },
                    )
                promptBridge.requestGrouping(singleRequest, listOf(card))
                return promptBridge.history.single()
            }

            assertSoftly {
                historyResult(away = false, timedOut = false).result shouldContainExactly listOf(0)
                historyResult(away = true, timedOut = false).result shouldContainExactly listOf(1)
                historyResult(away = false, timedOut = true).result shouldContainExactly listOf(0)
            }
        }
    })
