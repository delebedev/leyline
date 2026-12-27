package leyline.match

import forge.ai.PlayerControllerAi
import forge.card.mana.ManaCost
import forge.game.player.Player
import forge.game.spellability.AbilityStatic
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.IntegrationTag
import leyline.bridge.bootstrap.GameBootstrap
import leyline.bridge.types.SeatId
import leyline.game.mapping.ZoneIds.BATTLEFIELD
import leyline.game.mapping.ZoneIds.STACK
import leyline.game.mapping.ZoneIds.graveyardOf
import leyline.testkit.TestCardRegistry
import leyline.testkit.clientMessage
import leyline.testkit.performAction
import leyline.tooling.simclient.isSimPrompt
import wotc.mtgo.gre.external.messaging.Messages.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.seconds

private const val HOST = 1
private const val GUEST = 2

/** One player leaving a Commander game of three people and an AI, at every kind of question the engine can be waiting on. */
class LeavingATableTest :
    FunSpec({
        tags(IntegrationTag)

        beforeSpec {
            GameBootstrap.initializeCardDatabase(quiet = true)
            TestCardRegistry.ensureRegistered()
        }

        data class Moment(
            val seat: Int,
            val name: String,
            val cards: String = "",
            val land: String = "Mountain",
            val othersCards: String = "",
            val asks: (GREToClientMessage) -> Boolean,
        ) {
            /** The spell being cast, for a question about a cast. */
            val spell get() = cards.lines().last()

            val person get() = if (seat == HOST) "the host" else "a guest"
            val otherSeat get() = if (seat == HOST) GUEST else HOST

            fun table() =
                if (seat == GUEST) {
                    LeavingTable(land, cards, hostCards = othersCards)
                } else {
                    LeavingTable("Forest", othersCards, land, cards)
                }
        }

        fun castingOption(kind: (CastingTimeOptionReq) -> Boolean): (GREToClientMessage) -> Boolean =
            { gre -> gre.castingTimeOptionsReq.castingTimeOptionReqList.any(kind) }

        // Sample both seats in each kind of wait, rather than replaying every question twice.
        // Leaving with a question open and answering it after someone else leaves take different paths.
        // The first three stay open over the priority window the cast was chosen in; the engine asks the others itself.
        val castChoices =
            listOf(
                Moment(
                    HOST,
                    "choosing whether to kick",
                    "Goblin Bushwhacker",
                    asks = castingOption { it.castingTimeOptionType == CastingTimeOptionType.Kicker },
                ),
                Moment(GUEST, "choosing how to pay a mana symbol", "Gut Shot", asks = castingOption { it.hasSelectManaTypeReq() }),
                Moment(
                    GUEST,
                    "choosing an additional cost",
                    "Souls of the Lost",
                    "Swamp",
                    asks = castingOption { it.castingTimeOptionType == CastingTimeOptionType.ChooseOrCost },
                ),
                Moment(HOST, "choosing a mode", "Goblin Piker\nAbrade", asks = castingOption { it.hasModalReq() }),
                Moment(GUEST, "choosing X", "Blaze") { it.hasNumericInputReq() },
                Moment(GUEST, "choosing targets", "Lightning Bolt") { it.hasSelectTargetsReq() },
                Moment(HOST, "paying a cost", "Walking Corpse\nVillage Rites", "Swamp") { it.hasPayCostsReq() },
            )

        val otherQuestions =
            listOf(
                Moment(GUEST, "keeping their opening hand") { it.hasMulliganReq() },
                Moment(HOST, "holding priority on their own turn") { gre ->
                    gre.actionsAvailableReq.actionsList.any { it.actionType == ActionType.Play_add3 }
                },
                Moment(GUEST, "declaring an attack a creature must join", "Valley Dasher") { it.hasDeclareAttackersReq() },
                Moment(HOST, "declaring blocks", "Goblin Piker", othersCards = "Grizzly Bears") { it.hasDeclareBlockersReq() },
                Moment(GUEST, "choosing cards while their spell resolves", "Opt", "Island") { it.hasGroupReq() },
                Moment(GUEST, "naming a card", "Pithing Needle") { it.hasStringInputReq() },
                Moment(HOST, "answering yes or no", land = "Blood Crypt") { it.hasOptionalActionMessage() },
            )

        for (moment in castChoices + otherQuestions) {
            val seat = moment.seat
            test("the others play on when ${moment.person} leaves while ${moment.name}") {
                moment.table().use { table ->
                    val asked = table.playUntil(seat, moment.asks)
                    table.match.concede(seat)
                    table.shouldGoOnWithout(seat)
                    withClue("the leaver is asked nothing more, but keeps receiving the game") {
                        val since = table.match.greHistory(seat).filter { it.msgId > asked.msgId }
                        since.filter(::isAnyQuestion).map { it.type }.shouldBeEmpty()
                        since.maxOf { it.gameStateMessage.turnInfo.turnNumber } shouldBe table.match.turn()
                    }
                }
            }
        }

        for (moment in castChoices) {
            val seat = moment.seat
            val other = if (seat == HOST) "a guest" else "the host"
            test("${moment.person} ${moment.name} finishes the cast after $other left") {
                moment.table().use { table ->
                    val leaver = moment.otherSeat
                    val asked = table.playUntil(seat, moment.asks)
                    table.match.concede(leaver)
                    table.answer(seat, asked)
                    val next = table.playUntil(seat) { it.hasActionsAvailableReq() }
                    withClue("${moment.spell} was cast") { table.wasCast(moment.spell, seat) shouldBe true }
                    table.answer(seat, next)
                    table.shouldGoOnWithout(leaver)
                }
            }
        }

        test("a player who leaves while another decides is gone before that decision is answered") {
            LeavingTable().use { table ->
                val asked = table.playUntil(1) { it.hasActionsAvailableReq() && table.activePlayer() == 1 }
                table.match.concede(GUEST)
                val (_, again) = table.match.awaitGre(1) { it.hasActionsAvailableReq() }
                assertSoftly {
                    again.msgId shouldBeGreaterThan asked.msgId
                    table.isOut(viewer = 1, seat = GUEST) shouldBe true
                }
                table.match.reply(1, again, performAction { actionType = ActionType.Pass })
                table.shouldGoOnWithout(GUEST)
            }
        }

        test("a spell on the stack leaves the game with the player who cast it") {
            LeavingTable(guestCards = "Lightning Bolt", hostLand = "Island", hostCards = "Spell Pierce").use { table ->
                table.playUntil(1) { it.hasActionsAvailableReq() && table.onStack(viewer = 1, "Lightning Bolt") }
                table.match.concede(GUEST)
                val again = table.askedAgain(1)
                table.onStack(viewer = 1, "Lightning Bolt") shouldBe false
                table.answer(1, again)
                table.shouldGoOnWithout(GUEST)
            }
        }

        test("a creature leaves the game with its owner while somebody else controls it") {
            LeavingTable(guestCards = "Goblin Piker", hostLand = "Island", hostCards = "Control Magic").use { table ->
                table.playUntil(1) { it.hasActionsAvailableReq() && 1 in table.controllersOf("Goblin Piker", viewer = 1) }
                table.inPlay("Control Magic") shouldBe 1
                table.match.concede(GUEST)
                val again = table.askedAgain(1)
                table.inPlay("Control Magic") shouldBe 0
                table.answer(1, again)
                table.shouldGoOnWithout(GUEST)
                listOf(1, GUEST, 3).flatMap { table.controllersOf("Goblin Piker", viewer = it) }.shouldBeEmpty()
            }
        }

        test("a player who leaves during another's advice is gone once that advice is done") {
            LeavingTable(hostCards = "Grizzly Bears").use { table ->
                table.playUntil(1) { table.offer(it, "Grizzly Bears") != null }
                val stillAsked = AtomicReference<Boolean>()
                table.whenConsidered { player ->
                    if (player.controller is PlayerControllerAi && stillAsked.get() == null) {
                        table.match.bridge.leaveTable(SeatId(GUEST))
                        stillAsked.set(
                            table.match.bridge
                                .actionBridge(SeatId(1))
                                .getPending() != null,
                        )
                    }
                }
                val advice = table.match.copilotProposal(1)
                val again = table.askedAgain(1)
                assertSoftly {
                    withClue("the engine waited for the advice") { stillAsked.get() shouldBe true }
                    advice.isStale shouldBe true
                    table.isOut(viewer = 1, seat = GUEST) shouldBe true
                    withClue("nobody acted for the player") { table.offer(again, "Grizzly Bears") shouldNotBe null }
                }
                table.answer(1, again)
                table.shouldGoOnWithout(GUEST)
            }
        }

        test("a question withdrawn because somebody left gets no advice while the engine works on") {
            LeavingTable(hostCards = "Grizzly Bears").use { table ->
                table.playUntil(1) { table.offer(it, "Grizzly Bears") != null }
                val engine = checkNotNull(table.match.bridge.gameLoopControllerForTest()).getEngineThread()
                val advised = CountDownLatch(1)
                table.whenConsidered { player ->
                    if (Thread.currentThread() == engine && player.controller !is PlayerControllerAi) advised.await(5, TimeUnit.SECONDS)
                }
                table.match.concede(GUEST)
                val advice = table.match.copilotProposal(1)
                advised.countDown()
                advice.isStale shouldBe true
                table.answer(1, table.askedAgain(1))
                table.shouldGoOnWithout(GUEST)
            }
        }

        test("advice that fails lets the table go on after somebody left") {
            LeavingTable().use { table ->
                val asked = table.playUntil(1) { it.hasActionsAvailableReq() }
                val question = table.match.bridge.actionBridge(SeatId(1))
                shouldThrow<IllegalStateException> {
                    question.whileAsked(asked.gameStateId) {
                        table.match.concede(GUEST)
                        error("the advice failed")
                    }
                }
                table.answer(1, table.askedAgain(1))
                table.shouldGoOnWithout(GUEST)
            }
        }

        test("a player holding priority over their own spell still holds it after somebody leaves") {
            LeavingTable(hostCards = "Grizzly Bears").use { table ->
                val asked = table.playUntil(1) { table.offer(it, "Grizzly Bears") != null }
                val cast = performAction(checkNotNull(table.offer(asked, "Grizzly Bears"))).toBuilder()
                cast.performActionRespBuilder.autoPassPriority = AutoPassPriority.No_a099
                table.match.reply(1, asked, cast.build())
                table.askedAgain(1)
                table.match.concede(GUEST)
                val again = table.askedAgain(1)
                assertSoftly {
                    table.isOut(viewer = 1, seat = GUEST) shouldBe true
                    table.onStack(viewer = 1, "Grizzly Bears") shouldBe true
                }
                table.answer(1, again)
                table.shouldGoOnWithout(GUEST)
            }
        }

        test("a player who cancels a cast after somebody left is asked again without them") {
            LeavingTable(hostLand = "Mountain", hostCards = "Goblin Bushwhacker").use { table ->
                val kicker = table.playUntil(1) { it.hasCastingTimeOptionsReq() }
                table.match.concede(GUEST)
                table.match.reply(1, kicker, clientMessage(ClientMessageType.CancelActionReq_097b))
                table.askedAgain(1)
                val again = table.askedAgain(1)
                table.isOut(viewer = 1, seat = GUEST) shouldBe true
                table.answer(1, again)
                table.shouldGoOnWithout(GUEST)
            }
        }

        test("the turn passes over a player who leaves during the cleanup step before it") {
            LeavingTable(hostLand = "Craw Wurm").use { table ->
                val discard = table.playUntil(1) { it.hasSelectNReq() }
                table.activePlayer() shouldBe 1
                table.match.concede(GUEST)
                table.answer(1, discard)
                table.shouldGoOnWithout(GUEST)
            }
        }

        test("the state before a yes or no question promises its request only to the player who is asked") {
            LeavingTable(guestLand = "Blood Crypt").use { table ->
                val question = table.playUntil(GUEST) { it.hasOptionalActionMessage() }
                eventually(5.seconds) {
                    listOf(1, 2, 3).associateWith { seat ->
                        table.match
                            .greHistory(seat)
                            .filter { it.hasGameStateMessage() && it.gameStateId == question.gameStateId }
                            .map { it.gameStateMessage.pendingMessageCount }
                    } shouldBe mapOf(1 to listOf(0), 2 to listOf(1), 3 to listOf(0))
                }
            }
        }

        test("a player who leaves just before the last opponent loses still wins") {
            val pact = "Pact of the Titan"
            val cards = "$pact\nMountain"
            LeavingTable(guestLand = "Island", hostLand = "Mountain", hostCards = cards, people = setOf(1, 2, 3, 4)).use { table ->
                table.playUntil(3) { it.hasMulliganReq() }
                table.match.concede(3)
                table.match.concede(4)
                table.shouldGoOnWithout(3, 4)
                val offered =
                    table.playUntil(1) {
                        it.hasActionsAvailableReq() && table.activePlayer() == 1 && table.inPlay("Mountain") >= 5
                    }
                table.match.reply(1, offered, performAction(checkNotNull(table.castOf(offered, pact))))
                val upkeep = table.playUntil(1) { it.hasPayCostsReq() }
                table.match.concede(GUEST)
                table.match.reply(1, upkeep, clientMessage(ClientMessageType.CancelActionReq_097b))
                table.match.awaitAllCompleted(expectedWinner = GUEST)
                table.finalResults() shouldBe table.oneResultEach(ResultReason.Game_ae0a, losingSeat = 1)
            }
        }

        test("two players who leave at once are both gone, and the last person leaving ends the match for everybody") {
            LeavingTable().use { table ->
                table.playUntil(GUEST) { it.hasActionsAvailableReq() }
                table.match.concede(GUEST)
                table.match.concede(3)
                table.shouldGoOnWithout(GUEST, 3)
                table.match.concede(1)
                table.match.awaitAllCompleted(expectedWinner = 4)
                table.finalResults() shouldBe table.oneResultEach(ResultReason.Concede, losingSeat = 1)
            }
        }

        test("a match whose people have all left ends for them while two AIs could play on") {
            LeavingTable(people = setOf(1, 2)).use { table ->
                table.playUntil(GUEST) { it.hasActionsAvailableReq() }
                table.match.concede(1)
                table.shouldGoOnWithout(1)
                table.match.concede(GUEST)
                table.match.awaitAllCompleted(expectedWinner = 0)
                table.finalResults() shouldBe table.oneResultEach(ResultReason.Concede, losingSeat = GUEST)
            }
        }

        test("the last player left at the table wins, and everybody receives that result once") {
            LeavingTable(people = setOf(1, 2, 3, 4)).use { table ->
                table.playUntil(3) { it.hasMulliganReq() }
                table.match.concede(3)
                table.shouldGoOnWithout(3)
                table.match.concede(1)
                table.match.concede(4)
                table.match.awaitAllCompleted(expectedWinner = 2)
                table.finalResults() shouldBe table.oneResultEach(ResultReason.Concede, losingSeat = 4)
                withClue("leaving a finished match changes nothing") {
                    table.match.concede(2)
                    table.finalResults() shouldBe table.oneResultEach(ResultReason.Concede, losingSeat = 4)
                }
            }
        }
    })

