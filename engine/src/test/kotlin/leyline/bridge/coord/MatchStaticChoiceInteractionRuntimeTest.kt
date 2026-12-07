package leyline.bridge.coord

import forge.card.ColorSet
import forge.card.MagicColor
import forge.game.trigger.WrappedAbility
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import leyline.bridge.forge.PlayerController
import leyline.bridge.handoff.InteractivePromptBridge
import leyline.bridge.handoff.PromptRequest
import leyline.bridge.handoff.PromptRouteResolver
import leyline.bridge.handoff.PromptSemantic
import leyline.bridge.handoff.PublishedStaticChoiceInteraction
import leyline.bridge.handoff.StaticChoiceCancelledException
import leyline.bridge.handoff.StaticChoiceKind
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.PrioritySignal
import leyline.bridge.types.SeatId
import leyline.bridge.types.StaticChoiceIds
import leyline.game.codes.DetailKeys
import leyline.game.mapping.PromptIds
import leyline.game.mapping.ZoneIds
import leyline.testkit.Board
import leyline.testkit.BoardTest
import leyline.testkit.annotations
import leyline.testkit.detailIntList
import wotc.mtgo.gre.external.messaging.Messages.AllowCancel
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import wotc.mtgo.gre.external.messaging.Messages.IdType
import wotc.mtgo.gre.external.messaging.Messages.OptionContext
import wotc.mtgo.gre.external.messaging.Messages.ParameterType
import wotc.mtgo.gre.external.messaging.Messages.SelectionContext
import wotc.mtgo.gre.external.messaging.Messages.SelectionListType
import wotc.mtgo.gre.external.messaging.Messages.SelectionValidationType
import wotc.mtgo.gre.external.messaging.Messages.StaticList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class MatchStaticChoiceInteractionRuntimeTest :
    BoardTest({
        val puzzle =
            """
            [metadata]
            Name:static choice runtime
            Goal:Win
            Turns:1

            [state]
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=Island;Grizzly Bears
            aibattlefield=Hurloon Minotaur
            humanlibrary=Forest
            ailibrary=Forest
            """.trimIndent()

        data class Case(
            val semantic: PromptSemantic,
            val kind: StaticChoiceKind,
            val labels: List<String>,
            val values: List<Int>,
            val staticList: StaticList,
            val listType: SelectionListType,
            val outerPromptId: Int,
        )

        val cases =
            listOf(
                Case(
                    PromptSemantic.StaticColorChoice,
                    StaticChoiceKind.Color,
                    listOf("Red", "Blue"),
                    listOf(StaticChoiceIds.colorIdForName("Red")!!, StaticChoiceIds.colorIdForName("Blue")!!),
                    StaticList.CardColors,
                    SelectionListType.StaticSubset,
                    PromptIds.CHOOSE_COLOR,
                ),
                Case(
                    PromptSemantic.StaticSubtypeChoice,
                    StaticChoiceKind.Subtype,
                    listOf("Goblin", "Human"),
                    listOf(StaticChoiceIds.subtypeIdFor("Goblin")!!, StaticChoiceIds.subtypeIdFor("Human")!!),
                    StaticList.SubTypes,
                    SelectionListType.StaticSubset,
                    PromptIds.CHOOSE_TYPE,
                ),
                Case(
                    PromptSemantic.StaticParityChoice,
                    StaticChoiceKind.Parity,
                    listOf("Odds", "Evens"),
                    listOf(StaticChoiceIds.parityIdForName("Odds")!!, StaticChoiceIds.parityIdForName("Evens")!!),
                    StaticList.Parities,
                    SelectionListType.Static,
                    PromptIds.CHOOSE_TYPE,
                ),
            )

        fun sourceId(board: Board): Int =
            board.human
                .getZone(ZoneType.Battlefield)
                .cards
                .single { it.name == "Island" }
                .id

        fun request(
            board: Board,
            case: Case,
            source: Int? = sourceId(board),
            min: Int = 1,
            max: Int = 1,
            defaultIndex: Int = 0,
        ): PromptRequest =
            PromptRequest(
                promptType = "choose_one",
                message = "Choose one",
                options = case.labels,
                min = min,
                max = max,
                defaultIndex = defaultIndex,
                route = PromptRouteResolver.resolve(case.semantic),
                sourceEntityId = source,
                staticList = case.staticList,
                staticOptionIds = case.values,
            )

        fun awaitPublished(coordinator: MatchCutCoordinator): PublishedStaticChoiceInteraction {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            var published = coordinator.staticChoices.current()
            while (published == null && System.nanoTime() < deadline) {
                Thread.onSpinWait()
                published = coordinator.staticChoices.current()
            }
            return checkNotNull(published)
        }

        cases.forEach { case ->
            test("${case.semantic} publishes its exact value envelope and returns the original option index") {
                val board = startPuzzleAtMain1(puzzle)
                val coordinator = board.bridge.cutCoordinator
                coordinator.drain(SeatId(1))
                val result = AtomicReference<List<Int>>()
                val finished = CountDownLatch(1)
                Thread {
                    result.set(coordinator.staticChoices.awaitSelection(request(board, case), 3_000))
                    finished.countDown()
                }.start()

                val published = awaitPublished(coordinator)
                val batch = coordinator.drain(SeatId(1)).single()
                val message = batch.single { it.hasSelectNReq() }
                val req = message.selectNReq
                val sourceInstanceId =
                    board.bridge
                        .projectionStateSnapshot()
                        .identities.forgeIdToInstanceId
                        .getValue(ForgeCardId(sourceId(board)))
                        .value
                val sourceParameter = message.prompt.parametersList.single()
                val state = batch.first().gameStateMessage
                val evenCreatureId =
                    board.instanceId(
                        board.human
                            .getZone(ZoneType.Battlefield)
                            .cards
                            .single { it.name == "Grizzly Bears" }
                            .id,
                    )
                val oddCreatureId =
                    board.instanceId(
                        board.ai
                            .getZone(ZoneType.Battlefield)
                            .cards
                            .single { it.name == "Hurloon Minotaur" }
                            .id,
                    )

                assertSoftly {
                    batch.map { it.type } shouldContainExactly listOf(GREMessageType.GameStateMessage_695e, GREMessageType.SelectNreq)
                    batch.first().gameStateMessage.pendingMessageCount shouldBe 1
                    state.turnInfo.decisionPlayer shouldBe 1
                    published.kind shouldBe case.kind
                    req.context shouldBe SelectionContext.Resolution_a163
                    req.listType shouldBe case.listType
                    req.validationType shouldBe SelectionValidationType.NonRepeatable
                    req.optionContext shouldBe OptionContext.Resolution_a9d7
                    req.idType shouldBe IdType.None_ab2c
                    req.staticList shouldBe case.staticList
                    req.minSel shouldBe 1
                    req.maxSel shouldBe 1
                    req.minWeight shouldBe Int.MIN_VALUE
                    req.maxWeight shouldBe Int.MAX_VALUE
                    req.prompt.parametersList.shouldBeEmpty()
                    req.idsList shouldBe if (case.listType == SelectionListType.StaticSubset) case.values else emptyList()
                    req.sourceId shouldBe sourceInstanceId
                    message.prompt.promptId shouldBe case.outerPromptId
                    sourceParameter.parameterName shouldBe "CardId"
                    sourceParameter.type shouldBe ParameterType.Number
                    sourceParameter.numberValue shouldBe sourceInstanceId
                    message.allowCancel shouldBe AllowCancel.No_a526
                    if (case.kind == StaticChoiceKind.Parity) {
                        val decorations = state.annotations(AnnotationType.SelectNdecoration)
                        decorations.map { it.affectedIdsList.single() } shouldContainExactly listOf(0, 1)
                        decorations[0].detailIntList(DetailKeys.AFFECTED_OBJECTS) shouldContainExactly
                            listOf(evenCreatureId)
                        decorations[1].detailIntList(DetailKeys.AFFECTED_OBJECTS) shouldContainExactly
                            listOf(oddCreatureId)
                        state.annotations(AnnotationType.ResolutionStart).single().affectorId shouldBe sourceInstanceId
                    }
                    coordinator.acceptSettled(leyline.testkit.selectNResp(listOf(case.values[1])), published.gameStateId) shouldBe true
                    finished.await(3, TimeUnit.SECONDS) shouldBe true
                    result.get() shouldContainExactly listOf(1)
                    coordinator.staticChoices
                        .current()
                        .shouldBeNull()
                }
            }
        }

        for (allowCancel in listOf(true, false)) {
            test("named choice with allowCancel=$allowCancel ${if (allowCancel) "accepts" else "refuses"} a cancellation") {
                val board = startPuzzleAtMain1(puzzle)
                val coordinator = board.bridge.cutCoordinator
                coordinator.drain(SeatId(1))
                val outcome = AtomicReference<Any>()
                val finished = CountDownLatch(1)
                Thread {
                    outcome.set(
                        runCatching {
                            coordinator.staticChoices.awaitSelection(
                                PromptRequest(
                                    promptType = "choose_one",
                                    message = "Choose one",
                                    options = listOf("First", "Second"),
                                    route = PromptRouteResolver.resolve(PromptSemantic.NamedChoice),
                                    sourceEntityId = sourceId(board),
                                    staticOptionIds = listOf(1, 2),
                                    allowCancel = allowCancel,
                                ),
                                3_000,
                            )
                        }.fold({ it }, { it }),
                    )
                    finished.countDown()
                }.start()
                val published = awaitPublished(coordinator)
                val message =
                    coordinator
                        .drain(SeatId(1))
                        .flatten()
                        .single { it.hasSelectNReq() }

                assertSoftly {
                    message.allowCancel shouldBe if (allowCancel) AllowCancel.Abort else AllowCancel.No_a526
                    coordinator.acceptSettled(leyline.testkit.cancelActionReq(), published.gameStateId) shouldBe allowCancel
                    if (allowCancel) {
                        finished.await(3, TimeUnit.SECONDS) shouldBe true
                        (outcome.get() is StaticChoiceCancelledException) shouldBe true
                    } else {
                        coordinator.acceptSettled(leyline.testkit.selectNResp(listOf(2)), published.gameStateId) shouldBe true
                        finished.await(3, TimeUnit.SECONDS) shouldBe true
                        outcome.get() shouldBe listOf(1)
                    }
                }
            }
        }

        test("source-less multi-color choice preserves bounds and selected value order") {
            val board = startPuzzleAtMain1(puzzle)
            val coordinator = board.bridge.cutCoordinator
            coordinator.drain(SeatId(1))
            val case = cases.single { it.kind == StaticChoiceKind.Color }
            val result = AtomicReference<List<Int>>()
            val finished = CountDownLatch(1)
            Thread {
                result.set(
                    coordinator.staticChoices.awaitSelection(
                        request(board, case, source = null, min = 1, max = 2),
                        3_000,
                    ),
                )
                finished.countDown()
            }.start()
            val published = awaitPublished(coordinator)
            val req =
                coordinator
                    .drain(SeatId(1))
                    .flatten()
                    .single { it.hasSelectNReq() }
                    .selectNReq

            coordinator.acceptSettled(leyline.testkit.selectNResp(listOf(case.values[1], case.values[0])), published.gameStateId) shouldBe
                true

            assertSoftly {
                req.sourceId shouldBe 0
                req.minSel shouldBe 1
                req.maxSel shouldBe 2
                finished.await(3, TimeUnit.SECONDS) shouldBe true
                result.get() shouldContainExactly listOf(1, 0)
                board.bridge
                    .promptBridge(SeatId(1))
                    .journal
                    .snapshotChoiceResults()
                    .shouldBeEmpty()
            }
        }

        test("an up-to-two color choice over one offered color asks for that color or none") {
            val board = startPuzzleAtMain1(puzzle)
            val coordinator = board.bridge.cutCoordinator
            coordinator.drain(SeatId(1))
            val controller = board.human.controller as PlayerController
            val result = AtomicReference<ColorSet>()
            val failure = AtomicReference<Throwable?>()
            val finished = CountDownLatch(1)
            Thread {
                try {
                    board.bridge.promptBridge(SeatId(1)).setDiagnosticContext(board.game, Thread.currentThread())
                    result.set(controller.chooseColors("Choose up to two colors", null, 0, 2, ColorSet.fromMask(MagicColor.RED.toInt())))
                } catch (error: Throwable) {
                    failure.set(error)
                } finally {
                    finished.countDown()
                }
            }.start()

            val published = awaitPublished(coordinator)
            val req =
                coordinator
                    .drain(SeatId(1))
                    .flatten()
                    .single { it.hasSelectNReq() }
                    .selectNReq

            assertSoftly {
                req.minSel shouldBe 0
                req.maxSel shouldBe 1
                req.idsList shouldContainExactly listOf(StaticChoiceIds.colorIdForMask(MagicColor.RED))
                coordinator.acceptSettled(leyline.testkit.selectNResp(req.idsList), published.gameStateId) shouldBe true
                finished.await(3, TimeUnit.SECONDS) shouldBe true
                failure.get().shouldBeNull()
                result.get() shouldBe ColorSet.fromMask(MagicColor.RED.toInt())
            }
        }

        test("color-or-colorless callback publishes the exact subset and returns the selected color mask") {
            val board = startPuzzleAtMain1(puzzle)
            val coordinator = board.bridge.cutCoordinator
            coordinator.drain(SeatId(1))
            val source =
                board.human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .single { it.name == "Island" }
            val controller = board.human.controller as PlayerController
            val result = AtomicReference<Byte>()
            val failure = AtomicReference<Throwable?>()
            val finished = CountDownLatch(1)
            Thread {
                try {
                    board.bridge.promptBridge(SeatId(1)).setDiagnosticContext(board.game, Thread.currentThread())
                    result.set(
                        controller.chooseColorAllowColorless(
                            "Select mana to produce",
                            source,
                            ColorSet.fromMask(MagicColor.WHITE.toInt() or MagicColor.BLUE.toInt()),
                        ),
                    )
                } catch (error: Throwable) {
                    failure.set(error)
                } finally {
                    finished.countDown()
                }
            }.start()

            val published = awaitPublished(coordinator)
            val req =
                coordinator
                    .drain(SeatId(1))
                    .flatten()
                    .single { it.hasSelectNReq() }
                    .selectNReq

            assertSoftly {
                req.listType shouldBe SelectionListType.StaticSubset
                req.staticList shouldBe StaticList.CardColors
                req.idsList shouldContainExactly listOf(1, 2, 0)
                coordinator.acceptSettled(leyline.testkit.selectNResp(listOf(0)), published.gameStateId) shouldBe true
                finished.await(3, TimeUnit.SECONDS) shouldBe true
                failure.get().shouldBeNull()
                result.get() shouldBe MagicColor.COLORLESS
            }
        }

        test("color callback over some colors offers only those colors and returns the selected color mask") {
            val board = startPuzzleAtMain1(puzzle)
            val coordinator = board.bridge.cutCoordinator
            coordinator.drain(SeatId(1))
            val controller = board.human.controller as PlayerController
            val result = AtomicReference<Byte>()
            val failure = AtomicReference<Throwable?>()
            val finished = CountDownLatch(1)
            Thread {
                try {
                    board.bridge.promptBridge(SeatId(1)).setDiagnosticContext(board.game, Thread.currentThread())
                    result.set(controller.chooseColor("Choose a new color", null, ColorSet.fromMask(MagicColor.WHITE.toInt()).inverse()))
                } catch (error: Throwable) {
                    failure.set(error)
                } finally {
                    finished.countDown()
                }
            }.start()

            val published = awaitPublished(coordinator)
            val req =
                coordinator
                    .drain(SeatId(1))
                    .flatten()
                    .single { it.hasSelectNReq() }
                    .selectNReq
            val black = checkNotNull(StaticChoiceIds.colorIdForName("Black"))

            assertSoftly {
                req.listType shouldBe SelectionListType.StaticSubset
                req.staticList shouldBe StaticList.CardColors
                req.idsList shouldContainExactly listOf("Blue", "Black", "Red", "Green").map { StaticChoiceIds.colorIdForName(it) }
                coordinator.acceptSettled(leyline.testkit.selectNResp(listOf(black)), published.gameStateId) shouldBe true
                finished.await(3, TimeUnit.SECONDS) shouldBe true
                failure.get().shouldBeNull()
                result.get() shouldBe MagicColor.BLACK
            }
        }

        for ((options, selected) in listOf(
            listOf("white", "blue", "black", "red", "green") to "red",
            listOf("red", "colorless", "blue") to "colorless",
        )) {
            test("protection callback preserves offered qualities $options and selected $selected") {
                val board = startPuzzleAtMain1(puzzle)
                val coordinator = board.bridge.cutCoordinator
                coordinator.drain(SeatId(1))
                val source = board.human.battlefield.card("Island")
                val controller = board.human.controller as PlayerController
                val result = AtomicReference<String>()
                val finished = CountDownLatch(1)
                Thread {
                    try {
                        board.bridge.promptBridge(SeatId(1)).setDiagnosticContext(board.game, Thread.currentThread())
                        result.set(controller.chooseProtectionType(source.spellAbilities.first(), options))
                    } finally {
                        finished.countDown()
                    }
                }.start()
                val published = awaitPublished(coordinator)
                val req =
                    coordinator
                        .drain(SeatId(1))
                        .flatten()
                        .single { it.hasSelectNReq() }
                        .selectNReq
                val ids = options.map { if (it == "colorless") 0 else StaticChoiceIds.colorIdForName(it)!! }
                assertSoftly {
                    req.listType shouldBe SelectionListType.StaticSubset
                    req.staticList shouldBe StaticList.CardColors
                    req.idsList shouldContainExactly ids
                    coordinator.acceptSettled(
                        leyline.testkit.selectNResp(listOf(ids[options.indexOf(selected)])),
                        published.gameStateId,
                    ) shouldBe true
                    finished.await(3, TimeUnit.SECONDS) shouldBe true
                    result.get() shouldBe selected
                }
            }
        }

        for (selected in listOf("red", "Artifact")) {
            test("mixed protection qualities publish every exact label and return $selected") {
                val board = startPuzzleAtMain1(puzzle)
                val coordinator = board.bridge.cutCoordinator
                coordinator.drain(SeatId(1))
                val source = board.human.battlefield.card("Island")
                val controller = board.human.controller as PlayerController
                val result = AtomicReference<String>()
                val finished = CountDownLatch(1)
                val options = listOf("red", "Artifact")
                Thread {
                    try {
                        board.bridge.promptBridge(SeatId(1)).setDiagnosticContext(board.game, Thread.currentThread())
                        result.set(controller.chooseProtectionType(source.spellAbilities.first(), options))
                    } finally {
                        finished.countDown()
                    }
                }.start()
                val published = awaitPublished(coordinator)
                val req =
                    coordinator
                        .drain(SeatId(1))
                        .flatten()
                        .single { it.hasSelectNReq() }
                        .selectNReq
                assertSoftly {
                    req.listType shouldBe SelectionListType.Dynamic
                    req.idType shouldBe IdType.PromptParameterIndex
                    req.idsList shouldContainExactly listOf(1, 2)
                    req.prompt.parametersList.map { it.type } shouldContainExactly List(2) { ParameterType.NonLocalizedString }
                    req.prompt.parametersList.map { it.stringValue } shouldContainExactly options
                    coordinator.acceptSettled(
                        leyline.testkit.selectNResp(listOf(options.indexOf(selected) + 1)),
                        published.gameStateId,
                    ) shouldBe true
                    finished.await(3, TimeUnit.SECONDS) shouldBe true
                    result.get() shouldBe selected
                }
            }
        }

        test("colorless-only callback resolves without publishing a prompt") {
            val board = startPuzzleAtMain1(puzzle)
            val coordinator = board.bridge.cutCoordinator
            coordinator.drain(SeatId(1))
            val source =
                board.human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .single { it.name == "Island" }
            val controller = board.human.controller as PlayerController

            board.bridge.promptBridge(SeatId(1)).setDiagnosticContext(board.game, Thread.currentThread())
            controller.chooseColorAllowColorless("Select mana to produce", source, ColorSet.fromMask(0)) shouldBe
                MagicColor.COLORLESS
            coordinator.staticChoices.current().shouldBeNull()
        }

        test("choice fact is staged before the engine waiter is released") {
            val board = startPuzzleAtMain1(puzzle)
            val coordinator = board.bridge.cutCoordinator
            coordinator.drain(SeatId(1))
            val case = cases.single { it.kind == StaticChoiceKind.Parity }
            val responseEntered = CountDownLatch(1)
            val releaseResponse = CountDownLatch(1)
            val finished = CountDownLatch(1)
            coordinator.staticChoices.beforeResponseComplete = {
                responseEntered.countDown()
                check(releaseResponse.await(3, TimeUnit.SECONDS))
            }
            Thread {
                coordinator.staticChoices.awaitSelection(request(board, case), 3_000)
                finished.countDown()
            }.start()
            val published = awaitPublished(coordinator)
            coordinator.drain(SeatId(1))
            val submitted = AtomicReference<Boolean>()
            val submitFinished = CountDownLatch(1)
            Thread {
                submitted.set(
                    coordinator.acceptSettled(leyline.testkit.selectNResp(listOf(case.values[1])), published.gameStateId),
                )
                submitFinished.countDown()
            }.start()
            responseEntered.await(3, TimeUnit.SECONDS) shouldBe true
            val choice =
                board.bridge
                    .promptBridge(SeatId(1))
                    .journal
                    .snapshotChoiceResults()
                    .single()
                    .result

            assertSoftly {
                choice.sourceForgeCardId.value shouldBe sourceId(board)
                choice.choiceValue shouldBe case.values[1]
                choice.choiceDomain shouldBe StaticList.Parities.number
                choice.sentiment shouldBe 2
                finished.count shouldBe 1
            }
            releaseResponse.countDown()
            assertSoftly {
                finished.await(3, TimeUnit.SECONDS) shouldBe true
                submitFinished.await(3, TimeUnit.SECONDS) shouldBe true
                submitted.get() shouldBe true
            }
        }

        test("timeout uses the configured original default index, or declines an optional zone search, and retires the window") {
            val board = startPuzzleAtMain1(puzzle)
            val coordinator = board.bridge.cutCoordinator
            coordinator.drain(SeatId(1))
            val case = cases.single { it.kind == StaticChoiceKind.Color }
            val signal = PrioritySignal()
            val prompt =
                InteractivePromptBridge(timeoutMs = 25, prioritySignal = signal, strict = false).also {
                    it.runtimeBindings = coordinator.prompts.bindings(SeatId(1))
                }
            val result = prompt.requestStaticChoice(request(board, case, source = null, defaultIndex = 1))
            val optionalColor = prompt.requestStaticChoice(request(board, case, source = null, min = 0, max = 2, defaultIndex = 1))
            val optionalZones =
                prompt.requestStaticChoice(
                    PromptRequest(
                        promptType = "choose_zones",
                        message = "Select zones to search",
                        options = listOf("Library", "Graveyard"),
                        min = 0,
                        max = 2,
                        route = PromptRouteResolver.resolve(PromptSemantic.SearchZoneChoice),
                        staticOptionIds = listOf(ZoneIds.P1_LIBRARY, ZoneIds.P1_GRAVEYARD),
                    ),
                )

            assertSoftly {
                result shouldContainExactly listOf(1)
                withClue("an optional color choice keeps its default") { optionalColor shouldContainExactly listOf(1) }
                withClue("an optional zone search declines on timeout") { optionalZones shouldBe emptyList() }
                signal.awaitSignal(3_000) shouldBe true
                coordinator.staticChoices
                    .current()
                    .shouldBeNull()
                coordinator.drain(SeatId(1)).map { batch -> batch.count { it.hasSelectNReq() } } shouldBe listOf(1, 1, 1)
            }
        }

        test("an unanswered trigger order leaves the order to the game, held in Pending until the abilities are placed") {
            val board =
                startPuzzleAtMain1(
                    puzzle.replace("humanbattlefield=Island;Grizzly Bears", "humanbattlefield=Soul Warden;Impassioned Orator"),
                )
            val coordinator = board.bridge.cutCoordinator
            coordinator.drain(SeatId(1))
            val triggers =
                board.human.getZone(ZoneType.Battlefield).cards.map { card ->
                    val trigger = card.triggers.first { it.overridingAbility != null }
                    WrappedAbility(trigger, trigger.overridingAbility, board.human)
                }
            val seatPrompts = board.bridge.promptBridge(SeatId(1))
            val prompt =
                InteractivePromptBridge(timeoutMs = 25, strict = false).also {
                    it.runtimeBindings = coordinator.prompts.bindings(SeatId(1))
                }
            // Projection reads the seat's ordering abilities; the short-timeout bridge asks.
            seatPrompts.orderingTriggers = triggers
            val ordering = StaticChoiceCoordinator(prompt)
            val ordered =
                try {
                    ordering.orderTriggers(triggers)
                } finally {
                    seatPrompts.orderingTriggers = emptyList()
                }
            val heldUntilPlaced = prompt.orderingTriggers
            ordering.triggersPlaced()

            assertSoftly {
                ordered shouldContainExactly triggers
                heldUntilPlaced shouldContainExactly triggers
                prompt.orderingTriggers.shouldBeEmpty()
                coordinator.staticChoices
                    .current()
                    .shouldBeNull()
                val request = coordinator.drain(SeatId(1)).flatten().single { it.hasSelectNReq() }
                request.selectNReq.context shouldBe SelectionContext.TriggeredAbility_c799
                request.selectNReq.idsCount shouldBe 2
            }
        }
    })
