package leyline.bridge

import forge.card.CardStateName
import forge.game.card.Card
import forge.game.cost.Cost
import forge.game.player.Player
import forge.game.spellability.AbilityActivated
import forge.game.spellability.Spell
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import leyline.FaultContainment
import leyline.bridge.handoff.PlayerAction
import leyline.bridge.types.ForgeCardId
import leyline.game.bundle.AbilityExhaustionFactsCapture
import leyline.game.mapping.ActionMapper
import leyline.game.snapshot.SnapshotCapture
import leyline.testkit.BoardTest
import leyline.testkit.ofType
import wotc.mtgo.gre.external.messaging.Messages.ActionType

class PriorityActionCandidatesTest :
    BoardTest({
        for (permitted in listOf(false, true)) {
            test("face-down exile casting retains only the permitted player's original spell: $permitted") {
                lateinit var exiled: forge.game.card.Card
                val board =
                    startWithBoard { _, human, ai ->
                        val source = addCard("Thief of Sanity", human, ZoneType.Battlefield)
                        exiled = addCard("Centaur Courser", ai, ZoneType.Exile)
                        if (permitted) {
                            source.addRemembered(exiled)
                            source.addStaticAbility(
                                "Mode\$ Continuous | MayPlay\$ True | MayPlayIgnoreType\$ True | " +
                                    "Affected\$ Card.IsRemembered+nonLand | AffectedZone\$ Exile",
                            )
                        }
                        repeat(3) { addCard("Swamp", human, ZoneType.Battlefield) }
                    }
                exiled.turnFaceDown(true)
                exiled.addMayLookFaceDownExile(board.human)
                board.game.action.checkStaticAbilities()
                val candidates = PriorityActionCandidates.query(board.game, board.human)
                val casts = candidates.forCard(exiled).casts
                val projection =
                    ActionMapper.buildProjectionFromSnapshot(
                        1,
                        SnapshotCapture.run(board.game, board.bridge, "test", 0),
                        board.bridge,
                        candidates,
                    )
                assertSoftly {
                    exiled.isFaceDown.shouldBeTrue()
                    exiled.mayPlay(board.human).isNotEmpty() shouldBe permitted
                    casts.shouldHaveSize(if (permitted) 1 else 0)
                    casts.all { it.hostCard === exiled }.shouldBeTrue()
                    projection.actions.ofType(ActionType.Cast).shouldHaveSize(if (permitted) 1 else 0)
                    projection.actions.inactiveActionsList
                        .filter { it.actionType == ActionType.Cast }
                        .shouldHaveSize(0)
                    PriorityActionCandidates
                        .query(board.game, board.ai)
                        .forCard(exiled)
                        .casts
                        .shouldHaveSize(0)
                    val ownerActions =
                        ActionMapper.buildFromSnapshot(
                            2,
                            SnapshotCapture.run(board.game, board.bridge, "test", 0),
                            board.bridge,
                        )
                    ownerActions.ofType(ActionType.Cast).shouldHaveSize(0)
                    ownerActions.inactiveActionsList.filter { it.actionType == ActionType.Cast }.shouldHaveSize(0)
                    exiled.isFaceDown.shouldBeTrue()
                }
            }
        }
        test("a card whose listing throws is left out of the window in a match and fails a test run") {
            lateinit var bears: Card
            lateinit var growth: Card
            lateinit var courser: Card
            val board =
                startWithBoard { _, human, _ ->
                    bears = addCard("Grizzly Bears", human, ZoneType.Hand)
                    growth = addCard("Giant Growth", human, ZoneType.Hand)
                    courser = addCard("Centaur Courser", human, ZoneType.Battlefield)
                }
            val faults = listOf(ListingFault(courser), CastFault(growth))
            courser.addSpellAbility(faults[0])
            growth.addSpellAbility(faults[1])
            faults.forEach { (it as ArmedFault).armed = true }
            FaultContainment.withPolicy(rethrow = false) {
                val candidates = PriorityActionCandidates.query(board.game, board.human)
                val snapshot = SnapshotCapture.run(board.game, board.bridge, "test", 0)
                AbilityExhaustionFactsCapture.capture(snapshot, board.bridge)
                ActionMapper.buildNaiveActionsFromSnapshot(1, snapshot, board.bridge)
                assertSoftly {
                    candidates.forCard(courser).activations.shouldBeEmpty()
                    candidates.forCard(growth).casts.shouldBeEmpty()
                    candidates.forCard(bears).casts.shouldNotBeEmpty()
                    // Courser's only ability is the faulting free one: listed, it would be legal
                    PriorityActionCandidates.hasLegalNonManaAction(board.game, board.human).shouldBeFalse()
                }
            }
            assertSoftly {
                FaultContainment.rethrows.shouldBeTrue()
                shouldThrow<IllegalStateException> { PriorityActionCandidates.query(board.game, board.human) }
                shouldThrow<IllegalStateException> { PriorityActionCandidates.hasLegalNonManaAction(board.game, board.human) }
                shouldThrow<IllegalStateException> { SnapshotCapture.run(board.game, board.bridge, "test", 0) }
            }
        }

        test("legal but unaffordable cast stays inactive without holding priority") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Grizzly Bears", human, ZoneType.Hand)
                }

            val candidates = PriorityActionCandidates.query(board.game, board.human)
            val projection =
                ActionMapper.buildProjectionFromSnapshot(
                    1,
                    SnapshotCapture.run(board.game, board.bridge, "test", 0),
                    board.bridge,
                    candidates,
                )

            assertSoftly {
                candidates.hasLegalNonManaAction(board.human).shouldBeFalse()
                projection.actions.ofType(ActionType.Cast).shouldHaveSize(0)
                projection.actions.inactiveActionsList
                    .filter { it.actionType == ActionType.Cast }
                    .shouldHaveSize(1)
            }
        }
        for ((spell, restrictor) in listOf("Illusory Angel" to null, "Jace Reawakened" to null, "Concentrate" to "Gaddock Teeg")) {
            test("a cast a can't-be-cast restriction forbids is not offered: $spell") {
                lateinit var restricted: forge.game.card.Card
                lateinit var control: forge.game.card.Card
                val board =
                    startWithBoard { _, human, ai ->
                        restricted = addCard(spell, human, ZoneType.Hand)
                        control = addCard("Opt", human, ZoneType.Hand)
                        repeat(4) { addCard("Island", human, ZoneType.Battlefield) }
                        restrictor?.let { addCard(it, ai, ZoneType.Battlefield) }
                    }
                val candidates = PriorityActionCandidates.query(board.game, board.human)
                val projection =
                    ActionMapper.buildProjectionFromSnapshot(
                        1,
                        SnapshotCapture.run(board.game, board.bridge, "test", 0),
                        board.bridge,
                        candidates,
                    )
                val restrictedIid = board.bridge.instanceId(restricted.id)
                assertSoftly {
                    candidates.forCard(restricted).casts.shouldHaveSize(0)
                    candidates.forCard(control).casts.shouldHaveSize(1)
                    projection.actions.ofType(ActionType.Cast).count { it.instanceId == restrictedIid } shouldBe 0
                    projection.actions.ofType(ActionType.Cast).count { it.instanceId != restrictedIid } shouldBe 1
                }
            }
        }
        test("Illusory Angel is offered once another spell was cast this turn") {
            lateinit var angel: forge.game.card.Card
            val board =
                startWithBoard { game, human, _ ->
                    angel = addCard("Illusory Angel", human, ZoneType.Hand)
                    val opt = addCard("Opt", human, ZoneType.Graveyard)
                    repeat(3) { addCard("Island", human, ZoneType.Battlefield) }
                    game.stack.spellsCastThisTurn.add(opt.firstSpellAbility.also { it.setActivatingPlayer(human) })
                }
            PriorityActionCandidates
                .query(board.game, board.human)
                .forCard(angel)
                .casts
                .shouldHaveSize(1)
        }
        test("an X spell stays offered when some X passes a can't-be-cast restriction") {
            lateinit var serpent: forge.game.card.Card
            val board =
                startWithBoard { _, human, ai ->
                    serpent = addCard("Stonecoil Serpent", human, ZoneType.Hand)
                    repeat(2) { addCard("Island", human, ZoneType.Battlefield) }
                    addCard("Void Winnower", ai, ZoneType.Battlefield)
                }
            PriorityActionCandidates
                .query(board.game, board.human)
                .forCard(serpent)
                .casts
                .shouldHaveSize(1)
        }
        test("an X spell a restriction forbids at every X is not offered") {
            lateinit var fireball: forge.game.card.Card
            lateinit var control: forge.game.card.Card
            val board =
                startWithBoard { _, human, ai ->
                    fireball = addCard("Fireball", human, ZoneType.Hand)
                    control = addCard("Shock", human, ZoneType.Hand)
                    repeat(3) { addCard("Mountain", human, ZoneType.Battlefield) }
                    addCard("Gaddock Teeg", ai, ZoneType.Battlefield)
                }
            val candidates = PriorityActionCandidates.query(board.game, board.human)
            assertSoftly {
                candidates.forCard(fireball).casts.shouldHaveSize(0)
                candidates.forCard(control).casts.shouldHaveSize(1)
            }
        }
        test("an X spell legal only at a middle X under two restrictions is offered") {
            lateinit var fireball: forge.game.card.Card
            val board =
                startWithBoard { _, human, ai ->
                    fireball = addCard("Fireball", human, ZoneType.Hand)
                    repeat(5) { addCard("Mountain", human, ZoneType.Battlefield) }
                    addCard("Lavinia, Azorius Renegade", ai, ZoneType.Battlefield)
                    // Brisela, Voice of Nightmares' restriction: mana value 3 or less can't be cast.
                    addCard("Grizzly Bears", ai, ZoneType.Battlefield)
                        .addStaticAbility("Mode\$ CantBeCast | ValidCard\$ Card.cmcLE3 | Caster\$ Opponent")
                }
            board.game.action.checkStaticAbilities()
            PriorityActionCandidates
                .query(board.game, board.human)
                .forCard(fireball)
                .casts
                .shouldHaveSize(1)
        }
        for (spell in listOf("Counterspell", "Murder", "Bone Splinters", "Run Away Together")) {
            test("unavailable targets or sacrifice material do not hold priority: $spell") {
                val board =
                    startWithBoard { _, human, ai ->
                        addCard(spell, human, ZoneType.Hand)
                        val land = if (spell in listOf("Counterspell", "Run Away Together")) "Island" else "Swamp"
                        repeat(3) { addCard(land, human, ZoneType.Battlefield) }
                        if (spell in listOf("Bone Splinters", "Run Away Together")) addCard("Grizzly Bears", ai, ZoneType.Battlefield)
                    }
                val candidates = PriorityActionCandidates.query(board.game, board.human)
                val projection =
                    ActionMapper.buildProjectionFromSnapshot(
                        1,
                        SnapshotCapture.run(board.game, board.bridge, "test", 0),
                        board.bridge,
                        candidates,
                    )
                assertSoftly {
                    candidates.hasLegalNonManaAction(board.human).shouldBeFalse()
                    candidates.hasLegalNonManaAction(board.human, isOwnTurn = false).shouldBeFalse()
                    projection.actions.ofType(ActionType.Cast).shouldHaveSize(0)
                }
            }
        }
        for (payable in listOf(false, true)) {
            test("graveyard casting uses the same availability for either turn: $payable") {
                val board =
                    startWithBoard { _, human, _ ->
                        addCard("Think Twice", human, ZoneType.Graveyard)
                        if (payable) repeat(3) { addCard("Island", human, ZoneType.Battlefield) }
                    }
                val candidates = PriorityActionCandidates.query(board.game, board.human)
                val projection =
                    ActionMapper.buildProjectionFromSnapshot(
                        1,
                        SnapshotCapture.run(board.game, board.bridge, "test", 0),
                        board.bridge,
                        candidates,
                    )
                assertSoftly {
                    candidates.hasLegalNonManaAction(board.human) shouldBe payable
                    candidates.hasLegalNonManaAction(board.human, isOwnTurn = false) shouldBe payable
                    projection.actions.ofType(ActionType.Cast).shouldHaveSize(if (payable) 1 else 0)
                }
            }
            test("zero-mana sacrifice activation requires its material: $payable") {
                val board =
                    startWithBoard { _, human, _ ->
                        addCard("Immersturm Predator", human, ZoneType.Battlefield)
                        if (payable) addCard("Grizzly Bears", human, ZoneType.Battlefield)
                    }
                val candidates = PriorityActionCandidates.query(board.game, board.human)
                val projection =
                    ActionMapper.buildProjectionFromSnapshot(
                        1,
                        SnapshotCapture.run(board.game, board.bridge, "test", 0),
                        board.bridge,
                        candidates,
                    )
                assertSoftly {
                    candidates.hasLegalNonManaAction(board.human) shouldBe payable
                    candidates.hasLegalNonManaAction(board.human, isOwnTurn = false) shouldBe payable
                    projection.actions.ofType(ActionType.Activate_add3).shouldHaveSize(if (payable) 1 else 0)
                }
            }
        }
        for (life in listOf(1, 20)) {
            test("library spell permission retains exact life-cost offer: $life") {
                val board =
                    startPuzzleAtMain1(
                        """
                        [metadata]
                        Name:Library spell permission
                        Goal:Win
                        Turns:4
                        Difficulty:Easy
                        Description:Cast the top spell using life.
                        [state]
                        ActivePlayer=Human
                        ActivePhase=Main1
                        HumanLife=$life
                        AILife=20
                        humanbattlefield=Bolas's Citadel
                        humanlibrary=Grizzly Bears;Llanowar Elves;Forest
                        ailibrary=Ornithopter;Mountain
                        """.trimIndent(),
                    )
                val candidates = PriorityActionCandidates.query(board.game, board.human)
                val projection =
                    ActionMapper.buildProjectionFromSnapshot(
                        1,
                        SnapshotCapture.run(board.game, board.bridge, "test", 0),
                        board.bridge,
                        candidates,
                    )
                val top =
                    board.human
                        .getZone(ZoneType.Library)
                        .cards
                        .first()
                val below =
                    board.human
                        .getZone(ZoneType.Library)
                        .cards
                        .get(1)
                val opponentTop =
                    board.ai
                        .getZone(ZoneType.Library)
                        .cards
                        .first()
                assertSoftly {
                    candidates.forCard(below).casts.shouldHaveSize(0)
                    candidates.forCard(opponentTop).casts.shouldHaveSize(0)
                    candidates.hasLegalNonManaAction(board.human) shouldBe (life >= 2)
                    projection.actions.ofType(ActionType.Cast).shouldHaveSize(if (life >= 2) 1 else 0)
                    if (life >= 2) {
                        val command =
                            projection.offers
                                .single { it.action.actionType == ActionType.Cast }
                                .command
                                .shouldBeInstanceOf<PlayerAction.CastSpell>()
                        command.cardId shouldBe ForgeCardId(top.id)
                        command.ability!!.payCosts.toSimpleString() shouldBe "{0}, Pay 2 life"
                    }
                }
            }
        }
        for ((spell, expectedOffers) in listOf("Rumbling Baloth" to 1, "Forest" to 1, "Grizzly Bears" to 0, "Stonecoil Serpent" to 1)) {
            test("Glarb offers only a permitted top library card: $spell") {
                val board =
                    startPuzzleAtMain1(
                        """
                        [metadata]
                        Name:Library mana value permission
                        Goal:Win
                        Turns:4
                        Difficulty:Easy
                        Description:Offer only the permitted top spell.
                        [state]
                        ActivePlayer=Human
                        ActivePhase=Main1
                        HumanLife=20
                        AILife=20
                        humanbattlefield=Glarb, Calamity's Augur;Forest;Forest;Island;Swamp
                        humanlibrary=$spell;Rumbling Baloth;Island
                        ailibrary=Mountain
                        """.trimIndent(),
                    )
                val candidates = PriorityActionCandidates.query(board.game, board.human)
                val projection =
                    ActionMapper.buildProjectionFromSnapshot(
                        1,
                        SnapshotCapture.run(board.game, board.bridge, "test", 0),
                        board.bridge,
                        candidates,
                    )
                val actionType = if (spell == "Forest") ActionType.Play_add3 else ActionType.Cast
                projection.actions.ofType(actionType).shouldHaveSize(expectedOffers)
                if (expectedOffers == 0) {
                    candidates.forCard(board.human.library.card(spell)).casts.shouldHaveSize(0)
                    projection.actions.inactiveActionsList
                        .filter { it.actionType == ActionType.Cast }
                        .shouldHaveSize(0)
                }
                candidates
                    .forCard(
                        board.human
                            .getZone(ZoneType.Library)
                            .cards
                            .get(1),
                    ).casts
                    .shouldHaveSize(0)
            }
        }
        test("Glarb retains intrinsic mana value for an alternate payment") {
            val board =
                startPuzzleAtMain1(
                    """
                    [metadata]
                    Name:Library alternate payment
                    Goal:Win
                    Turns:4
                    [state]
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanbattlefield=Glarb, Calamity's Augur;Mountain;Mountain
                    humanlibrary=Fireblast;Forest
                    ailibrary=Mountain
                    """.trimIndent(),
                )
            val source = board.human.library.card("Fireblast")
            val candidates = PriorityActionCandidates.query(board.game, board.human)
            assertSoftly {
                candidates.forCard(source).casts.any { it.payCosts.totalMana.isZero } shouldBe true
                source.isInZone(ZoneType.Library) shouldBe true
                source.manaCost.cmc shouldBe 6
            }
        }
        for ((spell, expectedManaValue) in listOf("Boom // Bust" to 6, "Beanstalk Giant" to 7)) {
            test("Glarb checks the selected spell face: $spell") {
                val board =
                    startPuzzleAtMain1(
                        """
                        [metadata]
                        Name:Library spell face permission
                        Goal:Win
                        Turns:4
                        [state]
                        ActivePlayer=Human
                        ActivePhase=Main1
                        HumanLife=20
                        AILife=20
                        humanbattlefield=Glarb, Calamity's Augur
                        humanlibrary=$spell;Forest
                        ailibrary=Mountain
                        """.trimIndent(),
                    )
                val source = board.human.library.card(spell)
                val originalState = source.currentStateName
                val casts = PriorityActionCandidates.query(board.game, board.human).forCard(source).casts
                assertSoftly {
                    casts.shouldHaveSize(1)
                    casts
                        .single()
                        .payCosts.totalMana.cmc shouldBe expectedManaValue
                    source.currentStateName shouldBe originalState
                    source.isInZone(ZoneType.Library) shouldBe true
                }
            }
        }
        // CR 712.11b-c: only the chosen face is evaluated, so the mana value 7 back face is castable
        // under a mana value 4 or greater permission while the mana value 2 front face is not.
        test("Glarb rejects an ineligible modal front face and offers its eligible back face") {
            val board =
                startPuzzleAtMain1(
                    """
                    [metadata]
                    Name:Library modal front face permission
                    Goal:Win
                    Turns:4
                    [state]
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanbattlefield=Glarb, Calamity's Augur
                    humanlibrary=Valki, God of Lies;Forest
                    ailibrary=Mountain
                    """.trimIndent(),
                )
            val source = board.human.library.card("Valki, God of Lies")
            val originalState = source.currentStateName
            assertSoftly {
                PriorityActionCandidates
                    .query(board.game, board.human)
                    .forCard(source)
                    .casts
                    .map { it.cardStateName } shouldBe listOf(CardStateName.Backside)
                source.currentStateName shouldBe originalState
                source.isInZone(ZoneType.Library) shouldBe true
            }
        }
        test("library land permission obeys the normal land limit") {
            val board =
                startPuzzleAtMain1(
                    """
                    [metadata]
                    Name:Library land permission
                    Goal:Win
                    Turns:4
                    Difficulty:Easy
                    Description:Play the top land.
                    [state]
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanbattlefield=Bolas's Citadel
                    humanlibrary=Forest;Island
                    ailibrary=Mountain
                    """.trimIndent(),
                )

            fun projection() =
                ActionMapper.buildProjectionFromSnapshot(
                    1,
                    SnapshotCapture.run(board.game, board.bridge, "test", 0),
                    board.bridge,
                    PriorityActionCandidates.query(board.game, board.human),
                )
            projection().actions.ofType(ActionType.Play_add3).shouldHaveSize(1)
            board.human.setLandsPlayedThisTurn(1)
            projection().actions.ofType(ActionType.Play_add3).shouldHaveSize(0)
        }
        test("zero-cost cast is meaningful with no mana sources") {
            val board = startWithBoard { _, human, _ -> addCard("Ornithopter", human, ZoneType.Hand) }
            val candidates = PriorityActionCandidates.query(board.game, board.human)
            val projection =
                ActionMapper.buildProjectionFromSnapshot(
                    1,
                    SnapshotCapture.run(board.game, board.bridge, "test", 0),
                    board.bridge,
                    candidates,
                )
            candidates.hasLegalNonManaAction(board.human).shouldBeTrue()
            projection.actions.ofType(ActionType.Cast).shouldHaveSize(1)
        }
        test("land with graveyard permission uses the ordinary play action") {
            val board =
                startPuzzleAtMain1(
                    """
                    [metadata]
                    Name:Graveyard land play
                    Goal:Play the Specified Permanent
                    Turns:1
                    Difficulty:Tutorial
                    Targets:Island
                    Description:Play a permitted land from the graveyard.

                    [state]
                    ActivePlayer=Human
                    ActivePhase=Main1
                    HumanLife=20
                    AILife=20
                    humanbattlefield=Icetill Explorer
                    humangraveyard=Island
                    humanlibrary=Forest
                    ailibrary=Mountain
                    """.trimIndent(),
                )
            val island =
                board.human
                    .getZone(ZoneType.Graveyard)
                    .cards
                    .single()
            val candidates = PriorityActionCandidates.query(board.game, board.human)
            val projection =
                ActionMapper.buildProjectionFromSnapshot(
                    1,
                    SnapshotCapture.run(board.game, board.bridge, "test", 0),
                    board.bridge,
                    candidates,
                )

            assertSoftly {
                candidates.hasLegalNonManaAction(board.human).shouldBeTrue()
                projection.actions.ofType(ActionType.Play_add3).shouldHaveSize(1)
                projection.offers
                    .single { it.action.actionType == ActionType.Play_add3 }
                    .command
                    .shouldBeInstanceOf<PlayerAction.PlayLand>()
                    .cardId shouldBe ForgeCardId(island.id)
            }
        }
        test("graveyard land without permission is not offered") {
            val board = startWithBoard { _, human, _ -> addCard("Island", human, ZoneType.Graveyard) }
            val candidates = PriorityActionCandidates.query(board.game, board.human)
            val projection =
                ActionMapper.buildProjectionFromSnapshot(
                    1,
                    SnapshotCapture.run(board.game, board.bridge, "test", 0),
                    board.bridge,
                    candidates,
                )

            assertSoftly {
                candidates.hasLegalNonManaAction(board.human).shouldBeFalse()
                projection.actions.ofType(ActionType.Play_add3).shouldHaveSize(0)
                projection.actions.inactiveActionsList
                    .filter { it.actionType == ActionType.Play_add3 }
                    .shouldHaveSize(0)
            }
        }
        for (manaAvailable in listOf(false, true)) {
            test("opponent cycling stop requires payable mana: $manaAvailable") {
                val board =
                    startWithBoard { _, human, _ ->
                        addCard("Shark Typhoon", human, ZoneType.Hand)
                        if (manaAvailable) repeat(2) { addCard("Island", human, ZoneType.Battlefield) }
                    }
                val candidates = PriorityActionCandidates.query(board.game, board.human)
                val projection =
                    ActionMapper.buildProjectionFromSnapshot(
                        1,
                        SnapshotCapture.run(board.game, board.bridge, "test", 0),
                        board.bridge,
                        candidates,
                    )
                assertSoftly {
                    if (manaAvailable) {
                        candidates.hasLegalNonManaAction(board.human, isOwnTurn = false).shouldBeTrue()
                        PriorityActionCandidates.hasLegalNonManaAction(board.game, board.human, isOwnTurn = false).shouldBeTrue()
                        projection.actions.ofType(ActionType.Activate_add3).shouldHaveSize(1)
                    } else {
                        candidates.hasLegalNonManaAction(board.human, isOwnTurn = false).shouldBeFalse()
                        PriorityActionCandidates.hasLegalNonManaAction(board.game, board.human, isOwnTurn = false).shouldBeFalse()
                        projection.actions.ofType(ActionType.Activate_add3).shouldHaveSize(0)
                    }
                }
            }
        }
    })

private interface ArmedFault {
    var armed: Boolean
}

/** An activated ability whose listing throws once armed, standing in for a Forge fault on one card. */
private class ListingFault(
    card: Card,
) : AbilityActivated(card, Cost("0", true), null),
    ArmedFault {
    override var armed = false

    override fun setActivatingPlayer(player: Player?) {
        check(!armed || player == null) { "listing fault" }
        super.setActivatingPlayer(player)
    }

    override fun resolve() = Unit
}

/** The same fault on a spell, met while listing a hand card's casts. */
private class CastFault(
    card: Card,
) : Spell(card, Cost("0", true)),
    ArmedFault {
    override var armed = false

    override fun setActivatingPlayer(player: Player?) {
        check(!armed || player == null) { "listing fault" }
        super.setActivatingPlayer(player)
    }

    override fun resolve() = Unit
}
