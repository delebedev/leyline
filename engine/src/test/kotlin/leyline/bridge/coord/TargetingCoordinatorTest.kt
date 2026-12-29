package leyline.bridge.coord

import forge.game.GameEntity
import forge.game.ability.ApiType
import forge.game.card.Card
import forge.game.card.CardCollection
import forge.game.spellability.AbilitySub
import forge.game.spellability.SpellAbility
import forge.game.zone.ZoneType
import forge.util.collect.FCollection
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import leyline.bridge.NonInteractiveScope
import leyline.bridge.handoff.AutomaticAnswerRule
import leyline.bridge.handoff.CardSelectInteractionResult
import leyline.bridge.handoff.CardSelectInteractionRuntime
import leyline.bridge.handoff.CardSelectInteractionTimeoutException
import leyline.bridge.handoff.CardSelectKind
import leyline.bridge.handoff.CompatibilityCostSelectionResult
import leyline.bridge.handoff.CompatibilityCostSelectionRuntime
import leyline.bridge.handoff.InteractivePromptBridge
import leyline.bridge.handoff.OrderInteractionResult
import leyline.bridge.handoff.OrderInteractionRuntime
import leyline.bridge.handoff.OrderMoveIntent
import leyline.bridge.handoff.PromptCallStatus
import leyline.bridge.handoff.PromptOptionGap
import leyline.bridge.handoff.PromptRequest
import leyline.bridge.handoff.PromptSemantic
import leyline.bridge.handoff.ResolvedPromptRoute
import leyline.bridge.handoff.optionGaps
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.PrioritySignal
import leyline.bridge.types.SeatId
import leyline.bridge.types.Seating
import leyline.game.mapping.ZoneIds
import leyline.testkit.BoardTest

