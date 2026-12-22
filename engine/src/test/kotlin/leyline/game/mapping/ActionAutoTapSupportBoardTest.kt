package leyline.game.mapping

import forge.card.mana.ManaCost
import forge.card.mana.ManaCostParser
import forge.game.spellability.SpellAbility
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import leyline.bridge.types.GrpId
import leyline.game.snapshot.SnapshotCapture
import leyline.game.state.GameBridge
import leyline.testkit.BoardTest
import leyline.testkit.SessionTest
import leyline.testkit.humanPlayer
import leyline.tooling.offerdiff.AutomaticPayment
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

class ActionAutoTapSupportBoardTest :
    BoardTest({

        test("X spells with a payable fixed part carry an auto-tap solution for that part") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Fireball", human, ZoneType.Hand)
                    addCard("Crackle with Power", human, ZoneType.Hand)
                    addCard("Shock", human, ZoneType.Hand)
                    repeat(3) { addCard("Mountain", human) }
                }
            val mountains =
                game.humanPlayer
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .map { b.instanceId(it) }
                    .toSet()

            assertSoftly {
                for ((name, taps) in listOf("Fireball" to 1, "Crackle with Power" to 2, "Shock" to 1)) {
                    withClue(name) {
                        val solution = castOffers(b, game, name).first.single().autoTapSolution
                        solution.autoTapActionsCount shouldBe taps
                        solution.autoTapActionsList.all { it.instanceId in mountains }.shouldBeTrue()
                        solution.autoTapActionsList
                            .flatMap { it.manaPaymentOption.manaList }
                            .all { it.color == ManaColor.Red_afc9 }
                            .shouldBeTrue()
                    }
                }
            }
        }

        test("a Phyrexian symbol is in the offered cost and is auto-tapped with mana while a source is left for it") {
            for ((lands, taps) in listOf(listOf("Forest", "Forest", "Plains", "Plains") to 4, listOf("Forest", "Forest", "Plains") to 3)) {
                val (b, game, _) =
                    startWithBoard { _, human, _ ->
                        // Ajani, Sleeper Agent {1}{G}{G/W/P}{W}; Gut Shot {R/P}.
                        addCard("Ajani, Sleeper Agent", human, ZoneType.Hand)
                        addCard("Gut Shot", human, ZoneType.Hand)
                        lands.forEach { addCard(it, human) }
                    }
                withClue("${lands.size} lands") {
                    val ajani = castOffers(b, game, "Ajani, Sleeper Agent").first.single()
                    val gutShot = castOffers(b, game, "Gut Shot").first.single()
                    assertSoftly {
                        ajani.manaCostList.map { it.colorList to it.count } shouldContain
                            (listOf(ManaColor.Green_afc9, ManaColor.White_afc9, ManaColor.Phyrexian_afc9) to 1)
                        ajani.autoTapSolution.autoTapActionsCount shouldBe taps
                        gutShot.manaCostList.map { it.colorList to it.count } shouldBe
                            listOf(listOf(ManaColor.Red_afc9, ManaColor.Phyrexian_afc9) to 1)
                    }
                }
            }
        }

        test("an X that can't be 0 is planned at its minimum") {
            for ((lands, taps) in listOf(2 to null, 3 to 3)) {
                val (b, game, _) =
                    startWithBoard { _, human, _ ->
                        // Mind Grind {X}{U}{B}: X can't be 0.
                        addCard("Mind Grind", human, ZoneType.Hand)
                        addCard("Island", human)
                        repeat(lands - 1) { addCard("Swamp", human) }
                    }
                withClue("$lands lands") {
                    val (active, inactive) = castOffers(b, game, "Mind Grind")
                    if (taps == null) {
                        // Two lands cannot pay X = 1, so the cast is not offered at all.
                        active.shouldBeEmpty()
                        inactive.single().hasAutoTapSolution().shouldBeFalse()
                    } else {
                        active.single().autoTapSolution.autoTapActionsCount shouldBe taps
                    }
                }
            }
        }

        test("an ability with a tap cost is not paid by tapping its own source") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    // Gavony Township {2}{G}{W}, {T}; it also taps for {C}.
                    addCard("Gavony Township", human)
                    addCard("Grizzly Bears", human)
                    listOf("Forest", "Forest", "Plains", "Plains").forEach { addCard(it, human) }
                }
            val township =
                b.instanceId(
                    game.humanPlayer
                        .getZone(ZoneType.Battlefield)
                        .cards
                        .first { it.name == "Gavony Township" },
                )
            val req = ActionMapper.buildFromSnapshot(SessionTest.HUMAN_SEAT, SnapshotCapture.run(game, b, "test", 0), b)
            val solution =
                req.actionsList
                    .single { it.actionType == ActionType.Activate_add3 && it.instanceId == township }
                    .autoTapSolution
            solution.autoTapActionsCount shouldBe 4
            solution.autoTapActionsList.none { it.instanceId == township }.shouldBeTrue()
        }

        test("Cactus Preserve's {3} animation taps the Preserve for one of the three") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Cactus Preserve", human)
                    repeat(2) { addCard("Forest", human) }
                }
            val lands =
                game.humanPlayer
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .associate { b.instanceId(it) to it.name }
            val preserve = lands.entries.single { it.value == "Cactus Preserve" }.key
            val req = ActionMapper.buildFromSnapshot(SessionTest.HUMAN_SEAT, SnapshotCapture.run(game, b, "test", 0), b)
            req.actionsList
                .single { it.actionType == ActionType.Activate_add3 && it.instanceId == preserve }
                .autoTapSolution.autoTapActionsList
                .map { it.instanceId }
                .toSet() shouldBe lands.keys
        }

        test("two Springleaf Drums that share one creature are planned as one source") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Mind Stone", human, ZoneType.Hand)
                    repeat(2) { addCard("Springleaf Drum", human) }
                    addCard("Memnite", human)
                    addCard("Lotus Petal", human)
                }
            val names =
                game.humanPlayer
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .associate { b.instanceId(it) to it.name }
            castOffers(b, game, "Mind Stone")
                .first
                .single()
                .autoTapSolution.autoTapActionsList
                .map { names[it.instanceId] }
                .sortedBy { it } shouldBe listOf("Lotus Petal", "Springleaf Drum")
        }

        test("a land pays before a mana creature, as Forge's payment does") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Giant Growth", human, ZoneType.Hand)
                    addCard("Llanowar Elves", human).setSickness(false)
                    addCard("Forest", human)
                }
            val forest =
                b.instanceId(
                    game.humanPlayer
                        .getZone(ZoneType.Battlefield)
                        .cards
                        .first { it.name == "Forest" },
                )
            castOffers(b, game, "Giant Growth")
                .first
                .single()
                .autoTapSolution.autoTapActionsList
                .map { it.instanceId } shouldBe listOf(forest)
        }

        test("an X that can't be 0 is planned after a generic reduction") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    // Mind Grind {X}{U}{B} at X = 1, less {1} from Goblin Electromancer: {U}{B}.
                    addCard("Mind Grind", human, ZoneType.Hand)
                    addCard("Goblin Electromancer", human)
                    addCard("Island", human)
                    addCard("Swamp", human)
                }
            val lands =
                game.humanPlayer
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .filter { it.isLand }
                    .map { b.instanceId(it) }
            castOffers(b, game, "Mind Grind")
                .first
                .single()
                .autoTapSolution.autoTapActionsList
                .map { it.instanceId }
                .sorted() shouldBe lands.sorted()
        }

        test("every cast path carries the solution for the cost that path pays") {
            // Each board pays the path's own cost and not the printed one, where they differ.
            data class Path(
                val family: String,
                val card: String,
                val zone: ZoneType,
                val lands: List<String>,
                val type: ActionType,
            )
            val paths =
                listOf(
                    Path("morph {3}", "Exalted Angel", ZoneType.Hand, List(3) { "Plains" }, ActionType.Cast),
                    Path("adventure {1}{R}", "Bonecrusher Giant", ZoneType.Hand, List(2) { "Mountain" }, ActionType.CastAdventure),
                    Path("flashback {2}{U}", "Think Twice", ZoneType.Graveyard, List(3) { "Island" }, ActionType.Cast),
                    Path("modal back face {1}{W}", "Halvar, God of Battle", ZoneType.Hand, List(2) { "Plains" }, ActionType.CastMdfc),
                    Path("foretell {2}", "Augury Raven", ZoneType.Hand, List(2) { "Island" }, ActionType.Cast),
                    Path("warp {4}", "Anticausal Vestige", ZoneType.Hand, List(4) { "Wastes" }, ActionType.Cast),
                    Path("split face {1}{R}", "Fire // Ice", ZoneType.Hand, listOf("Mountain", "Mountain"), ActionType.Cast),
                    Path("room door {U}", "Bottomless Pool // Locker Room", ZoneType.Hand, listOf("Island"), ActionType.CastLeftRoom),
                )
            assertSoftly {
                for (path in paths) {
                    withClue(path.family) {
                        val (b, game, _) =
                            startWithBoard { _, human, _ ->
                                addCard(path.card, human, path.zone)
                                path.lands.forEach { addCard(it, human) }
                            }
                        val human = game.humanPlayer
                        val card = human.getZone(path.zone).cards.single()
                        val lands = human.getZone(ZoneType.Battlefield).cards.map { b.instanceId(it) }
                        val req = ActionMapper.buildFromSnapshot(SessionTest.HUMAN_SEAT, SnapshotCapture.run(game, b, "test", 0), b)
                        val action = req.actionsList.first { it.actionType == path.type && it.instanceId == b.instanceId(card) }
                        action.autoTapSolution.autoTapActionsList
                            .map { it.instanceId }
                            .sorted() shouldBe lands.sorted()
                    }
                }
            }
        }

        test("a two-generic hybrid cost on a Signet board is paid by the cards its solution names") {
            for (spell in listOf("Flame Javelin", "Spectral Procession")) {
                val (b, game, _) =
                    startWithBoard { _, human, _ ->
                        // {2/R}{2/R}{2/R} and {2/W}{2/W}{2/W}: the Signet's {1} must come from a land other than the one
                        // land of the symbol's colour, which pays a symbol for one mana.
                        addCard(spell, human, ZoneType.Hand)
                        listOf("Orzhov Signet", "Swamp", "Plains", "Mountain", "Island").forEach { addCard(it, human) }
                    }
                val human = game.humanPlayer
                withClue(spell) {
                    val offered =
                        castOffers(b, game, spell)
                            .first
                            .single()
                            .autoTapSolution.autoTapActionsList
                            .map { it.instanceId }
                    val sa =
                        human
                            .getZone(ZoneType.Hand)
                            .cards
                            .single()
                            .firstSpellAbility
                    val payment = AutomaticPayment.pay(sa, human, takeReductions = false)!!
                    assertSoftly {
                        payment.paid.shouldBeTrue()
                        payment.tapped.map { b.instanceId(game.findById(it)) }.sorted() shouldBe offered.sorted()
                    }
                }
            }
        }

        // Gitaxian Probe {U/P} carries an AI-only policy refusing life; Dismember {1}{B/P}{B/P} and Birthing Pod
        // {3}{G/P} need a symbol paid with life so their lands pay the generic part.
        listOf(
            "Gitaxian Probe" to listOf("Swamp"),
            "Dismember" to listOf("Swamp", "Swamp"),
            "Birthing Pod" to listOf("Forest", "Forest", "Forest"),
        ).forEach { (spell, lands) ->
            test("$spell on ${lands.joinToString()} is offered and paid by the cards its solution names") {
                val (b, game, _) =
                    startWithBoard { _, human, ai ->
                        addCard(spell, human, ZoneType.Hand)
                        lands.forEach { addCard(it, human) }
                        addCard("Grizzly Bears", ai) // Dismember's target
                    }
                val human = game.humanPlayer
                val offered =
                    castOffers(b, game, spell)
                        .first
                        .single()
                        .autoTapSolution.autoTapActionsList
                        .map { it.instanceId }
                val sa =
                    human
                        .getZone(ZoneType.Hand)
                        .cards
                        .single()
                        .firstSpellAbility
                val payment = AutomaticPayment.pay(sa, human, takeReductions = false)!!
                assertSoftly {
                    payment.paid.shouldBeTrue()
                    payment.tapped.map { b.instanceId(game.findById(it)) }.sorted() shouldBe offered.sorted()
                }
            }
        }

        test("a free alternative-cost cast carries no solution") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    // Gush: return two Islands instead of {4}{U}. Five Islands pay the printed cost too, so a
                    // solution built on the printed cost would show up here.
                    addCard("Gush", human, ZoneType.Hand)
                    repeat(5) { addCard("Island", human) }
                }
            val free = castOffers(b, game, "Gush").first.single { it.alternativeGrpId != 0 }
            free.manaCostList.shouldBeEmpty()
            free.hasAutoTapSolution().shouldBeFalse()
        }

        test("a payment plan Forge throws on gives no solution, not a failed offer") {
            val (b, game, _) = startWithBoard { _, human, _ -> addCard("Forest", human) }
            val forest =
                game.humanPlayer
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .single()
            // Forge's payment reads isOffering() first.
            val throwing =
                object : SpellAbility.EmptySa(forest, game.humanPlayer) {
                    override fun isOffering(): Boolean = error("Forge fault")
                }
            val context =
                ActionBuildContext(game.humanPlayer, { b.getOrAllocInstanceId(it) }, { GrpId(0) }, { null }, { _, _ -> null })
            ActionAutoTapSupport.build(throwing, ManaCost(ManaCostParser("G")), context).shouldBeNull()
        }
    })

private fun castOffers(
    b: GameBridge,
    game: forge.game.Game,
    cardName: String,
): Pair<List<Action>, List<Action>> {
    val card =
        game.players
            .flatMap { it.getZone(ZoneType.Hand).cards }
            .first { it.name == cardName }
    val instanceId = b.instanceId(card)
    val req = ActionMapper.buildFromSnapshot(SessionTest.HUMAN_SEAT, SnapshotCapture.run(game, b, "test", 0), b)
    return req.actionsList.filter { it.actionType == ActionType.Cast && it.instanceId == instanceId } to
        req.inactiveActionsList.filter { it.actionType == ActionType.Cast && it.instanceId == instanceId }
}
