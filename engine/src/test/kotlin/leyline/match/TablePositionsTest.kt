package leyline.match

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.IntegrationTag
import leyline.game.mapping.ZoneIds
import leyline.testkit.TestCardRegistry
import leyline.testkit.castingTimeOptionsResp
import leyline.testkit.clientMessage
import leyline.testkit.declareAttackersResp
import leyline.testkit.declareBlockersResp
import leyline.testkit.performAction
import leyline.testkit.selectNResp
import leyline.testkit.selectTargetsResp
import leyline.testkit.settingsMessage
import leyline.testkit.submitTargetsReq
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.ClientMessageType
import wotc.mtgo.gre.external.messaging.Messages.GREToClientMessage
import wotc.mtgo.gre.external.messaging.Messages.PlayerStatus
import wotc.mtgo.gre.external.messaging.Messages.SetSettingsReq
import wotc.mtgo.gre.external.messaging.Messages.SmartStopsSetting
import kotlin.time.Duration.Companion.seconds

/** Positions at a table of four people where several of them have to decide. */
class TablePositionsTest :
    FunSpec({
        tags(IntegrationTag)

        test("Wall of Shards can give life to different opponents for two age counters") {
            table(
                deck("49 Plains\n50 Wall of Shards"),
                deck("99 Mountain"),
                deck("99 Swamp"),
                deck("99 Forest"),
            ).use { match ->
                match.keepAll()
                val wall = grpId("Wall of Shards")
                val play = match.castUpTo(mapOf(wall to { _ -> 1 }))
                for (index in listOf(0, 0, 1)) {
                    val (seat, prompt) = match.playUntil(play) { _, req -> req.hasSelectNReq() }
                    assertSoftly {
                        seat shouldBe 1
                        prompt.selectNReq.minSel shouldBe 0
                        prompt.selectNReq.idsCount shouldBe 3
                    }
                    match.reply(seat, prompt, selectNResp(listOf(prompt.selectNReq.getIds(index))))
                }
                match.playUntil(NOTHING) { _, _ -> match.lifeTotals(1).sum() == 163 }
                assertSoftly {
                    match.lifeTotals(1).drop(1).sorted() shouldBe listOf(40, 41, 42)
                    match.permanents(1, 1, wall).size shouldBe 1
                }
            }
        }

        test("two defenders each block only the creature attacking them") {
            table(
                deck("25 Mountain\n25 Mass Hysteria\n49 Memnite"),
                deck("99 Memnite"),
                deck("99 Memnite"),
                deck("99 Memnite"),
                first = 2,
            ).use { match ->
                match.keepAll()
                val (memnite, haste) = listOf("Memnite", "Mass Hysteria").map(::grpId)
                val (attacker, attack) =
                    match.playUntil(match.castUpTo(mapOf(memnite to { if (it == 1) 2 else 1 }, haste to { 1 }))) { _, gre ->
                        gre.hasDeclareAttackersReq()
                    }
                attacker shouldBe 1
                match.blockTwoAttackers(attack)
                match.playUntil(NOTHING) { seat, _ -> match.permanents(seat, 1, memnite).isEmpty() }
                everybodySees {
                    for (viewer in EVERYBODY) {
                        withClue("as seat $viewer sees it") {
                            EVERYBODY.map { match.permanents(viewer, it, memnite).size } shouldBe listOf(0, 0, 0, 1)
                            match.lifeTotals(viewer) shouldBe listOf(40, 40, 40, 40)
                        }
                    }
                    EVERYBODY.filter { seat -> match.greHistory(seat).any { it.hasDeclareBlockersReq() } } shouldBe listOf(2, 3)
                }
            }
        }

        test("one defender disabling smart stops does not pass another defender's chance to sacrifice") {
            val defenders = deck("49 Swamp\n50 Blood Pet")
            table(
                deck("25 Mountain\n25 Mass Hysteria\n49 Memnite"),
                defenders,
                defenders,
                deck("99 Memnite"),
                first = 2,
            ).use { match ->
                match.keepAll()
                val (memnite, haste, pet) = listOf("Memnite", "Mass Hysteria", "Blood Pet").map(::grpId)
                val plays = match.castUpTo(mapOf(memnite to { if (it == 1) 2 else 1 }, haste to { 1 }, pet to { 1 }))
                val (attacker, attack) = match.playUntil(plays) { _, gre -> gre.hasDeclareAttackersReq() }
                attacker shouldBe 1
                match.sendGre(
                    2,
                    clientMessage(ClientMessageType.SetSettingsReq_097b) {
                        setSetSettingsReq(
                            SetSettingsReq.newBuilder().setSettings(
                                settingsMessage { smartStopsSetting = SmartStopsSetting.Disable_a188 },
                            ),
                        )
                    },
                )
                match.blockTwoAttackers(attack)
                val (seat, prompt) = match.playUntil(NOTHING) { _, gre -> gre.hasActionsAvailableReq() }
                val mana = prompt.actionsAvailableReq.actionsList.single { it.actionType == ActionType.ActivateMana }
                assertSoftly {
                    seat shouldBe 3
                    mana.instanceId shouldBe match.permanents(seat, seat, pet).single()
                    match.permanents(seat, 2, pet).size shouldBe 1
                }
                match.reply(seat, prompt, performAction { actionType = ActionType.Pass })
                match.playUntil(NOTHING) { viewer, _ -> match.permanents(viewer, 1, memnite).isEmpty() }
                everybodySees {
                    for (viewer in EVERYBODY) {
                        match.lifeTotals(viewer) shouldBe listOf(40, 40, 40, 40)
                    }
                }
            }
        }

        test("each player in turn order picks one of their own creatures to sacrifice") {
            val creatures = deck("50 Memnite\n49 Ornithopter")
            val caster = deck("33 Swamp\n26 Innocent Blood\n20 Memnite\n20 Ornithopter")
            table(caster, creatures, creatures, creatures, first = 2).use { match ->
                match.keepAll()
                val (memnite, ornithopter, blood) = listOf("Memnite", "Ornithopter", "Innocent Blood").map(::grpId)
                val one = { _: Int -> 1 }
                val setUp = match.castUpTo(mapOf(memnite to one, ornithopter to one))
                val kinds = listOf(memnite, ornithopter)
                val everybodyHasBoth = { EVERYBODY.all { seat -> kinds.all { match.permanents(1, seat, it).size == 1 } } }
                val castBlood = { player: Int, actions: List<Action> ->
                    actions.firstOrNull { player == 1 && it.grpId == blood && it.isCast() && everybodyHasBoth() }
                }
                val sacrificed = mapOf(1 to memnite, 2 to ornithopter, 3 to memnite, 4 to ornithopter)
                val asked = mutableListOf<Int>()
                repeat(4) {
                    val (seat, choice) =
                        match.playUntil({ player, actions -> setUp(player, actions) ?: castBlood(player, actions) }) { _, gre ->
                            gre.hasSelectNReq()
                        }
                    asked += seat
                    withClue("seat $seat chooses among its own creatures") {
                        val own = kinds.flatMap { match.permanents(seat, seat, it) }
                        own.size shouldBe 2
                        choice.selectNReq.idsList.toSet() shouldBe own.toSet()
                    }
                    match.reply(seat, choice, selectNResp(match.permanents(seat, seat, sacrificed.getValue(seat))))
                }
                asked shouldBe EVERYBODY
                match.playUntil(NOTHING) { _, gre -> gre.hasActionsAvailableReq() }
                everybodySees {
                    for (viewer in EVERYBODY) {
                        withClue("as seat $viewer sees it") {
                            for ((owner, gone) in sacrificed) {
                                kinds.filter { match.permanents(viewer, owner, it).isEmpty() } shouldBe listOf(gone)
                            }
                        }
                    }
                }
            }
        }

        test("each player votes for themselves in turn order") {
            val voter = deck("33 Swamp\n33 Mana Crypt\n33 Tyrant's Choice")
            table(voter, deck("99 Memnite"), deck("99 Memnite"), deck("99 Memnite"), first = 2).use { match ->
                match.keepAll()
                val (memnite, crypt, spell) = listOf("Memnite", "Mana Crypt", "Tyrant's Choice").map(::grpId)
                val setUp = match.castUpTo(mapOf(memnite to { _ -> 1 }, crypt to { _ -> 1 }))
                val asked = mutableListOf<Int>()
                repeat(4) {
                    val (seat, vote) =
                        match.playUntil({ player, actions ->
                            setUp(player, actions) ?: actions.firstOrNull { it.grpId == spell && it.isCast() }
                        }) { _, gre -> gre.hasCastingTimeOptionsReq() }
                    asked += seat
                    val options =
                        vote.castingTimeOptionsReq
                            .getCastingTimeOptionReq(0)
                            .modalReq.modalOptionsList
                            .map { it.grpId }
                    options.size shouldBe 2
                    // Three votes for death against one for torture.
                    match.reply(seat, vote, castingTimeOptionsResp(listOf(options[if (seat == 4) 1 else 0])))
                }
                asked shouldBe EVERYBODY
                match.playUntil(NOTHING) { _, gre -> gre.hasActionsAvailableReq() }
                everybodySees {
                    for (viewer in EVERYBODY) {
                        withClue("as seat $viewer sees it") {
                            (2..4).map { match.permanents(viewer, it, memnite).size } shouldBe listOf(0, 0, 0)
                            match.lifeTotals(viewer) shouldBe listOf(40, 40, 40, 40)
                        }
                    }
                }
            }
        }

        test("a person who takes another's turn gets their questions and alone sees their hand") {
            controlledTurn { match, question ->
                val land = question.actionsAvailableReq.actionsList.first { it.actionType == ActionType.Play_add3 }
                match.reply(1, question, performAction(land))

                val laterAsked = mutableSetOf<Int>()
                match.playUntil(NOTHING) { seat, _ ->
                    if (match.activePlayer(seat) == 3) laterAsked += seat
                    match.activePlayer(seat) == 4
                }
                (3 in laterAsked) shouldBe false
                everybodySees {
                    EVERYBODY.map { match.permanents(it, 3, SWAMP).size } shouldBe listOf(1, 1, 1, 1)
                    withClue("control ends with the turn") { match.handOfSeat3(viewer = 1) shouldBe listOf(0) }
                    match.handOfSeat3(viewer = 3) shouldBe listOf(SWAMP)
                }
                val (next, _) = match.playUntil(NOTHING) { seat, _ -> match.activePlayer(seat) == 3 }
                withClue("seat 3 decides its next turn itself") { next shouldBe 3 }
            }
        }

        test("a player whose controller leaves decides the rest of that turn") {
            controlledTurn { match, _ ->
                match.concede(1)
                val (asked, question) = match.playUntil(NOTHING) { _, _ -> true }
                asked shouldBe 3
                match.activePlayer(3) shouldBe 3
                everybodySees {
                    withClue("the leaver no longer sees the hand") { match.handOfSeat3(viewer = 1) shouldBe listOf(0) }
                    match.handOfSeat3(viewer = 3) shouldBe listOf(SWAMP)
                }
                val land = question.actionsAvailableReq.actionsList.first { it.actionType == ActionType.Play_add3 }
                match.reply(3, question, performAction(land))
                match.shouldGoOnWithout(1, nextTurns = listOf(4, 2, 3))
                match.permanents(2, 3, SWAMP).size shouldBe 1
            }
        }

        test("the turn of a controlled player who leaves goes on without them") {
            controlledTurn { match, _ ->
                match.concede(3)
                match.shouldGoOnWithout(3, nextTurns = listOf(4, 1, 2, 4))
                withClue("the controller no longer sees the hand") {
                    match
                        .view(1)
                        .objects.values
                        .filter { it.ownerSeatId == 3 && it.zoneId == ZoneIds.handOf(3) } shouldBe emptyList()
                }
            }
        }

        test("a controller who leaves while choosing the controlled player's discard holds nobody up") {
            controlledTurn { match, _ ->
                val (asked, _) = match.playUntil(NOTHING) { _, gre -> gre.hasSelectNReq() }
                asked shouldBe 1
                match.activePlayer(1) shouldBe 3
                match.concede(1)
                match.shouldGoOnWithout(1, nextTurns = listOf(4, 2, 3))
                everybodySees {
                    match.handOfSeat3(viewer = 1) shouldBe listOf(0)
                    match.handOfSeat3(viewer = 3) shouldBe listOf(SWAMP)
                }
            }
        }

        test("a controlled player who leaves during their discard is gone once it is chosen") {
            controlledTurn { match, _ ->
                val (asked, discard) = match.playUntil(NOTHING) { _, gre -> gre.hasSelectNReq() }
                asked shouldBe 1
                match.activePlayer(1) shouldBe 3
                match.concede(3)
                match.reply(1, discard, selectNResp(discard.selectNReq.idsList.take(discard.selectNReq.minSel)))
                match.shouldGoOnWithout(3, nextTurns = listOf(4, 1, 2, 4))
            }
        }
    }) {
    private companion object {
        val EVERYBODY = listOf(1, 2, 3, 4)
        val NOTHING: (Int, List<Action>) -> Action? = { _, _ -> null }

        fun HumanMatchFixture.blockTwoAttackers(attack: GREToClientMessage) {
            val (first, second) = attack.declareAttackersReq.attackersList.map { it.attackerInstanceId }
            val targets = mapOf(first to 2, second to 3)
            val recipients =
                targets.mapValues { (id, seat) ->
                    attack.declareAttackersReq.attackersList
                        .single { it.attackerInstanceId == id }
                        .legalDamageRecipientsList
                        .single { it.playerSystemSeatId == seat }
                }
            reply(1, attack, declareAttackersResp(targets.keys.toList(), damageRecipients = recipients))
            val (_, echo) = awaitGre(1) { it.hasDeclareAttackersReq() }
            reply(1, echo, clientMessage(ClientMessageType.SubmitAttackersReq))

            for ((attackerId, defender) in targets) {
                val (asked, block) = playUntil(NOTHING) { _, gre -> gre.hasDeclareBlockersReq() }
                asked shouldBe defender
                val blocker = block.declareBlockersReq.blockersList.single()
                blocker.attackerInstanceIdsList shouldBe listOf(attackerId)
                view(defender)
                    .objects
                    .getValue(blocker.blockerInstanceId)
                    .controllerSeatId shouldBe defender
                reply(asked, block, declareBlockersResp(mapOf(blocker.blockerInstanceId to attackerId)))
                val (_, chosen) = awaitGre(defender) { it.hasDeclareBlockersReq() }
                reply(asked, chosen, clientMessage(ClientMessageType.SubmitBlockersReq))
            }
        }

        fun deck(cards: String) = "[Commander]\n1 Ghalta, Primal Hunger\n[Deck]\n$cards"

        fun table(
            vararg decks: String,
            first: Int = 1,
        ) = HumanMatchFixture(
            decks[0],
            decks[1],
            variant = "commander",
            dieRollWinner = first,
            moreDecks = decks.drop(2),
            people = EVERYBODY.toSet(),
        )

        fun grpId(name: String) = checkNotNull(TestCardRegistry.repo.findGrpIdByName(name)) { name }

        val SWAMP by lazy { grpId("Swamp") }

        /** Seat 1 takes the turn of seat 3 with Mindslaver; [play] starts at the first question of that turn. */
        suspend fun controlledTurn(play: suspend (HumanMatchFixture, GREToClientMessage) -> Unit) {
            table(deck("19 Mindslaver\n80 Mana Crypt"), deck("99 Mountain"), deck("99 Swamp"), deck("99 Plains")).use { match ->
                match.keepAll()
                val (slaver, crypt) = listOf("Mindslaver", "Mana Crypt").map(::grpId)
                val setUp = match.castUpTo(mapOf(crypt to { seat -> if (seat == 1) 5 else 0 }, slaver to { _ -> 1 }))
                val (_, target) =
                    match.playUntil({ seat, actions ->
                        setUp(seat, actions)
                            ?: actions.firstOrNull { seat == 1 && it.actionType == ActionType.Activate_add3 && it.grpId == slaver }
                    }) { _, gre -> gre.hasSelectTargetsReq() }
                match.reply(1, target, selectTargetsResp(listOf(3)))
                val (_, chosen) = match.awaitGre(1) { it.hasSelectTargetsReq() }
                match.reply(1, chosen, submitTargetsReq())
                match.playUntil(NOTHING) { seat, _ -> match.activePlayer(seat) == 2 }
                everybodySees {
                    match.activePlayer(1) shouldBe 2
                    withClue("control starts with the turn") { match.handOfSeat3(viewer = 1) shouldBe listOf(0) }
                }
                val (asked, question) = match.playUntil(NOTHING) { seat, _ -> match.activePlayer(seat) == 3 }
                asked shouldBe 1
                everybodySees {
                    EVERYBODY.map { match.activePlayer(it) } shouldBe listOf(3, 3, 3, 3)
                    withClue("seats 1 and 3 see the hand, seats 2 and 4 do not") {
                        EVERYBODY.map { match.handOfSeat3(it) } shouldBe listOf(SWAMP, 0, SWAMP, 0).map(::listOf)
                    }
                }
                play(match, question)
            }
        }

        /** The kinds of card [viewer] sees in the hand of seat 3, 0 for a hidden one. */
        fun HumanMatchFixture.handOfSeat3(viewer: Int): List<Int> =
            view(viewer).let { view ->
                view.zones
                    .getValue(ZoneIds.handOf(3))
                    .objectInstanceIdsList
                    .map { view.objects[it]?.grpId ?: 0 }
                    .distinct()
            }

        fun HumanMatchFixture.activePlayer(viewer: Int) = view(viewer).turnInfo?.activePlayer

        /** The turns of [nextTurns] follow, each decided by its own player; [leaver] is asked nothing, and nobody decides for them. */
        suspend fun HumanMatchFixture.shouldGoOnWithout(
            leaver: Int,
            nextTurns: List<Int>,
        ) {
            for (player in nextTurns) {
                playUntil(NOTHING) { seat, gre ->
                    withClue("asked in the turn of seat ${activePlayer(seat)}") { seat shouldNotBe leaver }
                    if (activePlayer(seat) == leaver) {
                        withClue("in the leaver's turn seat $seat only gets priority, with its own cards") {
                            gre.hasActionsAvailableReq() shouldBe true
                            gre.actionsAvailableReq.actionsList
                                .mapNotNull { view(seat).objects[it.instanceId]?.ownerSeatId }
                                .filter { it != seat } shouldBe emptyList()
                        }
                    }
                    activePlayer(seat) == player && seat == player
                }
            }
            everybodySees {
                for (viewer in EVERYBODY - leaver) {
                    withClue("as seat $viewer sees it") {
                        view(viewer).players.getValue(leaver).status shouldBe PlayerStatus.Removed_a1c6
                    }
                }
                completedOutcomes() shouldBe emptyMap()
            }
        }

        fun Action.isCast() = actionType == ActionType.Cast

        /** Permanents of [grpId] that [owner] controls, as [viewer] sees the battlefield. */
        fun HumanMatchFixture.permanents(
            viewer: Int,
            owner: Int,
            grpId: Int,
        ): List<Int> = inZone(viewer, grpId, ZoneIds.BATTLEFIELD).filter { view(viewer).objects[it]?.controllerSeatId == owner }

        /** Life of seats 1 to 4, as [viewer] sees it. */
        fun HumanMatchFixture.lifeTotals(viewer: Int): List<Int> =
            view(viewer)
                .players
                .toSortedMap()
                .values
                .map { it.lifeTotal }

        /** Plays a land, then casts each card until its player controls the wanted number. */
        fun HumanMatchFixture.castUpTo(wanted: Map<Int, (Int) -> Int>): (Int, List<Action>) -> Action? =
            { seat, actions ->
                actions.firstOrNull { it.actionType == ActionType.Play_add3 }
                    ?: actions.firstOrNull { action ->
                        action.isCast() && wanted[action.grpId]?.let { permanents(seat, seat, action.grpId).size < it(seat) } == true
                    }
            }

        /** Each seat receives its states on its own, so a statement about several seats may need a moment to hold. */
        suspend fun everybodySees(statement: () -> Unit) = eventually(5.seconds) { assertSoftly { statement() } }
    }
}