class TargetingCoordinatorTest :
    BoardTest({

        test("controlled and nested card targets retain their original hand zones") {
            val board =
                startWithBoard { _, human, ai ->
                    addCard("Forest", human, ZoneType.Hand)
                    addCard("Mountain", ai, ZoneType.Hand)
                }
            val human = board.human
            val ai = board.ai
            val coordinator = TargetingCoordinator(testPromptBridge(), testSeating)
            val humanCard = human.hand.card("Forest")
            val aiCard = ai.hand.card("Mountain")
            ai.addController(10, human)
            ai.lobbyPlayer shouldBe human.originalLobbyPlayer
            coordinator.cardTargetCandidate(0, aiCard)?.zoneId shouldBe ZoneIds.P2_HAND
            human.addController(11, ai)
            coordinator.cardTargetCandidate(1, humanCard)?.zoneId shouldBe ZoneIds.P1_HAND
            human.removeController(11)
            ai.removeController(10)
            coordinator.cardTargetCandidate(0, aiCard)?.zoneId shouldBe ZoneIds.P2_HAND
        }

        test("controlled hand reveals retain owner identity through player and view callbacks") {
            val board = startWithBoard { _, _, ai -> addCard("Mountain", ai, ZoneType.Hand) }
            val bridge = testPromptBridge()
            val human = board.human
            val ai = board.ai
            val coordinator = TargetingCoordinator(bridge, testSeating)
            val card = ai.hand.card("Mountain")
            ai.addController(10, human)
            coordinator.captureReveal(CardCollection(listOf(card)), ZoneType.Hand, ai)
            bridge.drainReveals().single().ownerSeatId shouldBe SeatId(2)
            bridge.journal.activeReveal()?.ownerSeatId shouldBe SeatId(2)
            coordinator.captureReveal(listOf(card.view), ZoneType.Hand, ai.view, board.game.players)
            bridge.drainReveals().single().ownerSeatId shouldBe SeatId(2)
            bridge.journal.activeReveal()?.ownerSeatId shouldBe SeatId(2)
        }

        test("library order uses revealed library position when present") {
            val bridge = testPromptBridge()
            val coordinator = TargetingCoordinator(bridge, testSeating)

            coordinator.orderMoveToZoneList(
                orderCards(),
                ZoneType.Library,
                abilitySub(
                    ApiType.DigUntil,
                    mapOf("RevealedLibraryPosition" to "-1"),
                ),
            )

            bridge.history.shouldHaveSize(1)
            bridge.history.single().semantic shouldBe PromptSemantic.OrderForBottom
        }

        test("dig library order defaults to bottom unless an explicit position overrides it") {
            assertSoftly {
                promptSemantic(abilitySub(ApiType.Dig)) shouldBe PromptSemantic.OrderForBottom
                promptSemantic(abilitySub(ApiType.Dig, mapOf("LibraryPosition2" to "0"))) shouldBe
                    PromptSemantic.OrderForTop
            }
        }

        test("non-library order returns the original handles without allocating a prompt") {
            val cards = orderCards()
            val bridge = testPromptBridge()
            val coordinator = TargetingCoordinator(bridge, testSeating)

            val ordered = coordinator.orderMoveToZoneList(cards, ZoneType.Exile, null)

            ordered.toList() shouldContainExactly cards.toList()
            bridge.history.shouldBeEmpty()
        }

        test("complete chooser-visible card Resolution binds ResolutionMapped with exact values") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Mountain", human, ZoneType.Hand)
                    addCard("Forest", human, ZoneType.Hand)
                }
            val cards = CardCollection(board.human.getZone(ZoneType.Hand).cards)
            var observedRequest: PromptRequest? = null
            val runtime =
                object : CardSelectInteractionRuntime {
                    override fun awaitSelection(
                        request: PromptRequest,
                        candidateHandles: List<Card>,
                        timeoutMs: Long?,
                    ): CardSelectInteractionResult {
                        observedRequest = request
                        return CardSelectInteractionResult(listOf(1), listOf(candidateHandles[1]))
                    }
                }
            val bridge = testPromptBridge(cardSelectRuntime = runtime)
            val coordinator = TargetingCoordinator(bridge, testSeating)

            val chosen =
                coordinator.chooseSingleEntity(
                    cards,
                    abilitySub(ApiType.ChooseCard),
                    "Choose a card",
                    isOptional = true,
                    hasDelayedReveal = false,
                )
            val request = checkNotNull(observedRequest)

            assertSoftly {
                chosen shouldBeSameInstanceAs cards[1]
                (request.route as ResolvedPromptRoute.CardSelect).descriptor.kind shouldBe
                    CardSelectKind.ResolutionMapped
                request.sourceEntityId shouldBe null
                request.candidateRefs shouldContainExactly request.unfilteredRefs
            }
        }

        test("multi-card effect Resolution preserves the complete mapped candidate domain") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Mountain", human, ZoneType.Hand)
                    addCard("Forest", human, ZoneType.Hand)
                }
            val cards = CardCollection(board.human.getZone(ZoneType.Hand).cards)
            var observedRequest: PromptRequest? = null
            val bridge =
                testPromptBridge(
                    cardSelectRuntime =
                        object : CardSelectInteractionRuntime {
                            override fun awaitSelection(
                                request: PromptRequest,
                                candidateHandles: List<Card>,
                                timeoutMs: Long?,
                            ): CardSelectInteractionResult {
                                observedRequest = request
                                return CardSelectInteractionResult(listOf(1), listOf(candidateHandles[1]))
                            }
                        },
                )
            val coordinator = TargetingCoordinator(bridge, testSeating)

            val chosen =
                coordinator.chooseCardsForEffect(
                    cards,
                    abilitySub(ApiType.ChangeZone),
                    "Choose a card",
                    min = 1,
                    max = 1,
                    isOptional = false,
                )
            val request = checkNotNull(observedRequest)

            assertSoftly {
                chosen.single() shouldBeSameInstanceAs cards[1]
                (request.route as ResolvedPromptRoute.CardSelect).descriptor.kind shouldBe
                    CardSelectKind.ResolutionMapped
                request.candidateRefs shouldContainExactly request.unfilteredRefs
                request.candidateRefs shouldHaveSize cards.size
            }
        }

        test("ordinary effect and reveal choices return the exact non-first card") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Mountain", human, ZoneType.Hand)
                    addCard("Forest", human, ZoneType.Hand)
                }
            val cards = CardCollection(board.human.getZone(ZoneType.Hand).cards)
            for (reveal in listOf(false, true)) {
                val bridge = testPromptBridge(cardSelectRuntime = selectingCard(1))
                val coordinator = TargetingCoordinator(bridge, testSeating)
                val chosen =
                    if (reveal) {
                        coordinator.chooseCardsToRevealFromHand(1, 1, cards)
                    } else {
                        coordinator.chooseCardsForEffect(cards, abilitySub(ApiType.ChooseCard), "Keep one", 1, 1, false)
                    }
                assertSoftly {
                    chosen.single() shouldBeSameInstanceAs cards[1]
                    val request = bridge.history.single()
                    (request.route as ResolvedPromptRoute.CardSelect).descriptor.kind shouldBe CardSelectKind.ResolutionMapped
                    request.result shouldBe listOf(1)
                }
            }
        }

        test("optional singleton effect and reveal choices allow decline or the exact card") {
            val board = startWithBoard { _, human, _ -> addCard("Forest", human, ZoneType.Hand) }
            val cards = CardCollection(board.human.getZone(ZoneType.Hand).cards)
            for (reveal in listOf(false, true)) {
                for (accept in listOf(false, true)) {
                    val bridge = testPromptBridge(cardSelectRuntime = selectingCards(*if (accept) intArrayOf(0) else intArrayOf()))
                    val coordinator = TargetingCoordinator(bridge, testSeating)
                    val chosen =
                        if (reveal) {
                            coordinator.chooseCardsToRevealFromHand(0, 1, cards)
                        } else {
                            coordinator.chooseCardsForEffect(cards, null, null, 0, 1, true)
                        }
                    assertSoftly {
                        if (accept) chosen.single() shouldBeSameInstanceAs cards[0] else chosen.shouldBeEmpty()
                        val request = bridge.history.single()
                        (request.route as ResolvedPromptRoute.CardSelect).descriptor.kind shouldBe CardSelectKind.ResolutionMapped
                        request.min shouldBe 0
                        request.max shouldBe 1
                    }
                }
            }
        }

        test("effect and reveal empty and mandatory singleton choices return without a prompt") {
            val board = startWithBoard { _, human, _ -> addCard("Forest", human, ZoneType.Hand) }
            val cards = CardCollection(board.human.getZone(ZoneType.Hand).cards)
            val bridge = testPromptBridge(cardSelectRuntime = failingCardSelect())
            val coordinator = TargetingCoordinator(bridge, testSeating)
            assertSoftly {
                coordinator.chooseCardsForEffect(CardCollection(), null, null, 1, 1, false).shouldBeEmpty()
                coordinator.chooseCardsToRevealFromHand(1, 1, CardCollection()).shouldBeEmpty()
                coordinator.chooseCardsForEffect(cards, null, null, 1, 1, false).single() shouldBeSameInstanceAs cards[0]
                coordinator.chooseCardsToRevealFromHand(1, 1, cards).single() shouldBeSameInstanceAs cards[0]
                bridge.history.map { (it.route as? ResolvedPromptRoute.AutoResolve)?.rule } shouldBe
                    List(2) { AutomaticAnswerRule.SingleLegalOption }
            }
        }

        test("a pick over hand and library is a library choice only when the hand is the chooser's own") {
            val board =
                startWithBoard { _, human, ai ->
                    addCard("Forest", human, ZoneType.Library)
                    addCard("Mountain", human, ZoneType.Hand)
                    addCard("Mountain", ai, ZoneType.Hand)
                }
            val libraryCard =
                board.human
                    .getZone(ZoneType.Library)
                    .cards
                    .first()
            for ((hand, kind) in listOf(board.human to CardSelectKind.LibraryChoice, board.ai to null)) {
                val bridge = testPromptBridge(cardSelectRuntime = selectingCard(1))
                val cards = CardCollection(listOf(libraryCard, hand.getZone(ZoneType.Hand).cards.first()))
                TargetingCoordinator(bridge, testSeating)
                    .chooseCardsForEffect(cards, abilitySub(ApiType.ChooseCard), "Choose a card", 1, 1, false)
                (bridge.history.single().route as? ResolvedPromptRoute.CardSelect)?.descriptor?.kind shouldBe kind
            }
        }

        test("ordinary effects retain their fallback for opponent hand and hidden library cards") {
            val board =
                startWithBoard { _, human, ai ->
                    addCard("Forest", human, ZoneType.Library)
                    addCard("Mountain", human, ZoneType.Library)
                    addCard("Forest", ai, ZoneType.Hand)
                    addCard("Mountain", ai, ZoneType.Hand)
                }
            for (cards in listOf(
                CardCollection(board.human.getZone(ZoneType.Library).cards),
                CardCollection(board.ai.getZone(ZoneType.Hand).cards),
            )) {
                val bridge = testPromptBridge(cardSelectRuntime = failingCardSelect())
                val coordinator = TargetingCoordinator(bridge, testSeating)
                val chosen = coordinator.chooseCardsForEffect(cards, null, null, 1, 1, false)
                assertSoftly {
                    chosen.single() shouldBeSameInstanceAs cards[0]
                    bridge.history.none { it.route is ResolvedPromptRoute.CardSelect } shouldBe true
                    bridge.optionGaps.map { it.gap to it.optionIndices } shouldBe listOf(PromptOptionGap.HiddenCandidates to listOf(0, 1))
                }
            }
        }

        test("an unpublished card-select prompt that the family cannot fit keeps its fallback and records no gap") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Forest", human, ZoneType.Battlefield)
                    addCard("Mountain", human, ZoneType.Battlefield)
                    addCard("Island", human, ZoneType.Battlefield)
                }
            val cards = CardCollection(board.human.getZone(ZoneType.Battlefield).cards)
            val bridge = testPromptBridge(cardSelectRuntime = failingCardSelect(), compatibility = selectingEntities(2, 0))
            val coordinator = TargetingCoordinator(bridge, testSeating)

            val selected =
                NonInteractiveScope.quiet {
                    coordinator.chooseEntities(
                        cards,
                        2,
                        2,
                        "Choose two cards to put back",
                        abilitySub(
                            ApiType.ChangeZone,
                            mapOf("Origin" to "Hand", "Destination" to "Library", "Reorder" to "True"),
                        ),
                    )
                }

            assertSoftly {
                selected shouldHaveSize 2
                bridge.optionGaps shouldBe emptyList()
                bridge.history.none { it.route is ResolvedPromptRoute.CompatibilityCostSelection } shouldBe true
            }
        }

        test("a card-select family that cannot fit Forge's options asks a plain choice over every option") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Forest", human, ZoneType.Battlefield)
                    addCard("Mountain", human, ZoneType.Battlefield)
                    addCard("Island", human, ZoneType.Battlefield)
                }
            val cards = CardCollection(board.human.getZone(ZoneType.Battlefield).cards)
            val bridge = testPromptBridge(cardSelectRuntime = failingCardSelect(), compatibility = selectingEntities(2, 0))
            val coordinator = TargetingCoordinator(bridge, testSeating)

            val selected =
                coordinator.chooseEntities(
                    cards,
                    2,
                    2,
                    "Choose two cards to put back",
                    abilitySub(
                        ApiType.ChangeZone,
                        mapOf("Origin" to "Hand", "Destination" to "Library", "Reorder" to "True"),
                    ),
                )

            assertSoftly {
                selected shouldHaveSize 2
                selected[0] shouldBeSameInstanceAs cards[2]
                selected[1] shouldBeSameInstanceAs cards[0]
                bridge.history.single().route shouldBe ResolvedPromptRoute.CompatibilityCostSelection(PromptSemantic.SelectNLibraryPutback)
                bridge.history.single().candidateCount shouldBe 3
                val gap = bridge.optionGaps.single()
                gap.gap shouldBe PromptOptionGap.FamilyMisfit
                gap.optionIndices shouldBe listOf(0, 1, 2)
                gap.detail shouldBe "Library putback candidates must be in hand"
            }
        }

        test("a mandatory unclassified choice keeps its count when the compatibility prompt falls back") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Forest", human, ZoneType.Battlefield)
                    addCard("Mountain", human, ZoneType.Battlefield)
                }
            val options = FCollection<GameEntity>(board.human.getZone(ZoneType.Battlefield).cards + board.ai)
            val bridge = testPromptBridge()
            val coordinator = TargetingCoordinator(bridge, testSeating)

            val chosen = coordinator.chooseEntities(options, 2, 2, "Choose two", null)

            assertSoftly {
                chosen shouldHaveSize 2
                chosen.distinct() shouldHaveSize 2
                bridge.history.map { it.route::class } shouldBe listOf(ResolvedPromptRoute.CompatibilityCostSelection::class)
            }
        }

        test("opponent-private card Resolution refuses projection and resolves optional empty") {
            val board =
                startWithBoard { _, _, ai ->
                    addCard("Mountain", ai, ZoneType.Hand)
                    addCard("Forest", ai, ZoneType.Hand)
                }
            val cards = CardCollection(board.ai.getZone(ZoneType.Hand).cards)
            val bridge = testPromptBridge()
            val coordinator = TargetingCoordinator(bridge, testSeating)

            val chosen =
                coordinator.chooseSingleEntity(
                    cards,
                    abilitySub(ApiType.ChooseCard),
                    "Choose a card",
                    isOptional = true,
                    hasDelayedReveal = false,
                )

            chosen shouldBe null
            bridge.history.map { it.outcome to it.result } shouldBe listOf(PromptCallStatus.DEFAULTED_POLICY to emptyList())
        }

        test("empty target candidates complete only a zero-target ability") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Kaya, Orzhov Usurper", human, ZoneType.Hand)
                }
            val kaya =
                board.human
                    .getZone(ZoneType.Hand)
                    .cards
                    .single()
            val abilities = kaya.spellAbilities.filter { it.isActivatedAbility }
            val optional = abilities.single { it.minTargets == 0 && it.usesTargeting() }
            val required = abilities.first { it.minTargets > 0 && it.usesTargeting() }
            optional.activatingPlayer = board.human
            required.activatingPlayer = board.human
            val coordinator = TargetingCoordinator(testPromptBridge(), testSeating)

            val optionalResult = coordinator.selectTargets(emptyList(), optional, mandatory = false, numTargets = null)
            val requiredResult = coordinator.selectTargets(emptyList(), required, mandatory = true, numTargets = null)

            assertSoftly {
                optionalResult.isChosen shouldBe true
                optionalResult.isDone shouldBe true
                requiredResult.isChosen shouldBe false
                requiredResult.isDone shouldBe true
            }
        }

        test("legend rule returns the exact selected handle and records every unchosen victim") {
            val cards = legendCards()
            val bridge = testPromptBridge(cardSelectRuntime = selectingCard(1))
            val coordinator = TargetingCoordinator(bridge, testSeating)

            val chosen =
                coordinator.chooseSingleEntity(
                    cards,
                    abilitySub(ApiType.InternalLegendaryRule),
                    "Choose a legendary permanent to keep",
                    isOptional = false,
                    hasDelayedReveal = false,
                )

            assertSoftly {
                chosen shouldBeSameInstanceAs cards[1]
                bridge.journal.consumeLegendVictim(ForgeCardId(cards[0].id)) shouldBe true
                bridge.journal.consumeLegendVictim(ForgeCardId(cards[1].id)) shouldBe false
                (bridge.history.single().route as ResolvedPromptRoute.CardSelect).descriptor.kind shouldBe
                    CardSelectKind.LegendRule
                bridge.history.single().result shouldBe listOf(1)
            }
        }

        test("legend rule timeout keeps the configured default and records the other victim") {
            val cards = legendCards()
            val signal = PrioritySignal()
            val bridge = testPromptBridge(cardSelectRuntime = timingOutCardSelect(), prioritySignal = signal)
            val coordinator = TargetingCoordinator(bridge, testSeating)

            val chosen =
                coordinator.chooseSingleEntity(
                    cards,
                    abilitySub(ApiType.InternalLegendaryRule),
                    "Choose a legendary permanent to keep",
                    isOptional = false,
                    hasDelayedReveal = false,
                )

            assertSoftly {
                chosen shouldBeSameInstanceAs cards[0]
                signal.awaitSignal(3_000) shouldBe true
                bridge.journal.consumeLegendVictim(ForgeCardId(cards[0].id)) shouldBe false
                bridge.journal.consumeLegendVictim(ForgeCardId(cards[1].id)) shouldBe true
                bridge.history.single().outcome shouldBe PromptCallStatus.TIMEOUT
                bridge.history.single().result shouldBe listOf(0)
            }
        }

        test("library putback returns the exact selected handles in client order") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Forest", human, ZoneType.Hand)
                    addCard("Mountain", human, ZoneType.Hand)
                    addCard("Island", human, ZoneType.Hand)
                }
            val cards = CardCollection(board.human.getZone(ZoneType.Hand).cards)
            val bridge = testPromptBridge(cardSelectRuntime = selectingCards(2, 0))
            val coordinator = TargetingCoordinator(bridge, testSeating)

            val selected =
                coordinator.chooseEntities(
                    cards,
                    2,
                    2,
                    "Choose two cards to put back",
                    abilitySub(
                        ApiType.ChangeZone,
                        mapOf("Origin" to "Hand", "Destination" to "Library", "Reorder" to "True"),
                    ),
                )

            assertSoftly {
                selected shouldHaveSize 2
                selected[0] shouldBeSameInstanceAs cards[2]
                selected[1] shouldBeSameInstanceAs cards[0]
                (bridge.history.single().route as ResolvedPromptRoute.CardSelect).descriptor.kind shouldBe
                    CardSelectKind.LibraryPutback
                bridge.history.single().result shouldBe listOf(2, 0)
            }
        }

        test("Learn timeout declines the optional choice without revealing a sideboard card") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Environmental Sciences", human, ZoneType.Sideboard)
                    addCard("Forest", human, ZoneType.Hand)
                }
            val sideboard =
                board.human
                    .getZone(ZoneType.Sideboard)
                    .cards
                    .single()
            val hand =
                board.human
                    .getZone(ZoneType.Hand)
                    .cards
                    .single()
            val cards = CardCollection(listOf(sideboard, hand))
            val bridge = testPromptBridge(cardSelectRuntime = timingOutCardSelect())
            val coordinator = TargetingCoordinator(bridge, testSeating)

            val chosen =
                coordinator.chooseSingleEntity(
                    cards,
                    abilitySub(ApiType.Learn),
                    "Learn a Lesson or discard a card",
                    isOptional = true,
                    hasDelayedReveal = false,
                )

            assertSoftly {
                chosen shouldBe null
                (bridge.history.single().route as ResolvedPromptRoute.CardSelect).descriptor.kind shouldBe CardSelectKind.Learn
                bridge.history.single().outcome shouldBe PromptCallStatus.TIMEOUT
                bridge.history
                    .single()
                    .result
                    .shouldBeEmpty()
                bridge.drainReveals().shouldBeEmpty()
            }
        }

        test("Learn failure records no sideboard reveal") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Environmental Sciences", human, ZoneType.Sideboard)
                    addCard("Forest", human, ZoneType.Hand)
                }
            val cards =
                CardCollection(
                    board.human
                        .getZone(ZoneType.Sideboard)
                        .cards
                        .toList() +
                        board.human
                            .getZone(ZoneType.Hand)
                            .cards
                            .toList(),
                )
            val bridge = testPromptBridge(cardSelectRuntime = failingCardSelect())
            val coordinator = TargetingCoordinator(bridge, testSeating)

            shouldThrow<IllegalStateException> {
                coordinator.chooseSingleEntity(
                    cards,
                    abilitySub(ApiType.Learn),
                    "Learn a Lesson or discard a card",
                    isOptional = true,
                    hasDelayedReveal = false,
                )
            }

            bridge.drainReveals().shouldBeEmpty()
        }
    })

