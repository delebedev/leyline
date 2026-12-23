package leyline.match

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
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
import leyline.testkit.submitTargetsReq
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.ClientMessageType
import kotlin.time.Duration.Companion.seconds

/** Positions at a table of four people where several of them have to decide. */
class TablePositionsTest :
    FunSpec({
        tags(IntegrationTag)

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
                val (first, second) = attack.declareAttackersReq.attackersList.map { it.attackerInstanceId }
                val targets = mapOf(first to 2, second to 3)
                val recipients =
                    targets.mapValues { (id, seat) ->
                        attack.declareAttackersReq.attackersList
                            .single { it.attackerInstanceId == id }
                            .legalDamageRecipientsList
                            .single { it.playerSystemSeatId == seat }
                    }
                match.reply(1, attack, declareAttackersResp(targets.keys.toList(), damageRecipients = recipients))
                val (_, echo) = match.awaitGre(1) { it.hasDeclareAttackersReq() }
                match.reply(1, echo, clientMessage(ClientMessageType.SubmitAttackersReq))

                for ((attackerId, defender) in targets) {
                    val (asked, block) = match.playUntil(NOTHING) { _, gre -> gre.hasDeclareBlockersReq() }
                    asked shouldBe defender
                    val blocker = block.declareBlockersReq.blockersList.single()
                    blocker.attackerInstanceIdsList shouldBe listOf(attackerId)
                    match
                        .view(defender)
                        .objects
                        .getValue(blocker.blockerInstanceId)
                        .controllerSeatId shouldBe defender
                    match.reply(asked, block, declareBlockersResp(mapOf(blocker.blockerInstanceId to attackerId)))
                    val (_, chosen) = match.awaitGre(defender) { it.hasDeclareBlockersReq() }
                    match.reply(asked, chosen, clientMessage(ClientMessageType.SubmitBlockersReq))
                }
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
            val taker = deck("19 Mindslaver\n80 Mana Crypt")
            table(taker, deck("99 Mountain"), deck("99 Swamp"), deck("99 Plains")).use { match ->
                match.keepAll()
                val (slaver, crypt, swamp) = listOf("Mindslaver", "Mana Crypt", "Swamp").map(::grpId)
                val setUp = match.castUpTo(mapOf(crypt to { seat -> if (seat == 1) 5 else 0 }, slaver to { _ -> 1 }))
                val (_, target) =
                    match.playUntil({ seat, actions ->
                        setUp(seat, actions)
                            ?: actions.firstOrNull { seat == 1 && it.actionType == ActionType.Activate_add3 && it.grpId == slaver }
                    }) { _, gre -> gre.hasSelectTargetsReq() }
                match.reply(1, target, selectTargetsResp(listOf(3)))
                val (_, chosen) = match.awaitGre(1) { it.hasSelectTargetsReq() }
                match.reply(1, chosen, submitTargetsReq())

                fun handSeenBy(viewer: Int): List<Int> =
                    match.view(viewer).let { view ->
                        view.zones
                            .getValue(ZoneIds.handOf(3))
                            .objectInstanceIdsList
                            .map { view.objects[it]?.grpId ?: 0 }
                    }

                fun activePlayer(viewer: Int) = match.view(viewer).turnInfo?.activePlayer
                match.playUntil(NOTHING) { seat, _ -> activePlayer(seat) == 2 }
                everybodySees {
                    activePlayer(1) shouldBe 2
                    withClue("control starts with the turn") { handSeenBy(1).distinct() shouldBe listOf(0) }
                }

                val (asked, question) = match.playUntil(NOTHING) { seat, _ -> activePlayer(seat) == 3 }
                asked shouldBe 1
                everybodySees {
                    EVERYBODY.map(::activePlayer) shouldBe listOf(3, 3, 3, 3)
                    handSeenBy(1).distinct() shouldBe listOf(swamp)
                    handSeenBy(3).distinct() shouldBe listOf(swamp)
                    withClue("the others") { listOf(2, 4).flatMap(::handSeenBy).distinct() shouldBe listOf(0) }
                }
                val land = question.actionsAvailableReq.actionsList.first { it.actionType == ActionType.Play_add3 }
                match.reply(1, question, performAction(land))

                val laterAsked = mutableSetOf<Int>()
                match.playUntil(NOTHING) { seat, _ ->
                    if (activePlayer(seat) == 3) laterAsked += seat
                    activePlayer(seat) == 4
                }
                (3 in laterAsked) shouldBe false
                everybodySees {
                    EVERYBODY.map { match.permanents(it, 3, swamp).size } shouldBe listOf(1, 1, 1, 1)
                    withClue("control ends with the turn") { handSeenBy(1).distinct() shouldBe listOf(0) }
                    handSeenBy(3).distinct() shouldBe listOf(swamp)
                }
            }
        }
    }) {
    private companion object {
        val EVERYBODY = listOf(1, 2, 3, 4)
        val NOTHING: (Int, List<Action>) -> Action? = { _, _ -> null }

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

        fun Action.isCast() = actionType == ActionType.Cast

        /** Permanents of [grpId] that [owner] controls, as [viewer] sees the battlefield. */
        fun HumanMatchFixture.permanents(
            viewer: Int,
            owner: Int,
            grpId: Int,
        ): List<Int> =
            view(viewer).let { view ->
                view.zones[ZoneIds.BATTLEFIELD]
                    ?.objectInstanceIdsList
                    .orEmpty()
                    .filter { id -> view.objects[id]?.let { it.grpId == grpId && it.controllerSeatId == owner } == true }
            }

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
