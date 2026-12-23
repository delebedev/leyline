package leyline.match

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import leyline.IntegrationTag
import leyline.bridge.bootstrap.GameBootstrap
import leyline.game.mapping.ZoneIds.STACK
import leyline.testkit.TestCardRegistry
import leyline.testkit.clientMessage
import leyline.testkit.performAction
import wotc.mtgo.gre.external.messaging.Messages.*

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
            val hostCards: String = "",
            val hostLand: String = "Forest",
            val leaves: LeavingTable.(GREToClientMessage) -> Boolean,
        )

        listOf(
            Moment("keeping their opening hand") { it.hasMulliganReq() },
            Moment("holding priority on their own turn") { it.hasActionsAvailableReq() && activePlayer() == LEAVER },
            Moment("choosing targets", "Lightning Bolt") { it.hasSelectTargetsReq() },
            Moment("paying a cost", "Walking Corpse\nVillage Rites", "Swamp") { it.hasPayCostsReq() },
            Moment("declaring an attack a creature must join", "Valley Dasher") { it.hasDeclareAttackersReq() },
            Moment("declaring blocks", "Goblin Piker", hostCards = "Grizzly Bears") { it.hasDeclareBlockersReq() },
            Moment("choosing cards while their spell resolves", "Opt", "Island") { it.hasGroupReq() },
            Moment("naming a card", "Pithing Needle") { it.hasStringInputReq() },
            Moment("answering yes or no", land = "Blood Crypt") { it.hasOptionalActionMessage() },
        ).forEach { moment ->
            test("the others play on when a player leaves while ${moment.name}") {
                LeavingTable(moment.land, moment.cards, moment.hostLand, moment.hostCards).use { table ->
                    val asked = table.playUntil(LEAVER) { moment.leaves(table, it) }
                    table.match.concede(LEAVER)
                    table.shouldGoOnWithout(LEAVER)
                    withClue("the leaver is asked nothing more, but keeps receiving the game") {
                        val since = table.match.greHistory(LEAVER).filter { it.msgId > asked.msgId }
                        since.filter(::isAnyQuestion).map { it.type }.shouldBeEmpty()
                        since.maxOf { it.gameStateMessage.turnInfo.turnNumber } shouldBe table.match.turn()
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
                table.playUntil(1) { it.hasActionsAvailableReq() && table.onStack("Lightning Bolt") }
                table.match.concede(LEAVER)
                table.shouldGoOnWithout(LEAVER)
                table.onStack("Lightning Bolt") shouldBe false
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
                table.finalResults() shouldBe table.everybody(ResultReason.Concede to 1)
            }
        }

        test("a match whose people have all left ends for them while two AIs could play on") {
            LeavingTable(people = setOf(1, 2)).use { table ->
                table.playUntil(LEAVER) { it.hasActionsAvailableReq() }
                table.match.concede(1)
                table.shouldGoOnWithout(1)
                table.match.concede(LEAVER)
                table.match.awaitAllCompleted(expectedWinner = 0)
                table.finalResults() shouldBe table.everybody(ResultReason.Concede to LEAVER)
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
                table.finalResults() shouldBe table.everybody(ResultReason.Concede to 4)
                withClue("leaving a finished match changes nothing") {
                    table.match.concede(2)
                    table.finalResults() shouldBe table.everybody(ResultReason.Concede to 4)
                }
            }
        }
    })

private fun isAnyQuestion(gre: GREToClientMessage) =
    isQuestion(gre) ||
        gre.hasMulliganReq() ||
        gre.hasDeclareBlockersReq() ||
        gre.hasPayCostsReq() ||
        gre.hasGroupReq() ||
        gre.hasStringInputReq() ||
        gre.hasOptionalActionMessage()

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

    fun activePlayer(): Int =
        match
            .greHistory(1)
            .map { it.gameStateMessage.turnInfo.activePlayer }
            .lastOrNull { it != 0 } ?: 0

    fun onStack(card: String) = match.inZone(LEAVER, checkNotNull(TestCardRegistry.repo.findGrpIdByName(card)), STACK).isNotEmpty()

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

    fun <T> everybody(result: T): Map<Int, List<T>> = people.associateWith { listOf(result) }

    /** Per person, every final result they received: its reason and the losing seat it names. */
    fun finalResults(): Map<Int, List<Pair<ResultReason, Int>>> =
        people.associateWith { seat ->
            val losers =
                match
                    .greHistory(seat)
                    .map { it.gameStateMessage }
                    .filter { it.gameInfo.stage == GameStage.GameOver }
                    .flatMap { it.teamsList }
                    .filter { it.status == TeamStatus.PendingLoss_a458 }
                    .map { it.id }
            match.results(seat).map { it.reason }.zip(losers)
        }

    private fun answer(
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