private fun promptSemantic(sa: SpellAbility): PromptSemantic {
    val bridge = testPromptBridge()
    val coordinator = TargetingCoordinator(bridge, testSeating)

    coordinator.orderMoveToZoneList(orderCards(), ZoneType.Library, sa)

    bridge.history.shouldHaveSize(1)
    return bridge.history.single().semantic
}

private fun abilitySub(
    api: ApiType,
    params: Map<String, String> = emptyMap(),
): AbilitySub = AbilitySub(api, Card(7, null).also { it.name = "Host" }, null, params)

private val testSeating = Seating(humanSeat = SeatId(1), familiarSeat = SeatId(2))

private fun testPromptBridge(
    cardSelectRuntime: CardSelectInteractionRuntime? = null,
    prioritySignal: PrioritySignal? = null,
    compatibility: CompatibilityCostSelectionRuntime? = null,
): InteractivePromptBridge =
    InteractivePromptBridge(timeoutMs = 1, prioritySignal = prioritySignal, strict = false).also { bridge ->
        bridge.runtimeBindings =
            leyline.bridge.handoff.PromptRuntimeBindings(
                cardSelect = cardSelectRuntime,
                compatibilityCostSelection = compatibility,
                order =
                    object : OrderInteractionRuntime {
                        override fun awaitOrder(
                            request: PromptRequest,
                            candidateHandles: List<Card>,
                            move: OrderMoveIntent?,
                            timeoutMs: Long?,
                        ): OrderInteractionResult = OrderInteractionResult(candidateHandles.indices.toList(), candidateHandles)
                    },
            )
    }

