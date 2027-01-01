package leyline.match

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import leyline.IntegrationTag
import leyline.bridge.bootstrap.GameBootstrap
import leyline.bridge.types.SeatId
import leyline.config.TEAM_COMMANDER
import leyline.game.mapping.ZoneIds
import leyline.testkit.TestCardRegistry
import leyline.testkit.clientMessage
import leyline.testkit.declareAttackersResp
import leyline.testkit.declareBlockersResp
import leyline.testkit.performAction
import leyline.testkit.playerDamageRecipient
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.ClientMessageType
import wotc.mtgo.gre.external.messaging.Messages.FailureReason
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.MatchGameRoomStateType

class TeamCommanderTest :
    FunSpec({
        tags(IntegrationTag)

        beforeSpec {
            GameBootstrap.initializeCardDatabase(quiet = true)
            TestCardRegistry.ensureRegistered()
        }

        fun table(people: Set<Int>) =
            HumanMatchFixture(
                landDeck("Ghalta, Primal Hunger", "Forest"),
                landDeck("Etali, Primal Storm", "Mountain"),
                variant = TEAM_COMMANDER,
                moreDecks = listOf(landDeck("Sheoldred, Whispering One", "Swamp"), landDeck("Isamaru, Hound of Konda", "Plains")),
                people = people,
            )

        test("partners see each other’s hands and the second seat can play a land on their first turn") {
            val seats = setOf(1, 2, 3, 4)
            table(seats).use { match ->
                match.keepAll() shouldBe seats
                val (first, prompt) = match.awaitGre { it.hasActionsAvailableReq() }
                first shouldBe 1
                for (viewer in seats) {
                    val states = match.greHistory(viewer).map { it.gameStateMessage }
                    val state = states.last { it.teamsCount > 0 }
                    state.teamsList.map { it.playerIdsList } shouldBe listOf(listOf(1, 2), listOf(3, 4))
                    val players = states.last { it.playersCount == 4 }.playersList.sortedBy { it.systemSeatNumber }
                    players.map { it.teamId } shouldBe listOf(1, 1, 2, 2)
                    players.map { it.lifeTotal } shouldBe listOf(60, 60, 60, 60)
                    val view = match.view(viewer)
                    for (owner in seats) {
                        val hand = view.zones.getValue(ZoneIds.handOf(owner)).objectInstanceIdsList
                        hand.size shouldBe 7
                        val known = hand.count { (view.objects[it]?.grpId ?: 0) > 0 }
                        withClue("seat $viewer inspecting seat $owner: ${hand.map { view.objects[it]?.grpId }}") {
                            known shouldBe if (players[owner - 1].teamId == players[viewer - 1].teamId) 7 else 0
                        }
                    }
                }
                match.reply(first, prompt, performAction { actionType = ActionType.Pass })
                val (next, second) = match.awaitGre { it.hasActionsAvailableReq() }
                next shouldBe 2
                val land = second.actionsAvailableReq.actionsList.first { it.actionType == ActionType.Play_add3 }
                match.reply(next, second, performAction(land))
                val (back, _) = match.awaitGre { it.hasActionsAvailableReq() }
                back shouldBe 1
                match.inZone(1, land.grpId, ZoneIds.BATTLEFIELD).size shouldBe 1
            }
        }

        test("a concession by either partner awards the other team the match") {
            for ((people, leaver, winner) in listOf(Triple(setOf(1), 1, 2), Triple(setOf(1, 2, 3, 4), 4, 1), Triple(setOf(1, 2), 2, 2))) {
                table(people).use { match ->
                    match.keepAll()
                    match.awaitGre { it.hasActionsAvailableReq() }
                    match.concede(leaver)
                    match.awaitAllCompleted()
                    match.completedOutcomes() shouldBe people.associateWith { winner }
                    for (viewer in people) {
                        val rooms = match.roomHistory(viewer)
                        for (state in listOf(MatchGameRoomStateType.Playing, MatchGameRoomStateType.MatchCompleted)) {
                            val roster = rooms.last { it.stateType == state }.gameRoomConfig.reservedPlayersList
                            roster.map { it.systemSeatId to it.teamId } shouldBe listOf(1 to 1, 2 to 1, 3 to 2, 4 to 2)
                        }
                    }
                }
            }
        }

        for (partnerMoves in listOf(false, true)) {
            test("teammates declare jointly and can retry a rejected block (partner moves=$partnerMoves)") {
                HumanMatchFixture(
                    landDeck("Reno and Rude", "Swamp"),
                    landDeck("Isamaru, Hound of Konda", "Plains"),
                    variant = TEAM_COMMANDER,
                    moreDecks = List(2) { landDeck("Isamaru, Hound of Konda", "Plains") },
                    people = setOf(1, 2, 3, 4),
                ).use { match ->
                    match.keepAll()
                    val (first, attack) =
                        match.playUntil(
                            {
                                _,
                                actions,
                                ->
                                actions.firstOrNull { it.actionType == ActionType.Cast || it.actionType == ActionType.Play_add3 }
                            },
                        ) { seat, req -> seat == 1 && req.declareAttackersReq.attackersCount > 0 }

                    fun declareAttacker(
                        seat: Int,
                        request: GREToClientMessage,
                        target: Int,
                    ): Int {
                        val attacker =
                            request.declareAttackersReq.attackersList
                                .single()
                                .attackerInstanceId
                        match.reply(
                            seat,
                            request,
                            declareAttackersResp(
                                listOf(attacker),
                                damageRecipients =
                                    mapOf(
                                        attacker to playerDamageRecipient(target),
                                    ),
                            ),
                        )
                        val (_, echo) = match.awaitGre { it.hasDeclareAttackersReq() }
                        match.reply(seat, echo, clientMessage(ClientMessageType.SubmitAttackersReq))
                        return attacker
                    }
                    val menace = declareAttacker(first, attack, 3)
                    val (partner, partnerAttack) = match.playUntil({ _, _ -> null }) { _, req -> req.hasDeclareAttackersReq() }
                    partner shouldBe 2
                    val ordinary = declareAttacker(partner, partnerAttack, 4)

                    val (defender, block) = match.playUntil({ _, _ -> null }) { _, req -> req.hasDeclareBlockersReq() }
                    defender shouldBe 3

                    fun chooseBlock(
                        seat: Int,
                        request: GREToClientMessage,
                        attacker: Int,
                    ): GREToClientMessage {
                        val blocker =
                            request.declareBlockersReq.blockersList
                                .single()
                                .blockerInstanceId
                        match.reply(seat, request, declareBlockersResp(mapOf(blocker to attacker)))
                        val (_, echo) = match.awaitGre { it.hasDeclareBlockersReq() }
                        echo.declareBlockersReq.blockWarningsCount shouldBe 0
                        return echo
                    }

                    val submit = clientMessage(ClientMessageType.SubmitBlockersReq)
                    var rejectedSubmit = chooseBlock(defender, block, menace)
                    match.reply(defender, rejectedSubmit, submit, includeSeat = false)
                    val (otherDefender, partnerBlock) = match.playUntil({ _, _ -> null }) { _, req -> req.hasDeclareBlockersReq() }
                    otherDefender shouldBe 4
                    match.reply(otherDefender, chooseBlock(otherDefender, partnerBlock, ordinary), submit)

                    repeat(if (partnerMoves) 1 else 2) { attempt ->
                        val (asked, retry) = match.awaitGre { it.hasDeclareBlockersReq() }
                        val refusal = match.greHistory(defender).last { it.hasIllegalRequestMessage() }
                        val invalid = refusal.illegalRequestMessage.invalidMessage
                        assertSoftly {
                            asked shouldBe defender
                            retry.declareBlockersReq.blockersList
                                .single()
                                .selectedAttackerInstanceIdsList shouldBe emptyList()
                            refusal.systemSeatIdsList shouldBe listOf(defender)
                            refusal.illegalRequestMessage.reason shouldBe FailureReason.InvalidOptionSelection
                            invalid.type shouldBe ClientMessageType.SubmitBlockersReq
                            invalid.respId shouldBe rejectedSubmit.msgId
                            invalid.gameStateId shouldBe rejectedSubmit.gameStateId
                            invalid.systemSeatId shouldBe if (attempt == 0) 0 else defender
                        }
                        rejectedSubmit = if (attempt == 0) chooseBlock(defender, retry, menace) else retry
                        match.reply(defender, rejectedSubmit, submit)
                        val (askedPartner, retryPartner) = match.awaitGre { it.hasDeclareBlockersReq() }
                        assertSoftly {
                            askedPartner shouldBe otherDefender
                            retryPartner.declareBlockersReq.blockersList
                                .single()
                                .selectedAttackerInstanceIdsList shouldBe listOf(ordinary)
                            match.greHistory(otherDefender).none { it.hasIllegalRequestMessage() } shouldBe true
                        }
                        val partnerSubmit = if (partnerMoves) chooseBlock(otherDefender, retryPartner, menace) else retryPartner
                        match.reply(otherDefender, partnerSubmit, submit)
                    }

                    fun nextCombatQuestion(): Pair<Int, GREToClientMessage> {
                        repeat(16) {
                            val (seat, prompt) =
                                match.awaitGre { it.hasActionsAvailableReq() || it.hasOptionalActionMessage() || it.hasAssignDamageReq() }
                            if (!prompt.hasActionsAvailableReq()) return seat to prompt
                            match.reply(seat, prompt, performAction { actionType = ActionType.Pass })
                        }
                        error("The block did not progress to combat damage")
                    }

                    val (seat, question) = nextCombatQuestion()
                    if (partnerMoves) {
                        val assigner = question.assignDamageReq.damageAssignersList.single()
                        assertSoftly {
                            seat shouldBe 1
                            assigner.instanceId shouldBe menace
                            assigner.assignmentsList.map { it.instanceId }.toSet() shouldBe
                                setOf(
                                    block.declareBlockersReq.blockersList
                                        .single()
                                        .blockerInstanceId,
                                    partnerBlock.declareBlockersReq.blockersList
                                        .single()
                                        .blockerInstanceId,
                                )
                        }
                    } else {
                        assertSoftly {
                            seat shouldBe 2
                            question.hasOptionalActionMessage() shouldBe true
                            match.bridge.getPlayer(SeatId(3))?.life shouldBe 58
                            match.bridge
                                .getPlayer(SeatId(1))
                                ?.creaturesInPlay
                                ?.size shouldBe 1
                            match.bridge
                                .getPlayer(SeatId(2))
                                ?.creaturesInPlay
                                ?.size shouldBe 0
                        }
                    }
                }
            }
        }

        test("an AI teammate takes its own land play before the opposing team") {
            table(setOf(1)).use { match ->
                match.keepAll()
                match.playOn(3)
                val view = match.view(1)
                val permanents = view.zones.getValue(ZoneIds.BATTLEFIELD).objectInstanceIdsList
                val lands = permanents.map { view.objects.getValue(it).controllerSeatId }
                lands.containsAll(listOf(2, 3, 4)) shouldBe true

                // Isamaru comes down on the other team's first turn and attacks on its second.
                match.playOn(5)
                val states = match.greHistory(1).map { it.gameStateMessage }.filter { it.playersCount == 4 }
                val totals = states.map { state -> state.playersList.sortedBy { it.systemSeatNumber }.map { it.lifeTotal } }
                withClue(states.zip(totals).map { (state, life) -> state.turnInfo.turnNumber to life }.distinct()) {
                    totals.first { it.first() < 60 } shouldBe listOf(58, 58, 60, 60)
                }
            }
        }
    })
