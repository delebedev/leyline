package leyline.match

import com.google.protobuf.ByteString
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import leyline.IntegrationTag
import leyline.bridge.bootstrap.GameBootstrap
import leyline.config.EngineSettings
import leyline.config.RuntimeMatchConfig
import leyline.domain.deck.DeckSource
import leyline.domain.service.MatchCoordinator
import leyline.game.bundle.InvariantCheck
import leyline.game.bundle.InvariantChecker
import leyline.game.bundle.InvariantSelection
import leyline.game.mapping.ZoneIds
import leyline.game.mapping.ZoneIds.BATTLEFIELD
import leyline.game.mapping.ZoneIds.STACK
import leyline.testkit.TestCardRegistry
import leyline.testkit.clientMessage
import leyline.testkit.detailInt
import leyline.testkit.detailString
import leyline.testkit.performAction
import leyline.testkit.searchResp
import leyline.testkit.selectNResp
import leyline.testkit.selectTargetsResp
import leyline.testkit.submitTargetsReq
import wotc.mtgo.gre.external.messaging.Messages.*
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class HumanMatchFlowTest :
    FunSpec({
        tags(IntegrationTag)

        beforeSpec {
            GameBootstrap.initializeCardDatabase(quiet = true)
            TestCardRegistry.ensureRegistered()
        }

        test("two human clients receive distinct private hands and independent mulligans") {
            HumanMatchFixture("60 Forest", "60 Mountain").use { match ->
                val mulliganSeats = match.keepAll()
                val forest = TestCardRegistry.repo.findGrpIdByName("Forest")!!
                val mountain = TestCardRegistry.repo.findGrpIdByName("Mountain")!!
                val firstCards = match.greHistory(1).flatMap { it.gameStateMessage.gameObjectsList }
                val secondCards = match.greHistory(2).flatMap { it.gameStateMessage.gameObjectsList }
                assertSoftly {
                    mulliganSeats shouldBe setOf(1, 2)
                    match.greHistory(1).count { it.hasConnectResp() } shouldBe 1
                    match.greHistory(2).count { it.hasConnectResp() } shouldBe 1
                    for (seat in 1..2) {
                        val initial = match.greHistory(seat).first { it.hasGameStateMessage() }.gameStateMessage
                        initial.type shouldBe GameStateType.Full
                        initial.hasTurnInfo() shouldBe true
                    }
                    firstCards.any { it.grpId == forest } shouldBe true
                    secondCards.any { it.grpId == mountain } shouldBe true
                    firstCards.any { it.grpId == mountain } shouldBe false
                    secondCards.any { it.grpId == forest } shouldBe false
                }
            }
        }

        listOf(
            Triple(setOf(1, 2, 3, 4), 4, "four people"),
            Triple(setOf(1, 2, 3), 4, "three people and an AI that starts"),
            Triple(setOf(1, 3), 3, "two people and two AI"),
        ).forEach { (people, first, table) ->
            test("a Commander table of $table gives each person their own hand and starts with the die-roll winner") {
                commanderTable(people, dieRollWinner = first).use { match ->
                    // One person redraws while the others wait; everybody then keeps their own hand.
                    val redrawer = people.last()
                    val asked = mutableListOf<Int>()
                    repeat(people.size + 1) {
                        val (seat, prompt) = match.awaitGre { it.hasMulliganReq() }
                        val redraw = seat == redrawer && seat !in asked
                        match.reply(seat, prompt, if (redraw) redrawHand() else keepHand())
                        asked += seat
                    }
                    val (_, firstDecision) = match.awaitGre { it.hasActionsAvailableReq() }
                    val lands = TABLE_LANDS.map { TestCardRegistry.repo.findGrpIdByName(it)!! }
                    assertSoftly {
                        asked.groupingBy { it }.eachCount() shouldBe people.associateWith { if (it == redrawer) 2 else 1 }
                        for (seat in people) {
                            val gres = match.greHistory(seat)
                            val seen = gres.flatMap { it.gameStateMessage.gameObjectsList }.map { it.grpId }.toSet()
                            (lands[seat - 1] in seen) shouldBe true
                            withClue("private cards of other people seen by seat $seat") {
                                (people - seat).filter { lands[it - 1] in seen } shouldBe emptyList()
                            }
                            val rolls = gres.single { it.hasDieRollResultsResp() }.dieRollResultsResp.playerDieRollsList
                            rolls.map { it.systemSeatId } shouldBe listOf(1, 2, 3, 4)
                            rolls.maxBy { it.rollValue }.systemSeatId shouldBe first
                            gres
                                .map { it.gameStateMessage.turnInfo }
                                .first { it.turnNumber == 1 && it.activePlayer != 0 }
                                .activePlayer shouldBe first
                        }
                        firstDecision.actionsAvailableReq.actionsCount shouldBeGreaterThan 0
                    }
                }
            }
        }

        test("a guest beyond seat 2 gets advice for its own seat and rejoins with its own open question") {
            commanderTable(setOf(1, 2, 3), dieRollWinner = 3).use { match ->
                match.keepAll()
                val (_, asked) = match.awaitGre(3) { it.hasActionsAvailableReq() }
                match.copilotProposal(3).respId shouldBe asked.msgId
                match.copilotProposal(4).intent shouldBe "unrealizable"
                match.detachGuest(3)
                match.connect(3)
                val (_, reissued) = match.awaitGre(3) { it.hasActionsAvailableReq() }
                val state = match.greHistory(3).last { it.gameStateMessage.type == GameStateType.Full }
                assertSoftly {
                    state.msgId shouldBeGreaterThan asked.msgId
                    state.gameStateMessage.playersCount shouldBe 4
                    reissued.msgId shouldBeGreaterThan asked.msgId
                }
                match.reply(3, reissued, performAction { actionType = ActionType.Pass })
                match.awaitGre { it.hasActionsAvailableReq() && it.msgId > reissued.msgId }
            }
        }

        test("a guest's target advice answers its own spell while another person's spell is on the stack") {
            HumanMatchFixture(
                "24 Swamp\n18 Walking Corpse\n18 Murder",
                "24 Forest\n18 Grizzly Bears\n18 Giant Growth",
            ).use { match ->
                match.keepAll()
                val (corpse, murder) = listOf("Walking Corpse", "Murder").map { TestCardRegistry.repo.findGrpIdByName(it)!! }
                val (bears, growth) = listOf("Grizzly Bears", "Giant Growth").map { TestCardRegistry.repo.findGrpIdByName(it)!! }
                var request: GREToClientMessage? = null
                repeat(80) {
                    if (request != null) return@repeat
                    val (seat, prompt) = match.awaitGre(predicate = ::isQuestion)
                    if (!prompt.hasActionsAvailableReq()) {
                        when {
                            seat == 2 && prompt.hasSelectTargetsReq() -> request = prompt
                            prompt.hasDeclareAttackersReq() ->
                                match.reply(seat, prompt, clientMessage(ClientMessageType.SubmitAttackersReq))
                            else -> match.takeAdvice(seat)
                        }
                        return@repeat
                    }
                    val actions = prompt.actionsAvailableReq.actionsList
                    val bothHaveCreatures =
                        match.inZone(1, corpse, BATTLEFIELD).isNotEmpty() && match.inZone(1, bears, BATTLEFIELD).isNotEmpty()
                    val murderOnStack = match.inZone(2, murder, STACK).isNotEmpty()
                    val wanted =
                        when (seat) {
                            1 -> if (bothHaveCreatures) murder else corpse
                            else -> if (murderOnStack) growth else bears
                        }
                    val action =
                        actions.firstOrNull { it.actionType == ActionType.Play_add3 }
                            ?: actions.firstOrNull { it.actionType == ActionType.Cast && it.grpId == wanted }
                    match.reply(seat, prompt, if (action != null) performAction(action) else performAction { actionType = ActionType.Pass })
                }
                val asked = checkNotNull(request) { "The guest never answered Murder with Giant Growth" }
                val offered = asked.selectTargetsReq.targetsList.flatMap { group -> group.targetsList.map { it.targetInstanceId } }
                val advised = match.copilotProposal(2).responseIds
                assertSoftly {
                    offered.any { it in match.inZone(2, corpse, BATTLEFIELD) } shouldBe true
                    advised.size shouldBe 1
                    (advised.single() in match.inZone(2, bears, BATTLEFIELD)) shouldBe true
                }
            }
        }

        test("a table ends without a winner once every person has lost") {
            // The host decks out a round before the guest; the two AI seats could play on.
            HumanMatchFixture(
                landDeck("Ghalta, Primal Hunger", "Forest", lands = 8),
                landDeck("Etali, Primal Storm", "Mountain", lands = 9),
                variant = "commander",
                moreDecks = listOf(landDeck("Sheoldred, Whispering One", "Swamp"), landDeck("Isamaru, Hound of Konda", "Plains")),
            ).use { match ->
                match.keepAll()
                var guestPlayedAlone = false
                while (true) {
                    val (seat, prompt) = match.awaitGre { isQuestion(it) || it.hasIntermissionReq() }
                    if (prompt.hasIntermissionReq()) break
                    if (!prompt.hasActionsAvailableReq()) {
                        match.takeAdvice(seat)
                        continue
                    }
                    val hostLost =
                        match.greHistory(2).any { gre ->
                            gre.gameStateMessage.playersList.any { it.systemSeatNumber == 1 && it.status == PlayerStatus.Removed_a1c6 }
                        }
                    if (hostLost && seat == 2) guestPlayedAlone = true
                    match.reply(seat, prompt, performAction { actionType = ActionType.Pass })
                }
                match.awaitAllCompleted(expectedWinner = 0)
                guestPlayedAlone shouldBe true
            }
        }

        test("a configured die-roll winner without a seat leaves the roll to chance") {
            HumanMatchFixture("60 Forest", "60 Mountain", dieRollWinner = 3).use { match ->
                match.keepAll() shouldBe setOf(1, 2)
            }
        }

        test("the guest's Copilot advice for its opening-hand actions takes its own default put") {
            HumanMatchFixture("60 Forest", "60 Leyline Axe", twoPersonHost = true).use { match ->
                match.keepAll()
                val (_, request) =
                    match.awaitGre(2) { gre ->
                        gre.hasActionsAvailableReq() &&
                            gre.actionsAvailableReq.actionsList.any { it.actionType == ActionType.OpeningHandAction }
                    }
                val put = request.actionsAvailableReq.actionsList.first { it.actionType == ActionType.OpeningHandAction }
                val proposal = match.guestCopilotProposal()
                assertSoftly {
                    proposal.intent shouldBe "perform"
                    proposal.abilityGrpId shouldBe put.abilityGrpId
                    proposal.responseIds shouldBe listOf(put.instanceId)
                }
            }
        }

        test("a reconnect reissues the guest's pending keep using a fresh prompt identity") {
            HumanMatchFixture("60 Forest", "60 Mountain").use { match ->
                val (firstSeat, keep) = match.awaitGre { it.hasMulliganReq() }
                val oldPrompt =
                    if (firstSeat == 2) {
                        keep
                    } else {
                        match.reply(firstSeat, keep, keepHand())
                        match.awaitGre(2) { it.hasMulliganReq() }.second
                    }
                match.detachGuest()
                match.connect(2)
                val (_, freshPrompt) = match.awaitGre(2) { it.hasMulliganReq() }
                freshPrompt.msgId shouldBeGreaterThan oldPrompt.msgId
                match.reply(2, oldPrompt, keepHand())
                match.awaitGre(2) { it.type == GREMessageType.IllegalRequest }
                match.reply(2, freshPrompt, keepHand())
                if (firstSeat == 2) {
                    val (_, hostPrompt) = match.awaitGre(1) { it.hasMulliganReq() }
                    match.reply(1, hostPrompt, keepHand())
                }
                match.awaitGre { it.hasActionsAvailableReq() }
                match.sendGre(2, clientMessage(ClientMessageType.ConcedeReq_097b))
                match.awaitAllCompleted()
            }
        }

        test("a disconnected guest reconnects to the committed outcome without a pending decision") {
            HumanMatchFixture("60 Forest", "60 Mountain", dieRollWinner = 2).use { match ->
                match.awaitGre(2) { it.hasMulliganReq() }
                match.detachGuest()
                match.sendGre(1, clientMessage(ClientMessageType.ConcedeReq_097b))
                match.connect(2)
                match.awaitAllCompleted(expectedWinner = 2)
                match.sendGre(2, clientMessage(ClientMessageType.ConcedeReq_097b))
                assertSoftly {
                    match.completedOutcomes() shouldBe mapOf(1 to 2, 2 to 2)
                    match
                        .greHistory(2)
                        .last { it.hasGameStateMessage() }
                        .gameStateMessage.gameInfo.stage shouldBe GameStage.GameOver
                    match
                        .greHistory(2)
                        .last { it.hasGameStateMessage() }
                        .gameStateMessage.pendingMessageCount shouldBe 0
                }
            }
        }

        test("malformed nested guest messages leave both seats in the match") {
            HumanMatchFixture("60 Forest", "60 Mountain", dieRollWinner = 2).use { match ->
                val (_, keep) = match.awaitGre(2) { it.hasMulliganReq() }
                match.sendMalformedGuestMessages()
                match.reply(2, keep, keepHand())
                val (_, hostKeep) = match.awaitGre(1) { it.hasMulliganReq() }
                match.reply(1, hostKeep, keepHand())
                match.sendGre(2, clientMessage(ClientMessageType.ConcedeReq_097b))
                match.awaitAllCompleted(expectedWinner = 1)
                for (seat in 1..2) {
                    match.greHistory(seat).last().hasIntermissionReq() shouldBe true
                }
            }
        }

        test("the guest can correct a card name and resolve the resulting effect") {
            HumanMatchFixture("60 Forest", "30 Mountain\n30 Pithing Needle", dieRollWinner = 2).use { match ->
                match.keepAll()
                val needle = checkNotNull(TestCardRegistry.repo.findGrpIdByName("Pithing Needle"))
                val name = match.castSpell(2, needle) { it.hasStringInputReq() }
                match.reply(2, name, nameCard("no such card"))
                val (_, retry) = match.awaitGre(2) { it.hasStringInputReq() }
                retry.msgId shouldBeGreaterThan name.msgId
                match.reply(2, retry, nameCard("Grizzly Bears"))
                match.awaitGre(2) { gre ->
                    gre.gameStateMessage.gameObjectsList.any {
                        it.grpId == needle && it.zoneId == BATTLEFIELD
                    }
                }
                match.greHistory(1).none { it.hasStringInputReq() } shouldBe true
            }
        }

        test("the guest receives a fresh scry request after an invalid answer") {
            HumanMatchFixture("60 Forest", "30 Island\n30 Opt", dieRollWinner = 2).use { match ->
                match.keepAll()
                val opt = checkNotNull(TestCardRegistry.repo.findGrpIdByName("Opt"))
                val scry = match.castSpell(2, opt) { it.hasGroupReq() }
                val hiddenCard = scry.groupReq.instanceIdsList.single()
                val hiddenGrpId =
                    match
                        .greHistory(2)
                        .flatMap { it.gameStateMessage.gameObjectsList }
                        .last { it.instanceId == hiddenCard }
                        .grpId
                hiddenGrpId shouldBeGreaterThan 3
                match.reply(2, scry, leyline.bridge.coord.groupResp(listOf(hiddenCard, hiddenCard), emptyList()))
                match.awaitGre(2) { it.type == GREMessageType.IllegalRequest }
                val (_, retry) = match.awaitGre(2) { it.hasGroupReq() }
                retry.msgId shouldBeGreaterThan scry.msgId
                match.reply(2, retry, leyline.bridge.coord.groupResp(listOf(hiddenCard), emptyList()))
                match.awaitGre { it.hasActionsAvailableReq() }
                match.greHistory(1).none { gre ->
                    gre.hasGroupReq() || gre.gameStateMessage.gameObjectsList.any { it.instanceId == hiddenCard && it.grpId == hiddenGrpId }
                } shouldBe true
            }
        }

        test("both seats finish a London redraw and tuck their own cards") {
            HumanMatchFixture("60 Forest", "60 Mountain").use { match ->
                val redraws = mutableSetOf<Int>()
                val tucks = mutableSetOf<Int>()
                repeat(6) {
                    val (seat, prompt) = match.awaitGre { it.hasMulliganReq() || it.hasGroupReq() }
                    when {
                        prompt.hasGroupReq() -> {
                            val ids = prompt.groupReq.instanceIdsList
                            ids.size shouldBe 7
                            match.reply(seat, prompt, leyline.bridge.coord.groupResp(ids.dropLast(1), ids.takeLast(1)))
                            tucks += seat
                        }
                        redraws.add(seat) ->
                            match.reply(
                                seat,
                                prompt,
                                clientMessage(ClientMessageType.MulliganResp_097b) {
                                    mulliganResp = MulliganResp.newBuilder().setDecision(MulliganOption.Mulligan).build()
                                },
                            )
                        else -> {
                            prompt.mulliganReq.mulliganCount shouldBe 1
                            match.reply(seat, prompt, keepHand())
                        }
                    }
                }
                tucks shouldBe setOf(1, 2)
                match.awaitGre { it.hasActionsAvailableReq() }
            }
        }

        test("seeded Constructed and Commander games preserve private cards and finish for both seats") {
            val gamesPerFormat = System.getenv("LEYLINE_TWO_PLAYER_TEST_SEEDS")?.toInt() ?: 1
            for (variant in listOf(null, "commander")) {
                repeat(gamesPerFormat) { seed ->
                    val forestDeck = if (variant == null) "60 Forest" else "[Commander]\n1 Ghalta, Primal Hunger\n[Deck]\n99 Forest"
                    val mountainDeck = if (variant == null) "60 Mountain" else "[Commander]\n1 Etali, Primal Storm\n[Deck]\n99 Mountain"
                    val starter = seed % 2 + 1
                    HumanMatchFixture(forestDeck, mountainDeck, variant, seed.toLong(), starter).use { match ->
                        assertSoftly {
                            match.keepAll() shouldBe setOf(1, 2)
                            match.greHistory(starter).first { it.hasMulliganReq() }.systemSeatIdsList shouldBe listOf(starter)
                            match
                                .greHistory(starter)
                                .first {
                                    it.hasGameStateMessage() && it.gameStateMessage.turnInfo.decisionPlayer > 0
                                }.gameStateMessage.turnInfo.activePlayer shouldBe starter
                        }
                        val players = mutableSetOf<Int>()
                        var turn = 0
                        repeat(40) {
                            if (turn >= 3 && players.size == 2) return@repeat
                            val (seat, prompt) = match.awaitGre { it.hasActionsAvailableReq() }
                            turn = match.greHistory(seat).maxOf { it.gameStateMessage.turnInfo.turnNumber }
                            val play = prompt.actionsAvailableReq.actionsList.firstOrNull { it.actionType == ActionType.Play_add3 }
                            if (play != null && players.add(seat)) {
                                match.reply(seat, prompt, performAction(play))
                            } else {
                                match.reply(seat, prompt, performAction { actionType = ActionType.Pass })
                            }
                        }
                        players shouldBe setOf(1, 2)
                        turn shouldBeGreaterThanOrEqual 3
                        if (variant != null) {
                            for (seat in 1..2) {
                                match.greHistory(seat).any {
                                    it.gameStateMessage.zonesList.any { zone ->
                                        zone.type == ZoneType.Command
                                    }
                                } shouldBe
                                    true
                            }
                        }
                        val loser = seed % 2 + 1
                        match.sendGre(loser, clientMessage(ClientMessageType.ConcedeReq_097b))
                        match.awaitAllCompleted(expectedWinner = 3 - loser)
                        val hiddenCards = listOf("Mountain", "Forest")
                        for (seat in 1..2) {
                            val hiddenGrpId = TestCardRegistry.repo.findGrpIdByName(hiddenCards[seat - 1])
                            checkNotNull(hiddenGrpId)
                            match.greHistory(seat).none { gre ->
                                gre.gameStateMessage.gameObjectsList.any {
                                    it.grpId == hiddenGrpId &&
                                        it.zoneId != BATTLEFIELD
                                } ||
                                    gre.actionsAvailableReq.actionsList.any { it.grpId == hiddenGrpId }
                            } shouldBe true
                        }
                    }
                }
            }
        }

        test("a choice each player makes in turn never links to the other's private state") {
            // protocol: Messages.prev-last-received
            HumanMatchFixture("60 Forest", "30 Mountain\n30 Tremble", dieRollWinner = 1).use { match ->
                match.keepAll()
                val tremble = checkNotNull(TestCardRegistry.repo.findGrpIdByName("Tremble"))
                val guestChoice = match.castSpell(2, tremble) { it.hasSelectNReq() }
                match.reply(2, guestChoice, selectNResp(listOf(guestChoice.selectNReq.idsList.first())))
                val (_, hostChoice) = match.awaitGre(1) { it.hasSelectNReq() }
                match.reply(1, hostChoice, selectNResp(listOf(hostChoice.selectNReq.idsList.first())))
                match.awaitGre { it.hasActionsAvailableReq() }
                match.brokenStateLinks().shouldBeEmpty()
            }
        }

        test("a card one player reveals from the opening hand is known to the other") {
            HumanMatchFixture("60 Chancellor of the Forge", "60 Forest", dieRollWinner = 1).use { match ->
                match.keepAll()
                val (_, request) =
                    match.awaitGre(1) { gre ->
                        gre.hasActionsAvailableReq() &&
                            gre.actionsAvailableReq.actionsList.any { it.actionType == ActionType.OpeningHandAction }
                    }
                val reveal = request.actionsAvailableReq.actionsList.first { it.actionType == ActionType.OpeningHandAction }
                match.reply(1, request, performAction(reveal))
                val (_, rest) = match.awaitGre(1) { it.hasActionsAvailableReq() }
                match.reply(1, rest, performAction { actionType = ActionType.Pass })
                // The revealed Chancellor makes a Goblin in the first upkeep, which can attack.
                match.awaitGre(1) { it.hasDeclareAttackersReq() }
                match.greHistory(2).flatMap { it.gameStateMessage.persistentAnnotationsList }.count {
                    AnnotationType.InstanceRevealedToOpponent in it.typeList
                } shouldBe 1
            }
        }

        test("a card one player searches for is revealed to the other in the state that moves it") {
            HumanMatchFixture("30 Forest\n30 Lay of the Land", "60 Forest", dieRollWinner = 1).use { match ->
                match.keepAll()
                val spell = checkNotNull(TestCardRegistry.repo.findGrpIdByName("Lay of the Land"))
                val search = match.castSpell(1, spell) { it.hasSearchReq() }
                match.reply(1, search, searchResp(listOf(search.searchReq.itemsSoughtList.first())))
                match.awaitGre { it.hasActionsAvailableReq() }
                val moves =
                    match.greHistory(2).map { it.gameStateMessage }.filter { state ->
                        state.annotationsList.any {
                            AnnotationType.ZoneTransfer_af5a in it.typeList &&
                                it.detailInt("zone_src") == ZoneIds.P1_LIBRARY &&
                                it.detailString("category") == "Put"
                        }
                    }
                assertSoftly {
                    moves.size shouldBe 1
                    moves.flatMap { it.persistentAnnotationsList }.any { AnnotationType.InstanceRevealedToOpponent in it.typeList } shouldBe
                        true
                }
            }
        }

        test("a card one of four people reveals names every other person as viewer") {
            val searcher = "[Commander]\n1 Ghalta, Primal Hunger\n[Deck]\n40 Forest\n59 Lay of the Land"
            commanderTable(setOf(1, 2, 3, 4), dieRollWinner = 1, firstDeck = searcher).use { match ->
                match.keepAll()
                val spell = checkNotNull(TestCardRegistry.repo.findGrpIdByName("Lay of the Land"))
                val search = match.castSpell(1, spell) { it.hasSearchReq() }
                match.reply(1, search, searchResp(listOf(search.searchReq.itemsSoughtList.first())))
                match.awaitGre { it.hasActionsAvailableReq() }
                assertSoftly {
                    for (seat in 2..4) {
                        withClue("seat $seat") {
                            match.revealedTo(seat).map { it.viewersList }.distinct() shouldBe listOf(listOf(2, 3, 4))
                            match.greHistory(seat).flatMap { it.gameStateMessage.persistentAnnotationsList }.any {
                                AnnotationType.InstanceRevealedToOpponent in it.typeList
                            } shouldBe true
                        }
                    }
                }
            }
        }

        test("a hand one of four people looks at stays unknown to the others") {
            val looker = "[Commander]\n1 Etali, Primal Storm\n[Deck]\n50 Island\n49 Ingenious Thief"
            commanderTable(setOf(1, 2, 3, 4), dieRollWinner = 1, firstDeck = looker).use { match ->
                match.keepAll()
                val spell = checkNotNull(TestCardRegistry.repo.findGrpIdByName("Ingenious Thief"))
                val target = match.castSpell(1, spell) { it.hasSelectTargetsReq() }
                match.reply(1, target, selectTargetsResp(listOf(2)))
                val (_, chosen) = match.awaitGre(1) { it.hasSelectTargetsReq() }
                match.reply(1, chosen, submitTargetsReq())
                // Pass until the trigger resolves, then once more so that every seat has the state with the look.
                do {
                    val looked = match.revealedTo(1).isNotEmpty()
                    val (seat, prompt) = match.awaitGre { it.hasActionsAvailableReq() }
                    match.reply(seat, prompt, performAction { actionType = ActionType.Pass })
                } while (!looked)
                match.awaitGre { it.hasActionsAvailableReq() || it.hasSelectNReq() }
                assertSoftly {
                    match.revealedTo(1).map { it.ownerSeatId }.distinct() shouldBe listOf(2)
                    (2..4).associateWith { match.revealedTo(it).size } shouldBe mapOf(2 to 0, 3 to 0, 4 to 0)
                }
            }
        }

        test("states keep naming the last one their recipient received through combat, instants, choices and a rejoin") {
            val host = "[Commander]\n1 Ghalta, Primal Hunger\n[Deck]\n39 Forest\n30 Grizzly Bears\n30 Craw Wurm"
            val guest = "[Commander]\n1 Etali, Primal Storm\n[Deck]\n39 Mountain\n20 Lightning Bolt\n20 Goblin Piker\n20 Hill Giant"
            val bolt = checkNotNull(TestCardRegistry.repo.findGrpIdByName("Lightning Bolt"))
            val seeds = System.getenv("LEYLINE_TWO_PLAYER_TEST_SEEDS")?.toInt() ?: 1
            repeat(seeds) { seed ->
                HumanMatchFixture(host, guest, "commander", seed.toLong(), dieRollWinner = seed % 2 + 1).use { match ->
                    match.playOn(untilTurn = 8)
                    match.detachGuest()
                    match.connect(2)
                    match.playOn(untilTurn = 16)
                    val seen = match.greHistory(2).flatMap { it.gameStateMessage.gameObjectsList }
                    assertSoftly {
                        match.turn() shouldBeGreaterThan 8
                        seen.any { it.attackState == AttackState.Attacking } shouldBe true
                        seen.any { it.zoneId == STACK && it.grpId == bolt } shouldBe true
                    }
                }
            }
        }

        test("both human seats play lands and the other seat cannot answer their action prompt") {
            HumanMatchFixture("60 Forest", "60 Mountain").use { match ->
                match.keepAll()
                val played = mutableSetOf<Int>()
                var checkedWrongSeat = false
                repeat(40) {
                    if (played.size == 2) return@repeat
                    val (seat, prompt) = match.awaitGre { it.hasActionsAvailableReq() }
                    val actions = prompt.actionsAvailableReq.actionsList
                    val land = actions.firstOrNull { it.actionType == ActionType.Play_add3 }
                    if (land != null && seat !in played) {
                        if (!checkedWrongSeat) {
                            val wrongSeat = if (seat == 1) 2 else 1
                            match.reply(wrongSeat, prompt, performAction(land))
                            val (_, rejected) = match.awaitGre(wrongSeat) { it.type == GREMessageType.IllegalRequest }
                            assertSoftly {
                                rejected.type shouldBe GREMessageType.IllegalRequest
                            }
                            checkedWrongSeat = true
                        }
                        match.reply(seat, prompt, performAction(land))
                        played += seat
                    } else {
                        match.reply(seat, prompt, performAction { actionType = ActionType.Pass })
                    }
                }
                assertSoftly {
                    played shouldBe setOf(1, 2)
                    checkedWrongSeat shouldBe true
                }
                match.sendGre(1, clientMessage(ClientMessageType.ConcedeReq_097b))
                match.awaitAllCompleted()
            }
        }
    })