private fun orderCards(): CardCollection =
    CardCollection(
        listOf(
            Card(1, null).also { it.name = "First" },
            Card(2, null).also { it.name = "Second" },
        ),
    )

private fun legendCards(): CardCollection =
    CardCollection(
        listOf(
            Card(10, null).also { it.name = "First legend" },
            Card(11, null).also { it.name = "Second legend" },
        ),
    )

private fun selectingCard(index: Int): CardSelectInteractionRuntime =
    object : CardSelectInteractionRuntime {
        override fun awaitSelection(
            request: PromptRequest,
            candidateHandles: List<Card>,
            timeoutMs: Long?,
        ): CardSelectInteractionResult = CardSelectInteractionResult(listOf(index), listOf(candidateHandles[index]))
    }

private fun selectingCards(vararg indices: Int): CardSelectInteractionRuntime =
    object : CardSelectInteractionRuntime {
        override fun awaitSelection(
            request: PromptRequest,
            candidateHandles: List<Card>,
            timeoutMs: Long?,
        ): CardSelectInteractionResult = CardSelectInteractionResult(indices.toList(), indices.map(candidateHandles::get))
    }

private fun timingOutCardSelect(): CardSelectInteractionRuntime =
    object : CardSelectInteractionRuntime {
        override fun awaitSelection(
            request: PromptRequest,
            candidateHandles: List<Card>,
            timeoutMs: Long?,
        ): CardSelectInteractionResult = throw CardSelectInteractionTimeoutException()
    }

private fun selectingEntities(vararg indices: Int): CompatibilityCostSelectionRuntime =
    object : CompatibilityCostSelectionRuntime {
        override fun awaitSelection(
            request: PromptRequest,
            candidateHandles: List<GameEntity>,
            ability: SpellAbility?,
            timeoutMs: Long?,
        ): CompatibilityCostSelectionResult = CompatibilityCostSelectionResult(indices.toList(), indices.map(candidateHandles::get))
    }

private fun failingCardSelect(): CardSelectInteractionRuntime =
    object : CardSelectInteractionRuntime {
        override fun awaitSelection(
            request: PromptRequest,
            candidateHandles: List<Card>,
            timeoutMs: Long?,
        ): CardSelectInteractionResult = error("card selection failed")
    }
