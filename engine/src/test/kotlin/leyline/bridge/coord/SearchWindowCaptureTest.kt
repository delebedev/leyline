package leyline.bridge.coord

import forge.game.player.DelayedReveal
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import leyline.bridge.handoff.PromptRequest
import leyline.bridge.handoff.PromptSemantic
import leyline.bridge.handoff.ResolvedPromptRoute
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.PromptCandidateKind
import leyline.bridge.types.PromptCandidateRefDto
import leyline.bridge.types.SeatId
import leyline.game.mapping.ZoneIds
import leyline.game.snapshot.GsmSnapshot
import leyline.game.state.ProjectionViewerRole
import leyline.testkit.Board
import leyline.testkit.BoardTest
import leyline.testkit.libraryDisclosureViolations
import leyline.tooling.headless.hiddenLibraryIdsFor
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.GameStateType
import wotc.mtgo.gre.external.messaging.Messages.Visibility
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SearchWindowCaptureTest :
    BoardTest({
        val puzzle =
            """
            [metadata]
            Name:search ownership
            Goal:Win
            Turns:5

            [state]
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humanbattlefield=Forest
            humanlibrary=Mountain;Forest
            ailibrary=Forest
            """.trimIndent()

        fun request(
            board: Board,
            min: Int = 1,
        ): PromptRequest {
            val cards = board.human.getZone(ZoneType.Library).cards
            return PromptRequest(
                promptType = "choose_cards",
                message = "Search",
                options = cards.map { it.name },
                min = min,
                max = 1,
                candidateRefs =
                    cards.mapIndexed { index, card ->
                        PromptCandidateRefDto(index, PromptCandidateKind.Card, card.id, "Library")
                    },
                route = ResolvedPromptRoute.Search(PromptSemantic.Search),
            )
        }

        fun awaitPublished(coordinator: MatchCutCoordinator): leyline.bridge.handoff.PublishedSearchInteraction {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            var published = coordinator.search.current()
            while (published == null && System.nanoTime() < deadline) {
                Thread.onSpinWait()
                published = coordinator.search.current()
            }
            return checkNotNull(published)
        }

        test("search capture uses the candidate library owner and keeps the full domain") {
            val board = startPuzzleAtMain1(puzzle.replace("ailibrary=Forest", "ailibrary=Centaur Courser;Forest;Forest"))
            val library = board.ai.getZone(ZoneType.Library).cards
            val creature = library.first { it.name == "Centaur Courser" }
            val search =
                request(board).copy(
                    options = listOf(creature.name),
                    candidateRefs = listOf(PromptCandidateRefDto(0, PromptCandidateKind.Card, creature.id, ZoneType.Library.name)),
                )
            val value = SearchWindowCapture(board.bridge.cutCoordinator).capture(search)
            assertSoftly {
                value.searchedSeatId shouldBe SeatId(2)
                value.libraryCardIds shouldContainExactly library.map { ForgeCardId(it.id) }
                value.candidateCardIdsByOption shouldBe mapOf(0 to ForgeCardId(creature.id))
            }
        }

        test("mixed search preserves the public graveyard and rejects another owner's cards") {
            val board =
                startPuzzleAtMain1(
                    puzzle.replace("ailibrary=Forest", "ailibrary=Forest\nhumangraveyard=Lightning Bolt;Island\naigraveyard=Mountain"),
                )
            val ours = request(board)
            val graveyard = board.human.graveyard.card("Lightning Bolt")
            val mixed =
                ours.copy(
                    options = ours.options + graveyard.name,
                    candidateRefs = ours.candidateRefs + PromptCandidateRefDto(2, PromptCandidateKind.Card, graveyard.id, "Graveyard"),
                )
            val value = SearchWindowCapture(board.bridge.cutCoordinator).capture(mixed)
            value.graveyardCardIds shouldContainExactly
                board.human
                    .getZone(ZoneType.Graveyard)
                    .cards
                    .map { ForgeCardId(it.id) }
            value.candidateCardIdsByOption.getValue(2) shouldBe ForgeCardId(graveyard.id)
            val theirs = board.ai.graveyard.card("Mountain")
            shouldThrow<IllegalStateException> {
                SearchWindowCapture(board.bridge.cutCoordinator).capture(
                    mixed.copy(
                        candidateRefs =
                            ours.candidateRefs + PromptCandidateRefDto(2, PromptCandidateKind.Card, theirs.id, "Graveyard"),
                    ),
                )
            }
        }

        test("empty search preserves an explicit library owner without inferring the chooser") {
            val board = startPuzzleAtMain1(puzzle)
            val empty = request(board, min = 0).copy(options = emptyList(), candidateRefs = emptyList(), searchedSeatId = SeatId(2))
            val value = SearchWindowCapture(board.bridge.cutCoordinator).capture(empty)
            assertSoftly {
                value.searchedSeatId shouldBe SeatId(2)
                value.libraryCardIds shouldContainExactly
                    board.ai
                        .getZone(ZoneType.Library)
                        .cards
                        .map { ForgeCardId(it.id) }
                value.candidateCardIdsByOption shouldBe emptyMap()
            }
            shouldThrow<IllegalStateException> {
                SearchWindowCapture(board.bridge.cutCoordinator).capture(empty.copy(searchedSeatId = null))
            }
        }

        test("capture rejects candidates from different libraries or outside the searched library") {
            val board = startPuzzleAtMain1(puzzle)
            val ours = request(board)
            val theirs =
                board.ai
                    .getZone(ZoneType.Library)
                    .cards
                    .single()
            val mixed =
                ours.copy(
                    candidateRefs =
                        ours.candidateRefs + PromptCandidateRefDto(2, PromptCandidateKind.Card, theirs.id, "Library"),
                )
            shouldThrow<IllegalStateException> { SearchWindowCapture(board.bridge.cutCoordinator).capture(mixed) }
            shouldThrow<IllegalArgumentException> {
                SearchWindowCapture(board.bridge.cutCoordinator).capture(ours.copy(searchedSeatId = SeatId(2)))
            }
            val land =
                board.human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .single()
            shouldThrow<IllegalArgumentException> {
                SearchWindowCapture(board.bridge.cutCoordinator).capture(
                    ours.copy(candidateRefs = listOf(PromptCandidateRefDto(0, PromptCandidateKind.Card, land.id, "Library"))),
                )
            }
        }

        listOf(false to false, true to false, false to true).forEach { (grouped, mixed) ->
            test("opponent search projects only to its chooser and retires visibility (grouped=$grouped, mixed=$mixed)") {
                val board =
                    startPuzzleAtMain1(
                        puzzle.replace("ailibrary=Forest", "ailibrary=Centaur Courser;Forest;Forest\naigraveyard=Lightning Bolt"),
                    )
                val coordinator = board.bridge.cutCoordinator
                coordinator.registerViewer(SeatId(2))
                coordinator.registerViewer(SeatId(3), ProjectionViewerRole.Observer)
                coordinator.drain(SeatId(1))
                val creature =
                    board.ai
                        .getZone(ZoneType.Library)
                        .cards
                        .first { it.name == "Centaur Courser" }
                val candidates = if (mixed) listOf(creature, board.ai.graveyard.card("Lightning Bolt")) else listOf(creature)
                val search =
                    request(board).copy(
                        options = candidates.map { it.name },
                        candidateRefs =
                            candidates.mapIndexed { index, card ->
                                PromptCandidateRefDto(index, PromptCandidateKind.Card, card.id, card.zone.zoneType.name)
                            },
                        searchedSeatId = SeatId(2),
                        searchGroupOptionIndices = if (grouped) listOf(listOf(0)) else emptyList(),
                    )
                val finished = CountDownLatch(1)
                Thread {
                    coordinator.search.awaitSearch(search, 3_000)
                    finished.countDown()
                }.start()
                val published = awaitPublished(coordinator)
                val messages = coordinator.drain(SeatId(1)).flatten()
                val req = messages.single { it.hasSearchReq() || it.hasSearchFromGroupsReq() }
                val zone = ZoneIds.libraryOf(SeatId(2))
                val objects =
                    messages
                        .filter { it.hasGameStateMessage() }
                        .flatMap { it.gameStateMessage.gameObjectsList }
                        .filter { it.zoneId == zone }
                objects.shouldHaveSize(3)
                objects.all { it.viewersList == listOf(1) } shouldBe true
                val selected =
                    if (grouped) {
                        req.searchFromGroupsReq.groupsList
                            .single()
                            .idsList
                            .single()
                    } else {
                        req.searchReq.itemsSoughtList.first()
                    }
                if (grouped) {
                    req.searchFromGroupsReq.zonesToSearchList shouldContainExactly listOf(zone)
                } else {
                    assertSoftly {
                        req.searchReq.zonesToSearchList shouldContainExactly
                            (if (mixed) listOf(zone, ZoneIds.P2_GRAVEYARD) else listOf(zone))
                        req.searchReq.itemsToSearchList.shouldHaveSize(if (mixed) 4 else 3)
                        req.searchReq.itemsSoughtList.shouldHaveSize(if (mixed) 2 else 1)
                    }
                }
                listOf(SeatId(2), SeatId(3)).forEach { viewer ->
                    coordinator
                        .drain(viewer)
                        .flatten()
                        .filter { it.hasGameStateMessage() }
                        .flatMap { it.gameStateMessage.gameObjectsList }
                        .filter { it.zoneId == zone }
                        .shouldBeEmpty()
                }
                val response =
                    if (grouped) {
                        leyline.testkit.groupedSearchResp(
                            5003,
                            listOf(selected),
                            1,
                        )
                    } else {
                        leyline.testkit.searchResp(listOf(selected))
                    }
                assertSoftly {
                    coordinator.acceptSettled(response, published.gameStateId) shouldBe true
                    finished.await(3, TimeUnit.SECONDS) shouldBe true
                    board
                        .stateOnlyDiff()
                        .gameObjectsList
                        .filter { it.zoneId == zone }
                        .shouldBeEmpty()
                }
            }
        }

        listOf(false, true).forEach { opponent ->
            test("controller library search keeps complete card families private (opponent=$opponent)") {
                val library = "Brazen Borrower;Riling Dawnbreaker;Baithook Angler"
                val setup = puzzle + "\nhumanhand=Bribery"
                val board =
                    startPuzzleAtMain1(
                        if (opponent) {
                            setup.replace("ailibrary=Forest", "ailibrary=$library")
                        } else {
                            setup.replace("humanlibrary=Mountain;Forest", "humanlibrary=$library")
                        },
                    )
                val coordinator = board.bridge.cutCoordinator
                coordinator.registerViewer(SeatId(2))
                coordinator.registerViewer(SeatId(3), ProjectionViewerRole.Observer)
                coordinator.drain(SeatId(1))
                val owner = if (opponent) board.ai else board.human
                val cards = owner.getZone(ZoneType.Library).cards
                val ability =
                    board.human.hand
                        .card("Bribery")
                        .spellAbilities
                        .single()
                val finished = CountDownLatch(1)
                Thread {
                    board.bridge.promptBridge(SeatId(1)).setDiagnosticContext(board.game, Thread.currentThread())
                    board.human.controller.chooseSingleEntityForEffect(
                        cards,
                        DelayedReveal(cards, ZoneType.Library, owner.view),
                        ability,
                        "Search",
                        true,
                        owner,
                        null,
                    )
                    finished.countDown()
                }.start()
                val published = awaitPublished(coordinator)
                val messages = coordinator.drain(SeatId(1)).flatten()
                val zone = ZoneIds.libraryOf(SeatId(if (opponent) 2 else 1))
                val objects =
                    messages
                        .filter { it.hasGameStateMessage() }
                        .flatMap { it.gameStateMessage.gameObjectsList }
                        .filter { it.zoneId == zone }
                assertSoftly {
                    objects.shouldHaveSize(6)
                    val parentIds =
                        objects
                            .filter {
                                it.type == GameObjectType.Card
                            }.map { it.instanceId }
                    objects.filter { it.type != GameObjectType.Card }.all {
                        it.parentId in
                            parentIds
                    } shouldBe
                        true
                    objects.all {
                        it.visibility == Visibility.Private &&
                            it.viewersList == listOf(1)
                    } shouldBe
                        true
                    objects.map { it.type }.toSet() shouldBe
                        setOf(
                            GameObjectType.Card,
                            GameObjectType.Adventure_a4aa,
                            GameObjectType.Omen_a4aa,
                            GameObjectType.DisturbBack,
                        )
                    listOf(SeatId(2), SeatId(3)).forEach { viewer ->
                        coordinator
                            .drain(viewer)
                            .flatten()
                            .filter { it.hasGameStateMessage() }
                            .flatMap { it.gameStateMessage.gameObjectsList }
                            .filter { it.zoneId == zone }
                            .shouldBeEmpty()
                    }
                }
                assertSoftly {
                    coordinator.acceptSettled(leyline.testkit.searchResp(emptyList()), published.gameStateId) shouldBe true
                    finished.await(3, TimeUnit.SECONDS) shouldBe true
                    val retired = board.stateOnlyDiff()
                    retired.gameObjectsList.filter { it.zoneId == zone }.shouldBeEmpty()
                    (
                        retired.type == GameStateType.Full ||
                            retired.diffDeletedInstanceIdsList.containsAll(
                                objects.map { it.instanceId },
                            )
                    ) shouldBe
                        true
                }
            }
        }

        test("explicit public library reveal remains visible") {
            val board = startPuzzleAtMain1(puzzle)
            val cards = board.ai.getZone(ZoneType.Library).cards
            board.human.controller.reveal(cards, ZoneType.Library, board.ai, null, false)
            board
                .stateOnlyDiff()
                .gameObjectsList
                .filter {
                    it.type == GameObjectType.RevealedCard
                }.shouldHaveSize(1)
        }

        test("multi-card delayed look selects only the looked-at opponent library subset") {
            val board =
                startPuzzleAtMain1(
                    (puzzle + "\nhumanhand=Strategic Planning").replace("ailibrary=Forest", "ailibrary=Forest;Mountain;Island"),
                )
            val coordinator = board.bridge.cutCoordinator
            coordinator.drain(SeatId(1))
            val lookedAt =
                forge.game.card.CardCollection(
                    board.ai
                        .getZone(ZoneType.Library)
                        .cards
                        .take(2),
                )
            lookedAt.size shouldBe 2
            val ability =
                board.human.hand
                    .card("Strategic Planning")
                    .spellAbilities
                    .single()
            val finished = CountDownLatch(1)
            Thread {
                board.bridge.promptBridge(SeatId(1)).setDiagnosticContext(board.game, Thread.currentThread())
                board.human.controller.chooseSingleEntityForEffect(
                    lookedAt,
                    DelayedReveal(lookedAt, ZoneType.Library, board.ai.view),
                    ability,
                    "Look",
                    false,
                    board.ai,
                    null,
                )
                finished.countDown()
            }.start()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (coordinator.search.current() == null && coordinator.cardSelect.current() == null && System.nanoTime() < deadline) {
                Thread.onSpinWait()
            }
            val messages = coordinator.drain(SeatId(1)).flatten()
            val prompt =
                checkNotNull(messages.singleOrNull { it.hasSelectNReq() || it.hasSearchReq() }) {
                    "No looked-at prompt: messages=${messages.map {
                        it.type
                    }}, search=${coordinator.search.current()}, cardSelect=${coordinator.cardSelect.current()}, finished=${finished.count}"
                }
            val ids = if (prompt.hasSelectNReq()) prompt.selectNReq.idsList else prompt.searchReq.itemsSoughtList
            val response =
                if (prompt.hasSelectNReq()) {
                    leyline.testkit.selectNResp(
                        listOf(ids.first()),
                    )
                } else {
                    leyline.testkit.searchResp(listOf(ids.first()))
                }
            assertSoftly {
                coordinator.acceptSettled(response, prompt.gameStateId) shouldBe true
                finished.await(3, TimeUnit.SECONDS) shouldBe true
                prompt.hasSelectNReq() shouldBe true
                ids.toSet() shouldBe lookedAt.map { board.instanceId(it.id) }.toSet()
                messages
                    .filter { it.hasGameStateMessage() }
                    .flatMap { it.gameStateMessage.gameObjectsList }
                    .filter { it.zoneId == ZoneIds.libraryOf(SeatId(2)) && it.type == GameObjectType.Card }
                    .map { it.instanceId }
                    .toSet() shouldBe ids.toSet()
            }
        }

        /**
         * Resolves [effect] through Forge's ChangeZoneEffect on a daemon engine thread, answers the
         * chooser's prompt with the first [pick] offered cards, and checks that only [offered] reach
         * either seat, with no RevealedCard published. Forge, not the test, decides whether the choice
         * carries a DelayedReveal, so a library reveal from Forge would fail the RevealedCard check.
         * Returns the picked instance IDs.
         */
        fun resolveLibraryChoiceShowingOnlyOffered(
            board: Board,
            librarySeat: SeatId,
            offered: List<forge.game.card.Card>,
            pick: Int,
            effect: forge.game.spellability.SpellAbility,
            activator: forge.game.player.Player,
        ): List<Int> {
            val coordinator = board.bridge.cutCoordinator
            coordinator.registerViewer(SeatId(2))
            coordinator.drain(SeatId(1))
            coordinator.drain(SeatId(2))
            effect.hostCard.clearRemembered()
            offered.forEach(effect.hostCard::addRemembered)
            effect.setActivatingPlayer(activator)
            val grants = offered.mapTo(mutableSetOf()) { ForgeCardId(it.id) }
            val offeredIds = grants.map { board.instanceId(it.value) }.toSet()
            val snapshot = GsmSnapshot.capture(board.game, board.bridge, Board.TEST_MATCH_ID, 0)
            val hiddenForChooser = snapshot.hiddenLibraryIdsFor(SeatId(1), { board.instanceId(it.value) }, grants)
            val hiddenForOther = snapshot.hiddenLibraryIdsFor(SeatId(2), { board.instanceId(it.value) })
            val failure =
                java.util.concurrent.atomic
                    .AtomicReference<Throwable>()
            val engine =
                Thread {
                    board.bridge.promptBridge(SeatId(1)).setDiagnosticContext(board.game, Thread.currentThread())
                    runCatching { effect.api.spellEffect.resolve(effect) }.onFailure(failure::set)
                }.apply {
                    isDaemon = true
                    start()
                }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (coordinator.search.current() == null && coordinator.cardSelect.current() == null && System.nanoTime() < deadline) {
                Thread.onSpinWait()
            }
            val messages = coordinator.drain(SeatId(1)).flatten()
            val otherMessages = coordinator.drain(SeatId(2)).flatten()
            val prompt =
                checkNotNull(messages.singleOrNull { it.hasSelectNReq() || it.hasSearchReq() }) {
                    "No choice prompt: messages=${messages.map { it.type }}, failure=${failure.get()}"
                }
            val objects = messages.filter { it.hasGameStateMessage() }.flatMap { it.gameStateMessage.gameObjectsList }
            val otherObjects = otherMessages.filter { it.hasGameStateMessage() }.flatMap { it.gameStateMessage.gameObjectsList }
            // protocol: IdentityAndZones.hidden-identity
            assertSoftly {
                libraryDisclosureViolations(messages, SeatId(1), hiddenForChooser).shouldBeEmpty()
                otherMessages.any { it.hasGameStateMessage() && it.gameStateMessage.gameStateId == prompt.gameStateId } shouldBe true
                libraryDisclosureViolations(otherMessages, SeatId(2), hiddenForOther).shouldBeEmpty()
                prompt.hasSearchReq() shouldBe false
                prompt.selectNReq.idsList.toSet() shouldBe offeredIds
                objects
                    .filter { it.zoneId == ZoneIds.libraryOf(librarySeat) && it.type == GameObjectType.Card && it.grpId != 0 }
                    .map { it.instanceId }
                    .toSet() shouldBe offeredIds
                (objects + otherObjects).filter { it.type == GameObjectType.RevealedCard }.shouldBeEmpty()
            }
            val picks = prompt.selectNReq.idsList.take(pick)
            coordinator.acceptSettled(leyline.testkit.selectNResp(picks), prompt.gameStateId) shouldBe true
            engine.join(TimeUnit.SECONDS.toMillis(3))
            check(!engine.isAlive) { "Effect did not finish within 3s" }
            failure.get()?.let { throw it }
            val afterObjects =
                (coordinator.drain(SeatId(1)) + coordinator.drain(SeatId(2)))
                    .flatten()
                    .filter { it.hasGameStateMessage() }
                    .flatMap { it.gameStateMessage.gameObjectsList }
            afterObjects.filter { it.type == GameObjectType.RevealedCard }.shouldBeEmpty()
            return picks
        }

        test("opponent choice among revealed library cards shows only those cards and no further reveal (Elemental Teachings)") {
            val board =
                startPuzzleAtMain1(
                    (puzzle + "\naihand=Elemental Teachings")
                        .replace("ailibrary=Forest", "ailibrary=Forest;Mountain;Island;Swamp;Plains;Wastes"),
                )
            val revealed = listOf("Forest", "Mountain", "Island", "Swamp").map { board.ai.library.card(it) }
            val choice =
                board.ai.hand
                    .card("Elemental Teachings")
                    .spellAbilities
                    .single()
                    .subAbility
            val picks = resolveLibraryChoiceShowingOnlyOffered(board, SeatId(2), revealed, pick = 2, effect = choice, activator = board.ai)
            board.ai
                .getZone(ZoneType.Graveyard)
                .cards
                .map { board.instanceId(it.id) }
                .containsAll(picks) shouldBe true
        }

        test("own choice among revealed library cards shows only those cards and no further reveal (Cultivate)") {
            val board =
                startPuzzleAtMain1(
                    (puzzle + "\nhumanhand=Cultivate").replace(
                        "humanlibrary=Mountain;Forest",
                        "humanlibrary=Grizzly Bears;Plains;Island;Swamp",
                    ),
                )
            val revealed = listOf(board.human.library.card("Plains"), board.human.library.card("Island"))
            val choice =
                board.human.hand
                    .card("Cultivate")
                    .spellAbilities
                    .single()
                    .subAbility
            val picks =
                resolveLibraryChoiceShowingOnlyOffered(board, SeatId(1), revealed, pick = 1, effect = choice, activator = board.human)
            board.human
                .getZone(ZoneType.Battlefield)
                .cards
                .map { board.instanceId(it.id) }
                .containsAll(picks) shouldBe true
        }

        test("delayed non-search library reveal retains its callback behavior") {
            val board = startPuzzleAtMain1(puzzle + "\nhumanhand=Strategic Planning")
            val cards = board.ai.getZone(ZoneType.Library).cards
            val ability =
                board.human.hand
                    .card("Strategic Planning")
                    .spellAbilities
                    .single()
            board.human.controller.chooseSingleEntityForEffect(
                cards,
                DelayedReveal(cards, ZoneType.Library, board.ai.view),
                ability,
                "Look",
                false,
                board.ai,
                null,
            ) shouldBe cards.single()
            board
                .stateOnlyDiff()
                .gameObjectsList
                .filter {
                    it.type == GameObjectType.RevealedCard
                }.shouldHaveSize(1)
        }
    })