/** A Commander deck whose basic land tells its owner's private cards from everybody else's. */
private fun landDeck(
    commander: String,
    land: String,
    lands: Int = 99,
) = "[Commander]\n1 $commander\n[Deck]\n$lands $land"

/** The questions these scripted games meet after the opening hands. */
private fun isQuestion(gre: GREToClientMessage) =
    gre.hasActionsAvailableReq() || gre.hasSelectTargetsReq() || gre.hasDeclareAttackersReq() || gre.hasSelectNReq()

private val TABLE_LANDS = listOf("Forest", "Mountain", "Swamp", "Plains")

private fun commanderTable(
    people: Set<Int>,
    dieRollWinner: Int,
    firstDeck: String = landDeck("Ghalta, Primal Hunger", TABLE_LANDS[0]),
) = HumanMatchFixture(
    firstDeck,
    landDeck("Etali, Primal Storm", TABLE_LANDS[1]),
    variant = "commander",
    dieRollWinner = dieRollWinner,
    moreDecks = listOf(landDeck("Sheoldred, Whispering One", TABLE_LANDS[2]), landDeck("Isamaru, Hound of Konda", TABLE_LANDS[3])),
    people = people,
)

private fun nameCard(name: String) =
    clientMessage(ClientMessageType.StringInputResp_097b) {
        stringInputResp = StringInputResp.newBuilder().setInputValue(name).build()
    }

