package leyline.bridge.coord

import forge.game.ability.ApiType
import forge.game.ability.effects.CharmEffect
import forge.game.card.Card
import forge.game.spellability.AbilitySub
import forge.game.spellability.SpellAbility
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import leyline.bridge.handoff.ModalChoiceInteractionResult
import leyline.bridge.handoff.PromptRequest
import leyline.bridge.handoff.PromptRouteResolver
import leyline.bridge.handoff.PromptSemantic
import leyline.bridge.handoff.PublishedModalChoiceInteraction
import leyline.bridge.types.SeatId
import leyline.testkit.Board
import leyline.testkit.BoardTest
import wotc.mtgo.gre.external.messaging.Messages.AllowCancel
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionResp
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionType
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionsResp
import wotc.mtgo.gre.external.messaging.Messages.ClientMessageType
import wotc.mtgo.gre.external.messaging.Messages.ClientToGREMessage
import wotc.mtgo.gre.external.messaging.Messages.FailureReason
import wotc.mtgo.gre.external.messaging.Messages.GREMessageType
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class MatchModalChoiceRuntimeTest :
    BoardTest({
        fun source(board: Board): Card =
            board.human
                .getZone(ZoneType.Hand)
                .cards
                .single { it.name == "Trufflesnout" }

        fun ability(card: Card): SpellAbility = card.triggers.mapNotNull { it.ensureAbility() }.first { it.api == ApiType.Charm }

        fun possible(sa: SpellAbility): List<AbilitySub> = CharmEffect.makePossibleOptions(sa).toList()

        fun request(
            options: List<AbilitySub>,
            min: Int = 1,
            max: Int = 1,
        ): PromptRequest =
            PromptRequest(
                promptType = "choose_mode",
                message = "Choose a mode",
                options = options.map { it.description ?: it.toString() },
                min = min,
                max = max,
                route = PromptRouteResolver.resolve(PromptSemantic.ModalChoice),
            )

        fun awaitPublished(coordinator: MatchCutCoordinator): PublishedModalChoiceInteraction {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            var published = coordinator.modalChoices.current()
            while (published == null && System.nanoTime() < deadline) {
                Thread.onSpinWait()
                published = coordinator.modalChoices.current()
            }
            return checkNotNull(published)
        }

        for ((caster, cancels) in listOf("human" to true, "AI" to false)) {
            test("a cast-time mode choice activated by the $caster ${if (cancels) "may" else "may not"} be cancelled") {
                val board =
                    startPuzzleAtMain1(
                        """
                        [metadata]
                        Name:modal cancel rule
                        Goal:Win
                        Turns:1

                        [state]
                        ActivePlayer=Human
                        ActivePhase=Main1
                        HumanLife=20
                        AILife=20
                        humanhand=Abzan Charm
                        humanlibrary=Forest
                        ailibrary=Forest
                        """.trimIndent(),
                    )
                val sa =
                    board.human.hand
                        .card("Abzan Charm")
                        .firstSpellAbility
                        .also { it.activatingPlayer = if (cancels) board.human else board.ai }
                board.bridge.cutCoordinator.modalChoices
                    .mayCancel(PromptSemantic.ModalChoice, sa) shouldBe cancels
            }
        }

        test("a Charm whose client modes match its choices keeps the modal route") {
            val board =
                startPuzzleAtMain1(
                    """
                    [metadata]
                    Name:modal charm route
                    Goal:Win
                    Turns:1

                    [state]
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanhand=Abzan Charm
                    humanlibrary=Forest
                    ailibrary=Forest
                    """.trimIndent(),
                )
            val card = board.human.hand.card("Abzan Charm")
            val sa = card.firstSpellAbility.also { it.activatingPlayer = board.human }
            val modes = sa.getAdditionalAbilityList("Choices")
            assertSoftly {
                modes.size shouldBe 3
                board.bridge.cutCoordinator.modalChoices
                    .identifiesModes(modes, card, sa) shouldBe true
            }
        }

        for (selectedIndex in listOf(0, 1)) {
            test("human vote publishes named options and returns option $selectedIndex without a cast marker") {
                val board = startPuzzleAtMain1FromResource("data/puzzles/selvala-vote.pzl")
                val coordinator = board.bridge.cutCoordinator
                coordinator.drain(SeatId(1))
                val card = board.human.hand.card("Selvala's Stampede")
                val sa = card.firstSpellAbility.also { it.activatingPlayer = board.human }
                val choices = sa.getAdditionalAbilityList("Choices")
                val selected = AtomicReference<Any>()
                val finished = CountDownLatch(1)
                Thread {
                    try {
                        board.bridge.promptBridge(SeatId(1)).setDiagnosticContext(board.game, Thread.currentThread())
                        selected.set(
                            board.bridge.humanController!!.vote(
                                sa,
                                "Cast your vote",
                                choices,
                                com.google.common.collect.ArrayListMultimap
                                    .create(),
                                board.human,
                                false,
                            ),
                        )
                    } finally {
                        finished.countDown()
                    }
                }.start()
                val published = awaitPublished(coordinator)
                val batch = coordinator.drain(SeatId(1)).single()
                val message = batch.last()
                val modal = message.castingTimeOptionsReq.getCastingTimeOptionReq(0).modalReq
                assertSoftly {
                    modal.modalOptionsCount shouldBe 2
                    modal.minSel shouldBe 1
                    modal.maxSel shouldBe 1
                    message.allowCancel shouldBe wotc.mtgo.gre.external.messaging.Messages.AllowCancel.No_a526
                    message.allowUndo shouldBe false
                    message.prompt.parametersList
                        .single()
                        .parameterName shouldBe "choiceKind"
                    message.prompt.parametersList
                        .single()
                        .stringValue shouldBe "vote"
                    coordinator.acceptSettled(leyline.testkit.cancelActionReq(), published.gameStateId) shouldBe false
                    coordinator.acceptSettled(leyline.testkit.castingTimeOptionsResp(emptyList()), published.gameStateId) shouldBe false
                    coordinator.acceptSettled(leyline.testkit.castingTimeOptionsResp(listOf(Int.MAX_VALUE)), published.gameStateId) shouldBe
                        false
                }
                val accepted =
                    coordinator
                        .admitSettled(
                            leyline.testkit.castingTimeOptionsResp(listOf(modal.getModalOptions(selectedIndex).grpId)),
                            published.gameStateId,
                        ).shouldBeInstanceOf<SettledPromptAdmission.Accepted>()
                finished.await(3, TimeUnit.SECONDS) shouldBe true
                (selected.get() === choices[selectedIndex]) shouldBe true
                accepted.afterEngineResume?.invoke()
                board.bridge.resolvePendingTriggerAbilityIdentity(1, sa.rootAbility.id) { 123 } shouldBe 123
            }
        }

        test("optional human vote can abstain without selecting a mode") {
            val board = startPuzzleAtMain1FromResource("data/puzzles/selvala-vote.pzl")
            val coordinator = board.bridge.cutCoordinator
            coordinator.drain(SeatId(1))
            val card = board.human.hand.card("Selvala's Stampede")
            val sa = card.firstSpellAbility.also { it.activatingPlayer = board.human }
            val finished = CountDownLatch(1)
            val selected = AtomicReference<Any>()
            Thread {
                try {
                    board.bridge.promptBridge(SeatId(1)).setDiagnosticContext(board.game, Thread.currentThread())
                    selected.set(
                        board.bridge.humanController!!.vote(
                            sa,
                            "Cast your vote",
                            sa.getAdditionalAbilityList("Choices"),
                            com.google.common.collect.ArrayListMultimap
                                .create(),
                            board.human,
                            true,
                        ),
                    )
                } finally {
                    finished.countDown()
                }
            }.start()
            val published = awaitPublished(coordinator)
            assertSoftly {
                coordinator
                    .drain(SeatId(1))
                    .single()
                    .last()
                    .castingTimeOptionsReq
                    .getCastingTimeOptionReq(0)
                    .modalReq.minSel shouldBe 0
                coordinator.acceptSettled(leyline.testkit.cancelActionReq(), published.gameStateId) shouldBe false
                coordinator.acceptSettled(leyline.testkit.castingTimeOptionsResp(emptyList()), published.gameStateId) shouldBe true
                finished.await(3, TimeUnit.SECONDS) shouldBe true
                selected.get().shouldBeNull()
            }
        }

        test("optional vote timeout abstains and retires the vote window") {
            val board = startPuzzleAtMain1FromResource("data/puzzles/selvala-vote.pzl")
            val coordinator = board.bridge.cutCoordinator
            coordinator.drain(SeatId(1))
            val card = board.human.hand.card("Selvala's Stampede")
            val sa = card.firstSpellAbility.also { it.activatingPlayer = board.human }
            val options = sa.getAdditionalAbilityList("Choices")
            val vote = request(options, min = 0).copy(route = PromptRouteResolver.resolve(PromptSemantic.VoteChoice))
            val result = AtomicReference<ModalChoiceInteractionResult>()
            val finished = CountDownLatch(1)
            Thread {
                try {
                    result.set(coordinator.modalChoices.awaitSelection(vote, options, card, sa, 25))
                } finally {
                    finished.countDown()
                }
            }.start()
            awaitPublished(coordinator)
            finished.await(3, TimeUnit.SECONDS) shouldBe true
            assertSoftly {
                result.get().timedOut shouldBe true
                result.get().handles shouldBe emptyList()
                result.get().cancelled shouldBe false
                result.get().optionIndices shouldBe emptyList()
                coordinator.modalChoices.current().shouldBeNull()
                board.bridge.resolvePendingTriggerAbilityIdentity(1, sa.rootAbility.id) { 123 } shouldBe 123
            }
        }

        test("publishes one atomic CTO cut and retains exact Forge handle identity") {
            val board = startPuzzleAtMain1FromResource("data/puzzles/modal-etb.pzl")
            val coordinator = board.bridge.cutCoordinator
            coordinator.drain(SeatId(1))
            val card = source(board)
            val sa = ability(card)
            val options = possible(sa)
            sa.activatingPlayer = board.human
            val projectionBefore = board.bridge.projectionStateSnapshot()
            val result = AtomicReference<ModalChoiceInteractionResult>()
            val finished = CountDownLatch(1)
            Thread {
                result.set(coordinator.modalChoices.awaitSelection(request(options), options, card, sa, 3_000))
                finished.countDown()
            }.start()

            val published = awaitPublished(coordinator)
            board.bridge.hasPendingNonActionInteraction() shouldBe true
            val batch = coordinator.drain(SeatId(1)).single()
            val cto = batch.single { it.type == GREMessageType.CastingTimeOptionsReq_695e }.castingTimeOptionsReq
            val optionGrpIds =
                cto
                    .getCastingTimeOptionReq(0)
                    .modalReq.modalOptionsList
                    .map { it.grpId }
            val accepted =
                coordinator
                    .admitSettled(leyline.testkit.castingTimeOptionsResp(listOf(optionGrpIds[1])), published.gameStateId)
                    .shouldBeInstanceOf<SettledPromptAdmission.Accepted>()
            assertSoftly {
                batch.map { it.type } shouldContainExactly
                    listOf(GREMessageType.GameStateMessage_695e, GREMessageType.CastingTimeOptionsReq_695e)
                cto.getCastingTimeOptionReq(0).modalReq.modalOptionsCount shouldBe options.size
                val committedBaseline =
                    board
                        .bridge
                        .projectionStateSnapshot()
                        .viewerCursors[SeatId(1)]
                        ?.previousSnapshot
                        ?: projectionBefore.viewerCursors[SeatId(1)]?.previousSnapshot
                committedBaseline?.stack?.entries?.none { it.forgeAbilityId == sa.id } ?: true shouldBe true
                finished.await(3, TimeUnit.SECONDS) shouldBe true
                board.bridge.hasPendingNonActionInteraction() shouldBe false
                result.get().handles.single() shouldBe options[1]
                (result.get().handles.single() === options[1]) shouldBe true
                coordinator.acceptSettled(
                    leyline.testkit.castingTimeOptionsResp(listOf(999999)),
                    published.gameStateId,
                ) shouldBe false
            }
            assertSoftly {
                accepted.afterEngineResume.shouldBeNull()
                board.bridge.resolvePendingTriggerAbilityIdentity(1, sa.rootAbility.id) { optionGrpIds[0] } shouldBe optionGrpIds[1]
            }
        }

        test("rejects wrong game-state, duplicate, and late responses; timeout chooses default") {
            val board = startPuzzleAtMain1FromResource("data/puzzles/modal-etb.pzl")
            val coordinator = board.bridge.cutCoordinator
            coordinator.drain(SeatId(1))
            val card = source(board)
            val sa = ability(card)
            val options = possible(sa)
            sa.activatingPlayer = board.human
            val result = AtomicReference<ModalChoiceInteractionResult>()
            val finished = CountDownLatch(1)
            Thread {
                try {
                    result.set(coordinator.modalChoices.awaitSelection(request(options, max = 2), options, card, sa, 25))
                } finally {
                    finished.countDown()
                }
            }.start()
            val published = awaitPublished(coordinator)
            val grpIds =
                coordinator
                    .drain(SeatId(1))
                    .single()
                    .last()
                    .castingTimeOptionsReq
                    .getCastingTimeOptionReq(0)
                    .modalReq
                    .modalOptionsList
                    .map { it.grpId }
            assertSoftly {
                coordinator.acceptSettled(leyline.testkit.castingTimeOptionsResp(listOf(grpIds[0])), published.gameStateId + 1) shouldBe
                    false
                coordinator.acceptSettled(leyline.testkit.castingTimeOptionsResp(listOf(Int.MAX_VALUE)), published.gameStateId) shouldBe
                    false
                coordinator.acceptSettled(leyline.testkit.castingTimeOptionsResp(emptyList()), published.gameStateId) shouldBe false
                coordinator.acceptSettled(
                    leyline.testkit.castingTimeOptionsResp(listOf(grpIds[0], grpIds[0])),
                    published.gameStateId,
                ) shouldBe
                    false
                finished.await(3, TimeUnit.SECONDS) shouldBe true
                result.get().timedOut shouldBe true
                // The trigger's mode choice can't end empty: the timeout picks a mode.
                result.get().optionIndices.shouldNotBeEmpty()
                result.get().cancelled shouldBe false
                coordinator.modalChoices
                    .current()
                    .shouldBeNull()
                coordinator.acceptSettled(leyline.testkit.castingTimeOptionsResp(listOf(grpIds[0])), published.gameStateId) shouldBe false
            }
        }

        test("CastingTimeOptions requires the Modal discriminator and choose-modal payload") {
            val board = startPuzzleAtMain1FromResource("data/puzzles/modal-etb.pzl")
            val coordinator = board.bridge.cutCoordinator
            coordinator.drain(SeatId(1))
            val card = source(board)
            val sa = ability(card)
            val options = possible(sa)
            sa.activatingPlayer = board.human
            val result = AtomicReference<ModalChoiceInteractionResult>()
            val finished = CountDownLatch(1)
            Thread {
                try {
                    result.set(coordinator.modalChoices.awaitSelection(request(options, min = 0), options, card, sa, 3_000))
                } finally {
                    finished.countDown()
                }
            }.start()
            val published = awaitPublished(coordinator)
            coordinator.drain(SeatId(1))
            val projection = board.bridge.projectionStateSnapshot()
            val acceptedBefore = board.bridge.responseAcceptance.responsesAccepted()
            val missingPayload =
                ClientToGREMessage
                    .newBuilder()
                    .setType(ClientMessageType.CastingTimeOptionsResp_097b)
                    .setCastingTimeOptionsResp(
                        CastingTimeOptionsResp.newBuilder().setCastingTimeOptionResp(
                            CastingTimeOptionResp
                                .newBuilder()
                                .setCastingTimeOptionType(CastingTimeOptionType.Modal_a7b4),
                        ),
                    ).build()

            assertSoftly {
                coordinator.admitSettled(leyline.testkit.optionalCostResp(0), published.gameStateId) shouldBe
                    SettledPromptAdmission.Rejected(FailureReason.ReqRespMismatch)
                coordinator.admitSettled(missingPayload, published.gameStateId) shouldBe
                    SettledPromptAdmission.Rejected(FailureReason.InvalidOptionSelection)
                coordinator.modalChoices.current() shouldBe published
                board.bridge.projectionStateSnapshot() shouldBe projection
                board.bridge.responseAcceptance.responsesAccepted() shouldBe acceptedBefore
                finished.count shouldBe 1L
                val accepted =
                    coordinator
                        .admitSettled(leyline.testkit.castingTimeOptionsResp(emptyList()), published.gameStateId)
                        .shouldBeInstanceOf<SettledPromptAdmission.Accepted>()
                finished.await(3, TimeUnit.SECONDS) shouldBe true
                result.get().handles shouldBe emptyList()
                accepted.afterEngineResume.shouldNotBeNull().invoke()
            }
        }

        test("detaches a completed modal before the next window, and a chosen mode retires nothing") {
            val board = startPuzzleAtMain1FromResource("data/puzzles/modal-etb.pzl")
            val coordinator = board.bridge.cutCoordinator
            coordinator.drain(SeatId(1))
            val card = source(board)
            val sa = ability(card)
            val options = possible(sa)
            sa.activatingPlayer = board.human

            fun open(
                result: AtomicReference<ModalChoiceInteractionResult>,
                finished: CountDownLatch,
                drainBatch: Boolean = true,
                fallbackGrpIds: List<Int> = emptyList(),
            ): Pair<PublishedModalChoiceInteraction, List<Int>> {
                Thread {
                    try {
                        result.set(coordinator.modalChoices.awaitSelection(request(options), options, card, sa, 3_000))
                    } finally {
                        finished.countDown()
                    }
                }.start()
                val published = awaitPublished(coordinator)
                val optionGrpIds =
                    if (drainBatch) {
                        val batch = coordinator.drain(SeatId(1)).single()
                        batch
                            .single { it.type == GREMessageType.CastingTimeOptionsReq_695e }
                            .castingTimeOptionsReq
                            .getCastingTimeOptionReq(0)
                            .modalReq
                            .modalOptionsList
                            .map { it.grpId }
                    } else {
                        fallbackGrpIds
                    }
                return published to optionGrpIds
            }

            val firstResult = AtomicReference<ModalChoiceInteractionResult>()
            val firstFinished = CountDownLatch(1)
            val (first, firstGrpIds) = open(firstResult, firstFinished)
            val firstAdmission =
                coordinator
                    .admitSettled(leyline.testkit.castingTimeOptionsResp(listOf(firstGrpIds[0])), first.gameStateId)
                    .shouldBeInstanceOf<SettledPromptAdmission.Accepted>()
            firstFinished.await(3, TimeUnit.SECONDS) shouldBe true

            val secondResult = AtomicReference<ModalChoiceInteractionResult>()
            val secondFinished = CountDownLatch(1)
            val (second, secondGrpIds) = open(secondResult, secondFinished, drainBatch = false, fallbackGrpIds = firstGrpIds)
            assertSoftly {
                firstAdmission.afterEngineResume.shouldBeNull()
                coordinator.modalChoices
                    .current()
                    ?.interactionId shouldBe second.interactionId
                val secondAdmission =
                    coordinator
                        .admitSettled(leyline.testkit.castingTimeOptionsResp(listOf(secondGrpIds[0])), second.gameStateId)
                        .shouldBeInstanceOf<SettledPromptAdmission.Accepted>()
                secondAdmission.afterEngineResume.shouldBeNull()
                secondFinished.await(3, TimeUnit.SECONDS) shouldBe true
                (secondResult.get().handles.single() === options[0]) shouldBe true

                // Only the second window's prompt is queued: a trigger with a chosen mode keeps the
                // instance its prompt staged, so no state retires it.
                coordinator.drain(SeatId(1)).size shouldBe 1
            }
        }

        test("only the caster can cancel a nontrigger modal choice") {
            val board = startPuzzleAtMain1FromResource("data/puzzles/eldrazi-confluence-repeat.pzl")
            val card = board.human.hand.card("Eldrazi Confluence")
            val sa = card.firstSpellAbility
            val options = possible(sa)
            val capture = ModalChoiceWindowCapture(board.bridge.cutCoordinator)
            sa.activatingPlayer = board.human
            capture.capture(request(options, min = 3, max = 3).copy(allowRepeat = true), options, card, sa).value.allowCancel shouldBe true
            sa.activatingPlayer = board.ai
            capture.capture(request(options, min = 3, max = 3).copy(allowRepeat = true), options, card, sa).value.allowCancel shouldBe false
        }

        test("a trigger's mode request refuses a cancel and keeps waiting for a mode") {
            val board = startPuzzleAtMain1FromResource("data/puzzles/modal-etb.pzl")
            val coordinator = board.bridge.cutCoordinator
            coordinator.drain(SeatId(1))
            val card = source(board)
            val sa = ability(card)
            val options = possible(sa)
            sa.activatingPlayer = board.human
            val result = AtomicReference<ModalChoiceInteractionResult>()
            val finished = CountDownLatch(1)
            Thread {
                try {
                    result.set(coordinator.modalChoices.awaitSelection(request(options), options, card, sa, null))
                } finally {
                    finished.countDown()
                }
            }.start()
            val published = awaitPublished(coordinator)
            val prompt = coordinator.drain(SeatId(1)).flatten().last { it.hasCastingTimeOptionsReq() }

            assertSoftly {
                sa.isTrigger shouldBe true
                // protocol: CastingTimeOptionsReq.trigger-no-cancel
                prompt.allowCancel shouldBe AllowCancel.None_a526
                // protocol: CastingTimeOptionsReq.trigger-cancel-refused
                coordinator
                    .admitSettled(leyline.testkit.cancelActionReq(), published.gameStateId)
                    .shouldBeInstanceOf<SettledPromptAdmission.Rejected>()
                coordinator.modalChoices.current() shouldBe published
                finished.count shouldBe 1L
            }
            val grpId =
                prompt.castingTimeOptionsReq.castingTimeOptionReqList
                    .single()
                    .modalReq.modalOptionsList
                    .first()
                    .grpId
            coordinator
                .admitSettled(leyline.testkit.castingTimeOptionsResp(listOf(grpId)), published.gameStateId)
                .shouldBeInstanceOf<SettledPromptAdmission.Accepted>()
            assertSoftly {
                finished.await(3, TimeUnit.SECONDS) shouldBe true
                result.get().cancelled shouldBe false
                result.get().optionIndices shouldBe listOf(0)
            }
        }
    })