private fun isAnyQuestion(gre: GREToClientMessage) = isSimPrompt(gre) && !gre.hasIntermissionReq()

/** A four-seat Commander table whose people play lands, cast what they can and otherwise pass. */
private class LeavingTable(
    guestLand: String = "Mountain",
    guestCards: String = "",
    hostLand: String = "Forest",
    hostCards: String = "",
    private val people: Set<Int> = setOf(1, 2, 3),
) : AutoCloseable {
    val match =
        HumanMatchFixture(
            deck("Ghalta, Primal Hunger", hostLand, hostCards),
            deck("Etali, Primal Storm", guestLand, guestCards),
            variant = "commander",
            dieRollWinner = GUEST,
            moreDecks = listOf(landDeck("Sheoldred, Whispering One", "Swamp"), landDeck("Isamaru, Hound of Konda", "Plains")),
            people = people,
        )
    private val remaining = people.toMutableSet()

    /** Runs [action] whenever somebody works out what seat 1 can play, on the thread that does. */
    fun whenConsidered(action: (Player) -> Unit) {
        val player = checkNotNull(match.bridge.getPlayer(SeatId(1)))
        val card = player.getCardsIn(ZoneType.Hand).first()
        card.addSpellAbility(
            object : AbilityStatic(card, ManaCost.ZERO) {
                override fun canPlay(): Boolean {
                    action(player)
                    return false
                }

                override fun resolve() = error("never playable")
            },
        )
    }

    fun activePlayer(): Int =
        match
            .greHistory(1)
            .map { it.gameStateMessage.turnInfo.activePlayer }
            .lastOrNull { it != 0 } ?: 0

    fun onStack(
        viewer: Int,
        card: String,
    ) = match.inZone(viewer, checkNotNull(TestCardRegistry.repo.findGrpIdByName(card)), STACK).isNotEmpty()

    fun inPlay(card: String) = match.inZone(1, checkNotNull(TestCardRegistry.repo.findGrpIdByName(card)), BATTLEFIELD).size

    /** Whether [seat] has cast [card]: it waits on the stack or has resolved. */
    fun wasCast(
        card: String,
        seat: Int,
    ): Boolean {
        val grpId = checkNotNull(TestCardRegistry.repo.findGrpIdByName(card))
        return listOf(STACK, BATTLEFIELD, graveyardOf(seat)).any { match.inZone(seat, grpId, it).isNotEmpty() }
    }

    /** Who [viewer] sees controlling each [card] on the battlefield. */
    fun controllersOf(
        card: String,
        viewer: Int,
    ): List<Int> {
        val shown = match.greHistory(viewer).flatMap { it.gameStateMessage.gameObjectsList }.associateBy { it.instanceId }
        return match
            .inZone(viewer, checkNotNull(TestCardRegistry.repo.findGrpIdByName(card)), BATTLEFIELD)
            .map { shown.getValue(it).controllerSeatId }
    }

    fun isOut(
        viewer: Int,
        seat: Int,
    ) = match.greHistory(viewer).any { gre ->
        gre.gameStateMessage.playersList.any { it.systemSeatNumber == seat && it.status == PlayerStatus.Removed_a1c6 }
    }

    /** Plays for everybody until [seat] is asked something that satisfies [moment], and leaves that question open. */
    fun playUntil(
        seat: Int,
        moment: (GREToClientMessage) -> Boolean,
    ): GREToClientMessage {
        repeat(200) {
            val (asked, question) = match.awaitGre(predicate = ::isAnyQuestion)
            if (asked == seat && moment(question)) return question
            answer(asked, question)
        }
        error("Seat $seat was never asked the expected question")
    }

    /** The people still playing see every one of [leavers] gone and reach the turn after next. */
    fun shouldGoOnWithout(vararg leavers: Int) {
        remaining -= leavers.toSet()
        val until = match.turn() + 2
        var questionsLeft = 200
        while (match.turn() < until && questionsLeft-- > 0) {
            val (asked, question) = match.awaitGre(predicate = ::isAnyQuestion)
            if (asked in remaining) answer(asked, question)
        }
        assertSoftly {
            withClue("turn reached") { match.turn() shouldBeGreaterThanOrEqual until }
            match.completedOutcomes() shouldBe emptyMap()
            for (viewer in remaining) {
                withClue("seat $viewer sees $leavers out") { leavers.all { isOut(viewer, it) } shouldBe true }
            }
        }
    }

    /** The next priority question to [seat]. */
    fun askedAgain(seat: Int): GREToClientMessage = match.awaitGre(seat) { it.hasActionsAvailableReq() }.second

    /** The cast of [card] that [question] offers. */
    fun castOf(
        question: GREToClientMessage,
        card: String,
    ): Action? =
        question.actionsAvailableReq.actionsList.firstOrNull {
            it.actionType == ActionType.Cast && it.grpId == TestCardRegistry.repo.findGrpIdByName(card)
        }

    /** The cast of [card] that [question] offers and the player's lands can pay for. */
    fun offer(
        question: GREToClientMessage,
        card: String,
    ): Action? = castOf(question, card)?.takeIf { it.hasAutoTapSolution() }

    /** What [finalResults] is when every person received one result. */
    fun oneResultEach(
        reason: ResultReason,
        losingSeat: Int,
    ) = people.associateWith { listOf(reason) to listOf(losingSeat) }

    /** Per person, the reason of every match completion they received and every losing seat a final state named. */
    fun finalResults(): Map<Int, Pair<List<ResultReason>, List<Int>>> =
        people.associateWith { seat ->
            val losers =
                match
                    .greHistory(seat)
                    .map { it.gameStateMessage }
                    .filter { it.gameInfo.stage == GameStage.GameOver }
                    .flatMap { it.teamsList }
                    .filter { it.status == TeamStatus.PendingLoss_a458 }
                    .map { it.id }
            match.results(seat).map { it.reason } to losers
        }

    fun answer(
        seat: Int,
        question: GREToClientMessage,
    ) {
        when {
            question.hasMulliganReq() -> match.reply(seat, question, keepHand())
            question.hasDeclareAttackersReq() -> {
                match.reply(
                    seat,
                    question,
                    clientMessage(ClientMessageType.DeclareAttackersResp_097b) {
                        declareAttackersResp =
                            DeclareAttackersResp
                                .newBuilder()
                                .setAutoDeclare(true)
                                .setAutoDeclareDamageRecipient(
                                    DamageRecipient
                                        .newBuilder()
                                        .setType(DamageRecType.Player_a0e5)
                                        .setPlayerSystemSeatId(if (seat == GUEST) 1 else GUEST),
                                ).build()
                    },
                )
                val (_, echo) = match.awaitGre(seat) { it.hasDeclareAttackersReq() }
                match.reply(seat, echo, clientMessage(ClientMessageType.SubmitAttackersReq))
            }
            question.hasDeclareBlockersReq() -> match.reply(seat, question, clientMessage(ClientMessageType.SubmitBlockersReq))
            question.hasActionsAvailableReq() -> {
                val actions = question.actionsAvailableReq.actionsList
                val action =
                    actions.firstOrNull { it.actionType == ActionType.Play_add3 }
                        ?: actions.lastOrNull { it.actionType == ActionType.Cast && it.hasAutoTapSolution() }
                match.reply(seat, question, action?.let(::performAction) ?: performAction { actionType = ActionType.Pass })
            }
            else -> match.takeAdvice(seat)
        }
    }

    override fun close() = match.close()

    private companion object {
        fun deck(
            commander: String,
            land: String,
            cards: String,
        ): String {
            val names = cards.lines().filter { it.isNotBlank() }
            if (names.isEmpty()) return landDeck(commander, land)
            return names.joinToString("\n", "[Commander]\n1 $commander\n[Deck]\n39 $land\n") { "${60 / names.size} $it" }
        }
    }
}