private fun redrawHand() =
    clientMessage(ClientMessageType.MulliganResp_097b) {
        mulliganResp = MulliganResp.newBuilder().setDecision(MulliganOption.Mulligan).build()
    }

private fun keepHand() =
    clientMessage(ClientMessageType.MulliganResp_097b) {
        mulliganResp = MulliganResp.newBuilder().setDecision(MulliganOption.AcceptHand).build()
    }

/** Independent players connected through the production byte runtime. */
private class HumanMatchFixture(
    deck1: String,
    deck2: String,
    variant: String? = null,
    seed: Long = 42,
    dieRollWinner: Int = 1,
    moreDecks: List<String> = emptyList(),
    private val people: Set<Int> = setOf(1, 2),
    /** Launches through the options of a host that seats at most two people. */
    twoPersonHost: Boolean = false,
) : AutoCloseable {
    private val matchId = UUID.randomUUID().toString()
    private val requestId = AtomicInteger()
    private val output = LinkedBlockingQueue<Pair<Int, MatchServiceToClientMessage>>()
    private val history = CopyOnWriteArrayList<Pair<Int, MatchServiceToClientMessage>>()
    private val config =
        RuntimeMatchConfig(
            matchId,
            DeckSource.ForgeText(deck1),
            DeckSource.ForgeText(deck2),
            variant,
            seed,
            humanVsHuman = twoPersonHost,
            additionalAiDecks = moreDecks.map { DeckSource.ForgeText(it) },
            people = people,
        )
    private val stateLinks =
        people.associateWith {
            InvariantChecker(InvariantSelection.only("previous-state links per recipient", InvariantCheck.PrevStateReceived))
        }
    private val handle =
        InProcessMatchRuntime(
            EngineSettings(dieRollWinner = dieRollWinner, aiSpeed = 0.0, aiTurnWaitMs = 2_000),
            MatchCoordinator.NOOP,
            TestCardRegistry.repo,
            File("data/puzzles"),
        ).launch(
            if (twoPersonHost) {
                MatchRuntimeLaunch(config, onFrame = { record(1, it) }, onSeat2Frame = { record(2, it) })
            } else {
                MatchRuntimeLaunch(config, onFrame = { record(1, it) }, onGuestFrame = ::record)
            },
        )

    init {
        (listOf(deck1, deck2) + moreDecks).forEach(TestCardRegistry::ensureDeckRegistered)
        try {
            people.forEach(::connect)
        } catch (failure: Throwable) {
            close()
            throw failure
        }
    }

    private fun record(
        seat: Int,
        bytes: ByteArray,
    ) {
        val message = MatchServiceToClientMessage.parseFrom(bytes)
        check(message.greToClientEvent.greToClientMessagesList.all { it.systemSeatIdsList.isEmpty() || seat in it.systemSeatIdsList })
        stateLinks.getValue(seat).let { links ->
            synchronized(links) { links.processAll(message.greToClientEvent.greToClientMessagesList) }
        }
        val item = seat to message
        history += item
        output.add(item)
    }

    fun connect(seat: Int) {
        handle.receive(
            seat,
            service(
                ClientToMatchServiceMessageType.AuthenticateRequest_f487,
                AuthenticateRequest
                    .newBuilder()
                    .setClientId("local-$seat")
                    .build()
                    .toByteString(),
            ).toByteArray(),
        )
        val connect =
            clientMessage(ClientMessageType.ConnectReq_097b) {
                systemSeatId = seat
                connectReq = ConnectReq.getDefaultInstance()
            }
        handle.receive(
            seat,
            service(
                ClientToMatchServiceMessageType.ClientToMatchDoorConnectRequest_f487,
                ClientToMatchDoorConnectRequest
                    .newBuilder()
                    .setMatchId(matchId)
                    .setClientToGreMessageBytes(connect.toByteString())
                    .build()
                    .toByteString(),
            ).toByteArray(),
        )
    }

    fun sendMalformedGuestMessages() {
        val truncatedField = ByteString.copyFrom(byteArrayOf(0x0a))
        for (type in listOf(
            ClientToMatchServiceMessageType.AuthenticateRequest_f487,
            ClientToMatchServiceMessageType.ClientToMatchDoorConnectRequest_f487,
            ClientToMatchServiceMessageType.ClientToGremessage,
        )) {
            handle.receive(2, service(type, truncatedField).toByteArray())
        }
        val connect =
            ClientToMatchDoorConnectRequest
                .newBuilder()
                .setMatchId(matchId)
                .setClientToGreMessageBytes(truncatedField)
                .build()
        handle.receive(
            2,
            service(ClientToMatchServiceMessageType.ClientToMatchDoorConnectRequest_f487, connect.toByteString()).toByteArray(),
        )
    }

    fun detachGuest(seat: Int = 2) = handle.detachSeat(seat)

    fun copilotProposal(seat: Int) = handle.copilotProposal(seat)

    fun guestCopilotProposal() = handle.guestCopilotProposal()

    /** Answers the open prompt of [seat] with its own advice. */
    fun takeAdvice(seat: Int) = copilotProposal(seat).responses.forEach { sendGre(seat, ClientToGREMessage.parseFrom(it.hexToByteArray())) }

    /** Instances of [grpId] in the public zone [zoneId], as [seat] now sees it. */
    fun inZone(
        seat: Int,
        grpId: Int,
        zoneId: Int,
    ): List<Int> {
        val states = greHistory(seat).map { it.gameStateMessage }
        val known =
            states
                .flatMap { it.gameObjectsList }
                .filter { it.grpId == grpId }
                .map { it.instanceId }
                .toSet()
        val contents =
            states
                .flatMap { it.zonesList }
                .lastOrNull { it.zoneId == zoneId }
                ?.objectInstanceIdsList
                .orEmpty()
        return contents.filter { it in known }
    }

    fun greHistory(seat: Int): List<GREToClientMessage> =
        history
            .filter { it.first == seat }
            .flatMap { it.second.greToClientEvent.greToClientMessagesList }

    fun revealedTo(seat: Int): List<GameObjectInfo> =
        greHistory(seat).flatMap { it.gameStateMessage.gameObjectsList }.filter { it.type == GameObjectType.RevealedCard }

    fun keepAll(): Set<Int> {
        val kept = mutableSetOf<Int>()
        repeat(people.size) {
            val (seat, prompt) = awaitGre { it.hasMulliganReq() }
            reply(
                seat,
                prompt,
                clientMessage(ClientMessageType.MulliganResp_097b) {
                    mulliganResp = MulliganResp.newBuilder().setDecision(MulliganOption.AcceptHand).build()
                },
            )
            kept += seat
        }
        return kept
    }

    fun reply(
        seat: Int,
        prompt: GREToClientMessage,
        message: ClientToGREMessage,
    ) = sendGre(
        seat,
        message
            .toBuilder()
            .setRespId(prompt.msgId)
            .setGameStateId(prompt.gameStateId)
            .build(),
    )

    fun sendGre(
        seat: Int,
        message: ClientToGREMessage,
    ) = handle.receive(
        seat,
        service(
            ClientToMatchServiceMessageType.ClientToGremessage,
            message
                .toBuilder()
                .setSystemSeatId(seat)
                .build()
                .toByteString(),
        ).toByteArray(),
    )

    fun awaitGre(
        seat: Int? = null,
        predicate: (GREToClientMessage) -> Boolean,
    ): Pair<Int, GREToClientMessage> {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (true) {
            val left = deadline - System.nanoTime()
            check(left > 0) {
                "No requested GRE message for seat $seat; types=${history.takeLast(8).map {
                    it.second.greToClientEvent.greToClientMessagesList.map { gre ->
                        gre.type
                    }
                }}"
            }
            val item =
                output.poll(left, TimeUnit.NANOSECONDS) ?: error(
                    "Timed out waiting for GRE for seat $seat; " +
                        "recent=${history.takeLast(10).map { entry ->
                            entry.first to
                                entry.second.greToClientEvent.greToClientMessagesList
                                    .map { it.type to it.msgId }
                        }}; workers=${Thread.getAllStackTraces().filterKeys { it.name.startsWith("match-runtime-delivery-") }
                            .map { (thread, stack) -> thread.name to stack.take(10).toList() }}",
                )
            if (seat != null && item.first != seat) continue
            item.second.greToClientEvent.greToClientMessagesList
                .firstOrNull(predicate)
                ?.let { return item.first to it }
        }
    }

    fun castSpell(
        caster: Int,
        grpId: Int,
        decision: (GREToClientMessage) -> Boolean,
    ): GREToClientMessage {
        var cast = false
        repeat(30) {
            val (seat, prompt) = awaitGre { it.hasActionsAvailableReq() || decision(it) }
            if (decision(prompt)) {
                cast shouldBe true
                seat shouldBe caster
                return prompt
            }
            val actions = prompt.actionsAvailableReq.actionsList
            val spell = actions.firstOrNull { it.grpId == grpId && it.actionType == ActionType.Cast }
            val play = actions.firstOrNull { it.actionType == ActionType.Play_add3 }
            when {
                spell != null && !cast -> {
                    seat shouldBe caster
                    reply(seat, prompt, performAction(spell))
                    cast = true
                }
                play != null -> reply(seat, prompt, performAction(play))
                else -> reply(seat, prompt, performAction { actionType = ActionType.Pass })
            }
        }
        error("Seat $caster never received the decision for grpId $grpId")
    }

    /**
     * Plays until a turn starts or the game ends: the guest follows its Copilot, the host plays lands and
     * creatures and declares no combat.
     */
    fun playOn(untilTurn: Int) {
        while (turn() < untilTurn) {
            val (seat, message) = output.poll(10, TimeUnit.SECONDS) ?: error("The game stopped on turn ${turn()}: ${recent()}")
            val room = message.matchGameRoomStateChangedEvent.gameRoomInfo
            if (room.stateType == MatchGameRoomStateType.MatchCompleted) return
            message.greToClientEvent.greToClientMessagesList.forEach { gre -> if (seat == 1) answerAsHost(gre) else answerAsGuest(gre) }
        }
    }

    fun turn() = (1..2).maxOf { seat -> greHistory(seat).maxOfOrNull { it.gameStateMessage.turnInfo.turnNumber } ?: 0 }

    private fun recent() =
        history.takeLast(8).map { (seat, sent) -> seat to sent.greToClientEvent.greToClientMessagesList.map { "${it.type}#${it.msgId}" } }

    private fun answerAsHost(gre: GREToClientMessage) {
        val answer =
            when {
                gre.hasMulliganReq() -> keepHand()
                gre.hasDeclareAttackersReq() -> clientMessage(ClientMessageType.SubmitAttackersReq)
                gre.hasDeclareBlockersReq() -> clientMessage(ClientMessageType.SubmitBlockersReq)
                gre.hasActionsAvailableReq() -> {
                    val actions = gre.actionsAvailableReq.actionsList
                    val action =
                        actions.firstOrNull { it.actionType == ActionType.Play_add3 }
                            ?: actions.firstOrNull { it.actionType == ActionType.Cast && it.hasAutoTapSolution() }
                    action?.let(::performAction) ?: performAction { actionType = ActionType.Pass }
                }
                else -> return
            }
        reply(1, gre, answer)
    }

    private fun answerAsGuest(gre: GREToClientMessage) {
        if (gre.hasMulliganReq()) return reply(2, gre, keepHand())
        val proposal = handle.guestCopilotProposal()
        if (proposal.respId != gre.msgId) return
        when {
            proposal.responses.isNotEmpty() ->
                proposal.responses.forEach { hex -> sendGre(2, ClientToGREMessage.parseFrom(hex.hexToByteArray())) }
            gre.hasActionsAvailableReq() -> reply(2, gre, performAction { actionType = ActionType.Pass })
        }
    }

    fun completedOutcomes(): Map<Int, Int> =
        history
            .filter { (_, message) ->
                message.matchGameRoomStateChangedEvent.gameRoomInfo.stateType == MatchGameRoomStateType.MatchCompleted
            }.associate { (seat, message) ->
                seat to
                    message.matchGameRoomStateChangedEvent.gameRoomInfo.finalMatchResult.resultListList
                        .first()
                        .winningTeamId
            }

    fun awaitAllCompleted(expectedWinner: Int? = null) {
        val completed = mutableSetOf<Int>()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (completed.size < people.size) {
            val left = deadline - System.nanoTime()
            check(left > 0) { "Only seats $completed received match completion" }
            val item = output.poll(left, TimeUnit.NANOSECONDS) ?: error("Missing terminal room output")
            if (item.second.hasMatchGameRoomStateChangedEvent() &&
                item.second.matchGameRoomStateChangedEvent.gameRoomInfo.stateType == MatchGameRoomStateType.MatchCompleted
            ) {
                if (expectedWinner != null) {
                    val results = item.second.matchGameRoomStateChangedEvent.gameRoomInfo.finalMatchResult.resultListList
                    results.map { it.winningTeamId }.toSet() shouldBe setOf(expectedWinner)
                }
                completed += item.first
            }
        }
        completed shouldBe people
    }

    private fun service(
        type: ClientToMatchServiceMessageType,
        payload: ByteString,
    ): ClientToMatchServiceMessage =
        ClientToMatchServiceMessage
            .newBuilder()
            .setRequestId(requestId.incrementAndGet())
            .setClientToMatchServiceMessageType(type)
            .setPayload(payload)
            .build()

    /** Closes the match, then requires that every `Diff` state names the last state its seat received. */
    override fun close() {
        handle.close()
        val broken = brokenStateLinks()
        check(broken.isEmpty()) { "Broken state links: $broken" }
    }

    fun brokenStateLinks() =
        stateLinks.flatMap { (seat, links) -> synchronized(links) { links.violations.map { "seat $seat gsId=${it.gsId} ${it.message}" } } }
}
