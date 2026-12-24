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

private const val LEAVER = 2

/** One player leaving a Commander game of three people and an AI, at every kind of question the engine can be waiting on. */
class LeavingATableTest :
    FunSpec({
        tags(IntegrationTag)

        beforeSpec {
            GameBootstrap.initializeCardDatabase(quiet = true)
            TestCardRegistry.ensureRegistered()
        }

        data class Moment(
            val name: String,
            val cards: String = "",
            val land: String = "Mountain",
            val othersCards: String = "",
            val asks: (GREToClientMessage) -> Boolean,
        ) {
            /** The spell being cast, for a question about a cast. */
            val spell get() = cards.lines().last()

            /** A table whose [asked] seat, the host's or a guest's, will meet this question. */
            fun table(asked: Int) =
                if (asked == LEAVER) {
                    LeavingTable(land, cards, hostCards = othersCards)
                } else {
                    LeavingTable("Forest", othersCards, land, cards)
                }
        }

        fun castingOption(kind: (CastingTimeOptionReq) -> Boolean): (GREToClientMessage) -> Boolean =
            { gre -> gre.castingTimeOptionsReq.castingTimeOptionReqList.any(kind) }

        // The first three stay open over the priority window the cast was chosen in; the engine asks the others itself.
        val castChoices =
            listOf(
                Moment(
                    "choosing whether to kick",
                    "Goblin Bushwhacker",
                    asks = castingOption { it.castingTimeOptionType == CastingTimeOptionType.Kicker },
                ),
                Moment("choosing how to pay a mana symbol", "Gut Shot", asks = castingOption { it.hasSelectManaTypeReq() }),
                Moment(
                    "choosing an additional cost",
                    "Souls of the Lost",
                    "Swamp",
                    asks = castingOption { it.castingTimeOptionType == CastingTimeOptionType.ChooseOrCost },
                ),
                Moment("choosing a mode", "Goblin Piker\nAbrade", asks = castingOption { it.hasModalReq() }),
                Moment("choosing X", "Blaze") { it.hasNumericInputReq() },
                Moment("choosing targets", "Lightning Bolt") { it.hasSelectTargetsReq() },
                Moment("paying a cost", "Walking Corpse\nVillage Rites", "Swamp") { it.hasPayCostsReq() },
            )

        val otherQuestions =
            listOf(
                Moment("keeping their opening hand") { it.hasMulliganReq() },
                Moment("holding priority on their own turn") { gre ->
                    gre.actionsAvailableReq.actionsList.any { it.actionType == ActionType.Play_add3 }
                },
                Moment("declaring an attack a creature must join", "Valley Dasher") { it.hasDeclareAttackersReq() },
                Moment("declaring blocks", "Goblin Piker", othersCards = "Grizzly Bears") { it.hasDeclareBlockersReq() },
                Moment("choosing cards while their spell resolves", "Opt", "Island") { it.hasGroupReq() },
                Moment("naming a card", "Pithing Needle") { it.hasStringInputReq() },
                Moment("answering yes or no", land = "Blood Crypt") { it.hasOptionalActionMessage() },
            )

        for (seat in listOf(1, LEAVER)) {
            val person = if (seat == 1) "the host" else "a guest"
            for (moment in castChoices + otherQuestions) {
                test("the others play on when $person leaves while ${moment.name}") {
                    moment.table(seat).use { table ->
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
        }

        for (seat in listOf(1, LEAVER)) {
            val (person, other) = if (seat == 1) "the host" to "a guest" else "a guest" to "the host"
            for (moment in castChoices) {
                test("$person ${moment.name} finishes the cast after $other left") {
                    moment.table(seat).use { table ->
                        val leaver = LEAVER + 1 - seat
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
        }

        test("a player who leaves while another decides is gone before that decision is answered") {
            LeavingTable().use { table ->
                val asked = table.playUntil(1) { it.hasActionsAvailableReq() && table.activePlayer() == 1 }
                table.match.concede(LEAVER)
                val (_, again) = table.match.awaitGre(1) { it.hasActionsAvailableReq() }
                assertSoftly {
                    again.msgId shouldBeGreaterThan asked.msgId
                    table.isOut(viewer = 1, seat = LEAVER) shouldBe true
                }
                table.match.reply(1, again, performAction { actionType = ActionType.Pass })
                table.shouldGoOnWithout(LEAVER)
            }
        }

        test("a spell on the stack leaves the game with the player who cast it") {
            LeavingTable(leaverCards = "Lightning Bolt", hostLand = "Island", hostCards = "Spell Pierce").use { table ->
                table.playUntil(1) { it.hasActionsAvailableReq() && table.onStack(viewer = 1, "Lightning Bolt") }
                table.match.concede(LEAVER)
                val again = table.askedAgain(1)
                table.onStack(viewer = 1, "Lightning Bolt") shouldBe false
                table.answer(1, again)
                table.shouldGoOnWithout(LEAVER)
            }
        }

        test("a creature leaves the game with its owner while somebody else controls it") {
            LeavingTable(leaverCards = "Goblin Piker", hostLand = "Island", hostCards = "Control Magic").use { table ->
                table.playUntil(1) { it.hasActionsAvailableReq() && 1 in table.controllersOf("Goblin Piker", viewer = 1) }
                table.inPlay("Control Magic") shouldBe 1
                table.match.concede(LEAVER)
                val again = table.askedAgain(1)
                table.inPlay("Control Magic") shouldBe 0
                table.answer(1, again)
                table.shouldGoOnWithout(LEAVER)
                listOf(1, LEAVER, 3).flatMap { table.controllersOf("Goblin Piker", viewer = it) }.shouldBeEmpty()
            }
        }

        test("a player who leaves during another's advice is gone once that advice is done") {
            LeavingTable(hostCards = "Grizzly Bears").use { table ->
                table.playUntil(1) { table.offer(it, "Grizzly Bears") != null }
                val stillAsked = AtomicReference<Boolean>()
                table.whenConsidered { player ->
                    if (player.controller is PlayerControllerAi && stillAsked.get() == null) {
                        table.match.bridge.leaveTable(SeatId(LEAVER))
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
                    table.isOut(viewer = 1, seat = LEAVER) shouldBe true
                    withClue("nobody acted for the player") { table.offer(again, "Grizzly Bears") shouldNotBe null }
                }
                table.answer(1, again)
                table.shouldGoOnWithout(LEAVER)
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
                table.match.concede(LEAVER)
                val advice = table.match.copilotProposal(1)
                advised.countDown()
                advice.isStale shouldBe true
                table.answer(1, table.askedAgain(1))
                table.shouldGoOnWithout(LEAVER)
            }
        }

        test("advice that fails lets the table go on after somebody left") {
            LeavingTable().use { table ->
                val asked = table.playUntil(1) { it.hasActionsAvailableReq() }
                val question = table.match.bridge.actionBridge(SeatId(1))
                shouldThrow<IllegalStateException> {
                    question.whileAsked(asked.gameStateId) {
                        table.match.concede(LEAVER)
                        error("the advice failed")
                    }
                }
                table.answer(1, table.askedAgain(1))
                table.shouldGoOnWithout(LEAVER)
            }
        }

        test("a player holding priority over their own spell still holds it after somebody leaves") {
            LeavingTable(hostCards = "Grizzly Bears").use { table ->
                val asked = table.playUntil(1) { table.offer(it, "Grizzly Bears") != null }
                val cast = performAction(checkNotNull(table.offer(asked, "Grizzly Bears"))).toBuilder()
                cast.performActionRespBuilder.autoPassPriority = AutoPassPriority.No_a099
                table.match.reply(1, asked, cast.build())
                table.askedAgain(1)
                table.match.concede(LEAVER)
                val again = table.askedAgain(1)
                assertSoftly {
                    table.isOut(viewer = 1, seat = LEAVER) shouldBe true
                    table.onStack(viewer = 1, "Grizzly Bears") shouldBe true
                }
                table.answer(1, again)
                table.shouldGoOnWithout(LEAVER)
            }
        }

        test("a player who cancels a cast after somebody left is asked again without them") {
            LeavingTable(hostLand = "Mountain", hostCards = "Goblin Bushwhacker").use { table ->
                val kicker = table.playUntil(1) { it.hasCastingTimeOptionsReq() }
                table.match.concede(LEAVER)
                table.match.reply(1, kicker, clientMessage(ClientMessageType.CancelActionReq_097b))
                table.askedAgain(1)
                val again = table.askedAgain(1)
                table.isOut(viewer = 1, seat = LEAVER) shouldBe true
                table.answer(1, again)
                table.shouldGoOnWithout(LEAVER)
            }
        }

        test("the turn passes over a player who leaves during the cleanup step before it") {
            LeavingTable(hostLand = "Craw Wurm").use { table ->
                val discard = table.playUntil(1) { it.hasSelectNReq() }
                table.activePlayer() shouldBe 1
                table.match.concede(LEAVER)
                table.answer(1, discard)
                table.shouldGoOnWithout(LEAVER)
            }
        }

        test("the state before a yes or no question promises its request only to the player who is asked") {
            LeavingTable(leaverLand = "Blood Crypt").use { table ->
                val question = table.playUntil(LEAVER) { it.hasOptionalActionMessage() }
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
            LeavingTable(leaverLand = "Island", hostLand = "Mountain", hostCards = cards, people = setOf(1, 2, 3, 4)).use { table ->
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
                table.match.concede(LEAVER)
                table.match.reply(1, upkeep, clientMessage(ClientMessageType.CancelActionReq_097b))
                table.match.awaitAllCompleted(expectedWinner = LEAVER)
                table.finalResults() shouldBe table.oneResultEach(ResultReason.Game_ae0a, losingSeat = 1)
            }
        }

        test("two players who leave at once are both gone, and the last person leaving ends the match for everybody") {
            LeavingTable().use { table ->
                table.playUntil(LEAVER) { it.hasActionsAvailableReq() }
                table.match.concede(LEAVER)
                table.match.concede(3)
                table.shouldGoOnWithout(LEAVER, 3)
                table.match.concede(1)
                table.match.awaitAllCompleted(expectedWinner = 4)
                table.finalResults() shouldBe table.oneResultEach(ResultReason.Concede, losingSeat = 1)
            }
        }

        test("a match whose people have all left ends for them while two AIs could play on") {
            LeavingTable(people = setOf(1, 2)).use { table ->
                table.playUntil(LEAVER) { it.hasActionsAvailableReq() }
                table.match.concede(1)
                table.shouldGoOnWithout(1)
                table.match.concede(LEAVER)
                table.match.awaitAllCompleted(expectedWinner = 0)
                table.finalResults() shouldBe table.oneResultEach(ResultReason.Concede, losingSeat = LEAVER)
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
    leaverLand: String = "Mountain",
    leaverCards: String = "",
    hostLand: String = "Forest",
    hostCards: String = "",
    private val people: Set<Int> = setOf(1, 2, 3),
) : AutoCloseable {
    val match =
        HumanMatchFixture(
            deck("Ghalta, Primal Hunger", hostLand, hostCards),
            deck("Etali, Primal Storm", leaverLand, leaverCards),
            variant = "commander",
            dieRollWinner = LEAVER,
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
        repeat(200) {
            if (match.turn() >= until) return@repeat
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
                                        .setPlayerSystemSeatId(if (seat == LEAVER) 1 else LEAVER),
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
