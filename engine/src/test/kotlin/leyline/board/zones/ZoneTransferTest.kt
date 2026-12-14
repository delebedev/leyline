package leyline.board.zones

import forge.game.GameEntityCounterTable
import forge.game.GameStage
import forge.game.ability.AbilityKey
import forge.game.card.CardDamageTable
import forge.game.card.CardView
import forge.game.card.CounterEnumType
import forge.game.event.GameEventCardDamaged
import forge.game.event.GameEventSpellResolved
import forge.game.phase.PhaseType
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.StackAbilityKey
import leyline.game.codes.DetailKeys
import leyline.game.mapping.ZoneIds
import leyline.game.seedDiffBaseline
import leyline.testkit.BoardTest
import leyline.testkit.annotation
import leyline.testkit.detailInt
import leyline.testkit.detailIntList
import leyline.testkit.findZoneTransfer
import leyline.testkit.gsm
import leyline.testkit.hasEnteredZoneThisTurn
import leyline.testkit.humanPlayer
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType
import wotc.mtgo.gre.external.messaging.Messages.CounterType
import wotc.mtgo.gre.external.messaging.Messages.GameStateMessage
import wotc.mtgo.gre.external.messaging.Messages.Visibility

/**
 * Zone transfer subsystem tests — every zone pair the Arena client expects.
 *
 * Covers: Destroy, Sacrifice, Exile, Bounce, Draw, Discard, Mill, Return,
 * SBA death paths, spell-forced discard, counter annotations, shuffle identity remapping.
 *
 * For PlayLand (Hand→BF), see LandManaTest.
 * For CastSpell/Resolve/Countered (Hand→Stack, Stack→BF/GY), see StackCastResolveTest.
 */
class ZoneTransferTest :
    BoardTest({

        test("an opponent's land play followed by a sacrifice keeps both transfers") {
            val board = startWithBoard { _, _, _ -> }
            val forest = board.addCard("Forest", board.ai, ZoneType.Hand)
            val harrow = board.addCard("Harrow", board.ai, ZoneType.Hand)
            val original = board.instanceId(forest.id)
            val source = board.instanceId(harrow.id)
            val payment = harrow.firstSpellAbility.also { it.activatingPlayer = board.ai }
            val gsm =
                board.snapshotDiff {
                    val land = board.ai.playLand(forest, null)
                    board.game.fireEvent(forge.game.event.GameEventCardSacrificed(land, payment, null))
                    board.game.action.moveToGraveyard(land, payment)
                }

            val ids =
                gsm.assertPublicTransferChain(
                    original,
                    ZoneIds.P2_HAND,
                    ZoneIds.BATTLEFIELD,
                    ZoneIds.P2_GRAVEYARD,
                    "PlayLand",
                    "Sacrifice",
                )
            assertSoftly {
                gsm.gameObjectsList.single { it.instanceId == ids.first }.grpId shouldBe
                    board.bridge.cardRepository.findGrpIdByName("Forest")
                gsm.gameObjectsList.single { it.instanceId == ids.second }.zoneId shouldBe ZoneIds.P2_GRAVEYARD
                gsm.annotationsList
                    .single {
                        AnnotationType.ZoneTransfer_af5a in it.typeList && ids.second in it.affectedIdsList
                    }.affectorId shouldBe
                    source
            }
        }

        test("mill followed by an opponent taking a land publishes the graveyard face only") {
            val board = startWithBoard { _, _, _ -> }
            val farmer = board.addCard("Eccentric Farmer", board.ai, ZoneType.Battlefield)
            val forest = board.addCard("Forest", board.ai, ZoneType.Library)
            val other = board.addCard("Grizzly Bears", board.ai, ZoneType.Library)
            val directDraw = board.addCard("Island", board.ai, ZoneType.Library)
            val original = board.instanceId(forest.id)
            val source = board.instanceId(farmer.id)
            val drawOriginal = board.instanceId(directDraw.id)
            val gsm =
                board.snapshotDiff {
                    val effect =
                        farmer.triggers
                            .single()
                            .overridingAbility
                            .also { it.activatingPlayer = board.ai }
                    val land = board.game.action.moveToGraveyard(forest, effect)
                    board.game.action.moveToGraveyard(other, effect)
                    board.game.action.moveToHand(land, effect.subAbility)
                    board.game.action.moveToHand(directDraw, null)
                }

            val (publicId, hiddenId) =
                gsm.assertPublicTransferChain(original, ZoneIds.P2_LIBRARY, ZoneIds.P2_GRAVEYARD, ZoneIds.P2_HAND, "Mill", "Return")
            assertSoftly {
                gsm.gameObjectsList.single { it.instanceId == publicId }.grpId shouldBe
                    board.bridge.cardRepository.findGrpIdByName("Forest")
                val transfers = gsm.annotationsList.filter { AnnotationType.ZoneTransfer_af5a in it.typeList }
                transfers.filter { it.affectedIdsList.single() in setOf(publicId, hiddenId) }.map { it.affectorId } shouldBe
                    listOf(source, source)
                val otherMill = transfers.single { board.instanceId(other.id) in it.affectedIdsList }
                val returned = transfers.single { hiddenId in it.affectedIdsList }
                transfers.indexOf(otherMill) shouldBeLessThan transfers.indexOf(returned)
                val hand = gsm.zonesList.single { it.zoneId == ZoneIds.P2_HAND }
                hand.objectInstanceIdsList shouldContain hiddenId
                gsm.gameObjectsList.none { it.instanceId == hiddenId && it.grpId != 0 }.shouldBeTrue()
                val draw =
                    gsm.annotationsList.single {
                        AnnotationType.ObjectIdChanged in it.typeList && drawOriginal in it.affectedIdsList
                    }
                gsm.gameObjectsList.none { it.instanceId == draw.detailInt(DetailKeys.NEW_ID) && it.grpId != 0 }.shouldBeTrue()

                board.stateOnlyDiff().diffDeletedInstanceIdsList shouldContain publicId
            }
        }

        test("concealing an exiled card after its move event does not disclose an intermediate face") {
            val board = startWithBoard { _, _, _ -> }
            val island = board.addCard("Island", board.ai, ZoneType.Library)
            val original = board.instanceId(island.id)
            val gsm =
                board.snapshotDiff {
                    val exiled = board.game.action.exile(island, null, AbilityKey.newMap())
                    exiled.turnFaceDown(true)
                    board.game.action.moveToHand(exiled, null)
                }

            val rename = gsm.annotationsList.single { AnnotationType.ObjectIdChanged in it.typeList && original in it.affectedIdsList }
            val final = rename.detailInt(DetailKeys.NEW_ID)
            gsm.findZoneTransfer(final)?.zoneDest shouldBe ZoneIds.P2_HAND
            gsm.gameObjectsList.none { it.grpId == board.bridge.cardRepository.findGrpIdByName("Island") }.shouldBeTrue()
        }

        // protocol: AnnotationOrdering.damage-before-death, DamageDealt.combat-type, ZoneTransfer.post-transfer-id
        test("simultaneous hits use a transient battlefield identity before either creature dies") {
            val board = startWithBoard { _, _, _ -> }
            val returning = board.addCard("Grizzly Bears", board.ai, ZoneType.Graveyard)
            val other = board.addCard("Runeclaw Bear", board.human)
            val original = board.instanceId(returning.id)
            val otherIid = board.instanceId(other.id)
            val game = board.game
            val gsm =
                board.snapshotDiff {
                    val arrived = game.action.moveToPlay(returning, null, AbilityKey.newMap())
                    val assignments =
                        CardDamageTable().apply {
                            put(arrived, other, 2)
                            put(other, arrived, 2)
                        }
                    game.action.dealDamage(true, assignments, CardDamageTable(), GameEntityCounterTable(), null)
                    game.action.checkStateEffects(true)
                }

            val (battlefieldIid, finalIid) =
                gsm.assertPublicTransferChain(
                    original,
                    ZoneIds.P2_GRAVEYARD,
                    ZoneIds.BATTLEFIELD,
                    ZoneIds.P2_GRAVEYARD,
                    "Return",
                    "SBA_Damage",
                )
            val hits = gsm.annotationsList.filter { AnnotationType.DamageDealt_af5a in it.typeList }
            val arrival =
                gsm.annotationsList.single {
                    AnnotationType.ZoneTransfer_af5a in it.typeList &&
                        battlefieldIid in it.affectedIdsList
                }
            val departures =
                gsm.annotationsList.filter {
                    AnnotationType.ObjectIdChanged in it.typeList && it.detailInt(DetailKeys.ORIG_ID) in setOf(battlefieldIid, otherIid)
                }
            assertSoftly {
                hits.map { it.affectorId to it.affectedIdsList.single() }.toSet() shouldBe
                    setOf(battlefieldIid to otherIid, otherIid to battlefieldIid)
                hits.size shouldBe 2
                departures.size shouldBe 2
                gsm.annotationsList.indexOf(arrival) shouldBeLessThan gsm.annotationsList.indexOf(hits.first())
                gsm.annotationsList.indexOf(hits.last()) shouldBeLessThan gsm.annotationsList.indexOf(departures.first())
                gsm.gameObjectsList.single { it.instanceId == finalIid }.zoneId shouldBe ZoneIds.P2_GRAVEYARD
            }
        }

        // protocol: DamageDealt.single-recipient, ZoneTransfer.post-transfer-id
        test("prevented damage emits no hit from the transient identity") {
            val board = startWithBoard { _, _, _ -> }
            val returning = board.addCard("Goblin Piker", board.ai, ZoneType.Graveyard)
            val other = board.addCard("Silver Knight", board.human)
            val original = board.instanceId(returning.id)
            val otherIid = board.instanceId(other.id)
            val game = board.game
            val gsm =
                board.snapshotDiff {
                    val arrived = game.action.moveToPlay(returning, null, AbilityKey.newMap())
                    val assignments =
                        CardDamageTable().apply {
                            put(arrived, other, 2)
                            put(other, arrived, 2)
                        }
                    game.action.dealDamage(true, assignments, CardDamageTable(), GameEntityCounterTable(), null)
                    game.action.checkStateEffects(true)
                }

            val (battlefieldIid, _) =
                gsm.assertPublicTransferChain(
                    original,
                    ZoneIds.P2_GRAVEYARD,
                    ZoneIds.BATTLEFIELD,
                    ZoneIds.P2_GRAVEYARD,
                    "Return",
                    "SBA_Damage",
                )
            val hit = gsm.annotationsList.single { AnnotationType.DamageDealt_af5a in it.typeList }
            assertSoftly {
                hit.affectorId shouldBe otherIid
                hit.affectedIdsList shouldBe listOf(battlefieldIid)
            }
        }

        test("damage to a permanent that leaves and returns keeps the previously published target") {
            val board = startWithBoard { _, _, _ -> }
            val victim = board.addCard("Grizzly Bears", board.ai, ZoneType.Battlefield)
            val attacker = board.addCard("Runeclaw Bear", board.human, ZoneType.Battlefield)
            val original = board.instanceId(victim.id)
            val gsm =
                board.snapshotDiff {
                    board.game.fireEvent(
                        GameEventCardDamaged(CardView.get(victim), CardView.get(attacker), 2, GameEventCardDamaged.DamageType.Normal, true),
                    )
                    moveToBattlefield(board.game.action.moveToGraveyard(victim, null), board.game)
                }

            gsm.annotation(AnnotationType.DamageDealt_af5a).affectedIdsList shouldBe listOf(original)
        }

        // ===================================================================
        // Battlefield exits
        // ===================================================================

        test("Battlefield → Graveyard (Destroy)") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Grizzly Bears", human, ZoneType.Battlefield)
                }
            val (gsm, newId) =
                board.transferCard("Grizzly Bears") { card, g ->
                    destroy(card, g)
                }
            val zt = checkNotNull(gsm.findZoneTransfer(newId))
            assertSoftly {
                zt.category shouldBe "Destroy"
                zt.zoneSrc shouldBe ZoneIds.BATTLEFIELD
                zt.zoneDest shouldBe ZoneIds.P1_GRAVEYARD
            }
            gsm.hasEnteredZoneThisTurn(newId).shouldBeTrue()
        }

        test("Battlefield → Graveyard (Sacrifice)") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Grizzly Bears", human, ZoneType.Battlefield)
                }
            val (gsm, newId) =
                board.transferCard("Grizzly Bears") { card, g ->
                    g.fireEvent(forge.game.event.GameEventCardSacrificed(CardView.get(card)))
                    g.action.moveToGraveyard(card, null)
                }
            checkNotNull(gsm.findZoneTransfer(newId)).category shouldBe "Sacrifice"
        }

        test("Battlefield → Exile") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Grizzly Bears", human, ZoneType.Battlefield)
                }
            val (gsm, newId) =
                board.transferCard("Grizzly Bears") { card, g ->
                    exile(card, g)
                }
            checkNotNull(gsm.findZoneTransfer(newId)).category shouldBe "Exile"
        }

        test("Battlefield → Hand (Return)") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Grizzly Bears", human, ZoneType.Battlefield)
                }
            val (gsm, newId) =
                board.transferCard("Grizzly Bears") { card, g ->
                    g.action.moveToHand(card, null)
                }
            checkNotNull(gsm.findZoneTransfer(newId)).category shouldBe "Return"
        }

        // ===================================================================
        // Library exits
        // ===================================================================

        test("Library → Hand (Draw)") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Forest", human, ZoneType.Library)
                }
            val (gsm, newId) =
                board.transferCard("Forest") { _, g ->
                    g.humanPlayer.drawCard()
                }
            checkNotNull(gsm.findZoneTransfer(newId)).category shouldBe "Draw"
        }

        test("Library → Graveyard (Mill)") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Forest", human, ZoneType.Library)
                }
            val (gsm, newId) =
                board.transferCard("Forest") { card, g ->
                    g.action.moveToGraveyard(card, null)
                }
            checkNotNull(gsm.findZoneTransfer(newId)).category shouldBe "Mill"
        }

        test("Library → Graveyard (Surveil) — category and affectorId") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Grizzly Bears", human, ZoneType.Library)
                    addCard("Wary Thespian", human, ZoneType.Battlefield)
                }
            val source =
                board.game.humanPlayer
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .first { it.name == "Wary Thespian" }
            // Pre-register the source card's ability instanceId (normally done when ability goes on stack)
            val abilityForgeId = StackAbilityKey.FromCard(ForgeCardId(source.id))
            board.bridge.getOrAllocInstanceId(abilityForgeId)

            val (gsm, newId) =
                board.transferCard("Grizzly Bears") { card, g ->
                    // Order matters: moveToGraveyard fires CardMilled, then CardSurveiled
                    // overwrites. Matches production order in Player.surveil().
                    g.action.moveToGraveyard(card, null)
                    g.fireEvent(forge.game.event.GameEventCardSurveiled(card, source))
                }
            val zt = checkNotNull(gsm.findZoneTransfer(newId))
            zt.category shouldBe "Surveil"
            // TODO: affectorId should be source card's ability instance, but at board
            // level the detector can't resolve it (forgeCardId lookup mismatch after
            // realloc). Covered by session-tier surveil flow. Fix when adding more
            // affectorId tests to ZoneTransferTest.
        }

        test("Library → Exile") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Forest", human, ZoneType.Library)
                }
            val (gsm, newId) =
                board.transferCard("Forest") { card, g ->
                    exile(card, g)
                }
            checkNotNull(gsm.findZoneTransfer(newId)).category shouldBe "Exile"
        }

        // ===================================================================
        // Hand exits
        // ===================================================================

        test("Hand → Graveyard (Discard)") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Lightning Bolt", human, ZoneType.Hand)
                }
            val (gsm, newId) =
                board.transferCard("Lightning Bolt") { card, g ->
                    g.humanPlayer.discard(card, null, false, AbilityKey.newMap())
                }
            checkNotNull(gsm.findZoneTransfer(newId)).category shouldBe "Discard"
            board.game.humanPlayer
                .getZone(ZoneType.Graveyard)
                .cards
                .any { it.name == "Lightning Bolt" }
                .shouldBeTrue()
        }

        test("Hand → Exile") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Forest", human, ZoneType.Hand)
                }
            val (gsm, newId) =
                board.transferCard("Forest") { card, g ->
                    exile(card, g)
                }
            checkNotNull(gsm.findZoneTransfer(newId)).category shouldBe "Exile"
        }

        // ===================================================================
        // Return paths
        // ===================================================================

        test("Exile → Battlefield (Return + EnteredZoneThisTurn)") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Grizzly Bears", human, ZoneType.Exile)
                }
            val (gsm, newId) =
                board.transferCard("Grizzly Bears") { card, g ->
                    moveToBattlefield(card, g)
                }
            checkNotNull(gsm.findZoneTransfer(newId)).category shouldBe "Return"
            gsm.hasEnteredZoneThisTurn(newId).shouldBeTrue()
        }

        test("Graveyard → Battlefield (Return + EnteredZoneThisTurn)") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Grizzly Bears", human, ZoneType.Graveyard)
                }
            val (gsm, newId) =
                board.transferCard("Grizzly Bears") { card, g ->
                    moveToBattlefield(card, g)
                }
            checkNotNull(gsm.findZoneTransfer(newId)).category shouldBe "Return"
            gsm.hasEnteredZoneThisTurn(newId).shouldBeTrue()
        }

        test("a creature given to the opponent before its enters trigger is checked triggers for its controller as it entered") {
            val board =
                startWithBoard { game, human, ai ->
                    game.age = GameStage.Play
                    game.phaseHandler.devModeSet(PhaseType.MAIN1, human)
                    addCard("Impassioned Orator", human, ZoneType.Battlefield)
                    addCard("Impassioned Orator", ai, ZoneType.Battlefield)
                    addCard("Grizzly Bears", human, ZoneType.Graveyard)
                }
            val game = board.game
            game.triggerHandler.resetActiveTriggers()
            // While the stack is frozen the trigger waits; control changes before it is checked.
            val (gsm, newId) =
                board.transferCard("Grizzly Bears") { card, g ->
                    g.stack.freezeStack(null)
                    moveToBattlefield(card, g)
                    val entered = g.getCardState(card)
                    entered.setController(board.ai, g.nextTimestamp)
                    g.action.controllerChangeZoneCorrection(entered)
                    g.stack.unfreezeStack()
                    g.stack.addAllTriggeredAbilitiesToStack()
                }
            assertSoftly {
                checkNotNull(gsm.findZoneTransfer(newId)).category shouldBe "Return"
                board.ai.battlefield.card("Grizzly Bears")
                game.stack.size() shouldBe 1
                game.stack.peekAbility().hostCard shouldBe board.human.battlefield.card("Impassioned Orator")
            }
        }

        test("Graveyard → Hand (Return)") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Grizzly Bears", human, ZoneType.Graveyard)
                }
            val (gsm, newId) =
                board.transferCard("Grizzly Bears") { card, g ->
                    g.action.moveToHand(card, null)
                }
            checkNotNull(gsm.findZoneTransfer(newId)).category shouldBe "Return"
        }

        // ===================================================================
        // SBA death paths
        // ===================================================================

        test("losing the last counter on a 0/0 is a zero-toughness state-based action") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Walking Ballista", human, ZoneType.Battlefield)
                        .addCounterInternal(CounterEnumType.P1P1, 1, human, true, null, AbilityKey.newMap())
                }
            val (gsm, newId) =
                board.transferCard("Walking Ballista", checkSba = true) { card, _ ->
                    card.subtractCounter(CounterEnumType.P1P1, 1, null)
                }
            checkNotNull(gsm.findZoneTransfer(newId)).category shouldBe "SBA_ZeroToughness"
        }

        test("lethal damage to a 0/0 with a counter uses its battlefield toughness") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Walking Ballista", human, ZoneType.Battlefield)
                        .addCounterInternal(CounterEnumType.P1P1, 1, human, true, null, AbilityKey.newMap())
                }
            val (gsm, newId) =
                board.transferCard("Walking Ballista", checkSba = true) { card, _ ->
                    card.damage = card.netToughness
                }
            checkNotNull(gsm.findZoneTransfer(newId)).category shouldBe "SBA_Damage"
        }

        test("losing a lord during state-based actions uses the next pass's toughness") {
            val board = startWithBoard { _, _, _ -> }
            val lord = board.addCard("Chief of the Foundry", board.ai)
            val ballista = board.addCard("Walking Ballista", board.ai)
            val attacker = board.addCard("Centaur Courser", board.human)
            val game = board.game
            game.action.checkStaticAbilities()
            ballista.netToughness shouldBe 1
            val gsm =
                board.snapshotDiff(checkSba = true) {
                    val assignments = CardDamageTable().apply { put(attacker, lord, 3) }
                    game.action.dealDamage(true, assignments, CardDamageTable(), GameEntityCounterTable(), null)
                }

            assertSoftly {
                checkNotNull(gsm.findZoneTransfer(board.instanceId(lord.id))).category shouldBe "SBA_Damage"
                checkNotNull(gsm.findZoneTransfer(board.instanceId(ballista.id))).category shouldBe "SBA_ZeroToughness"
            }
        }

        test("a zero-toughness death precedes the lethal damage SBA it causes") {
            val board = startWithBoard { _, _, _ -> }
            val lord = board.addCard("Lord of the Accursed", board.ai)
            val corpse = board.addCard("Walking Corpse", board.ai)
            val game = board.game
            game.action.checkStaticAbilities()
            corpse.damage = 2
            corpse.netToughness shouldBe 3
            val gsm = board.snapshotDiff(checkSba = true) { lord.baseToughness = 0 }
            val lordIid = board.instanceId(lord.id)
            val corpseIid = board.instanceId(corpse.id)
            val transfers = gsm.annotationsList.filter { AnnotationType.ZoneTransfer_af5a in it.typeList }

            assertSoftly {
                checkNotNull(gsm.findZoneTransfer(lordIid)).category shouldBe "SBA_ZeroToughness"
                checkNotNull(gsm.findZoneTransfer(corpseIid)).category shouldBe "SBA_Damage"
                transfers.map { it.affectedIdsList.single() } shouldBe listOf(lordIid, corpseIid)
            }
        }

        test("SBA: deathtouch damage → SBA_Deathtouch") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Grizzly Bears", human, ZoneType.Battlefield)
                }
            val (gsm, newId) =
                board.transferCard("Grizzly Bears", checkSba = true) { card, g ->
                    card.damage = 1
                    card.setHasBeenDealtDeathtouchDamage(true)
                    g.fireEvent(
                        GameEventCardDamaged(
                            CardView.get(card),
                            CardView.get(card),
                            1,
                            GameEventCardDamaged.DamageType.Deathtouch,
                            false,
                        ),
                    )
                }
            checkNotNull(gsm.findZoneTransfer(newId)).category shouldBe "SBA_Deathtouch"
        }

        // ===================================================================
        // Multi-card & contamination
        // ===================================================================

        test("multiple discards all produce Discard category") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Lightning Bolt", human, ZoneType.Hand)
                    addCard("Giant Growth", human, ZoneType.Hand)
                }
            val hand =
                board.game.humanPlayer
                    .getZone(ZoneType.Hand)
                    .cards
                    .toList()

            val gsm =
                board.snapshotDiff {
                    for (card in hand) board.game.humanPlayer.discard(card, null, false, AbilityKey.newMap())
                }

            for (card in hand) {
                checkNotNull(gsm.findZoneTransfer(board.instanceId(card.id))).category shouldBe "Discard"
            }
        }

        test("SpellResolved does not contaminate exile category") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Grizzly Bears", human, ZoneType.Battlefield)
                    addCard("Swords to Plowshares", human, ZoneType.Hand)
                }
            val creature =
                board.game.humanPlayer
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .first { it.isCreature }
            val spell =
                board.game.humanPlayer
                    .getZone(ZoneType.Hand)
                    .cards
                    .first()

            val gsm =
                board.snapshotDiff {
                    board.game.fireEvent(GameEventSpellResolved(spell.firstSpellAbility, false))
                    exile(creature, board.game)
                }

            checkNotNull(gsm.findZoneTransfer(board.instanceId(creature.id))).category shouldBe "Exile"
        }

        test("SpellResolved does not contaminate discard category") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Mind Rot", human, ZoneType.Hand)
                    addCard("Lightning Bolt", human, ZoneType.Hand)
                }
            val hand =
                board.game.humanPlayer
                    .getZone(ZoneType.Hand)
                    .cards
                    .toList()
            val spell = hand[0]
            val target = hand[1]

            val gsm =
                board.snapshotDiff {
                    board.game.fireEvent(GameEventSpellResolved(spell.firstSpellAbility, false))
                    board.game.humanPlayer.discard(target, null, false, AbilityKey.newMap())
                }

            checkNotNull(gsm.findZoneTransfer(board.instanceId(target.id))).category shouldBe "Discard"
        }

        // ===================================================================
        // Counter annotations
        // ===================================================================

        test("counter added — type and amount") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Grizzly Bears", human, ZoneType.Battlefield)
                }
            val creature =
                board.game.humanPlayer
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .first { it.isCreature }

            val gsm =
                board.snapshotDiff {
                    creature.addCounterInternal(CounterEnumType.P1P1, 2, board.game.humanPlayer, true, null, AbilityKey.newMap())
                }

            val ann = gsm.annotation(AnnotationType.CounterAdded)
            ann.detailInt("counter_type") shouldBe CounterType.P1P1.number
            ann.detailInt("transaction_amount") shouldBe 2
        }

        test("counter removed — amount") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Grizzly Bears", human, ZoneType.Battlefield)
                }
            val creature =
                board.game.humanPlayer
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .first { it.isCreature }

            creature.addCounterInternal(CounterEnumType.P1P1, 3, board.game.humanPlayer, true, null, AbilityKey.newMap())
            board.bridge.seedDiffBaseline(board.game, board.counter.currentGsId())
            board.bridge.closeFrame()

            val gsm =
                board.snapshotDiff {
                    creature.subtractCounter(CounterEnumType.P1P1, 2, board.game.humanPlayer)
                }

            gsm.annotation(AnnotationType.CounterRemoved).detailInt("transaction_amount") shouldBe 2
        }

        // ===================================================================
        // Shuffle
        // ===================================================================

        test("shuffle — remaps library identities") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Forest", human, ZoneType.Library)
                    addCard("Forest", human, ZoneType.Library)
                }

            val gsm = board.snapshotDiff { board.game.humanPlayer.shuffle(null) }

            val shuffle = gsm.annotation(AnnotationType.Shuffle)
            val oldIds = shuffle.detailIntList("OldIds")
            val newIds = shuffle.detailIntList("NewIds")
            val projectedLibraryIds =
                board.game.humanPlayer
                    .getZone(ZoneType.Library)
                    .cards
                    .map { board.bridge.instanceId(it.id) }
            assertSoftly {
                shuffle.affectorId shouldBe 0
                oldIds.size shouldBe 2
                newIds.size shouldBe 2
                oldIds.toSet().intersect(newIds.toSet()) shouldBe emptySet()
                projectedLibraryIds shouldBe newIds
            }
        }
    })

// protocol: ZoneTransfer.single-object ZoneTransfer.post-transfer-id ObjectIdChanged.precedes-transfer ObjectIdChanged.limbo
private fun GameStateMessage.assertPublicTransferChain(
    original: Int,
    source: Int,
    middle: Int,
    destination: Int,
    firstCategory: String,
    secondCategory: String,
): Pair<Int, Int> {
    val changes = annotationsList.filter { AnnotationType.ObjectIdChanged in it.typeList }
    val firstRename = changes.single { it.detailInt(DetailKeys.ORIG_ID) == original }
    val intermediate = firstRename.detailInt(DetailKeys.NEW_ID)
    val secondRename = changes.single { it.detailInt(DetailKeys.ORIG_ID) == intermediate }
    val final = secondRename.detailInt(DetailKeys.NEW_ID)
    setOf(original, intermediate, final).size shouldBe 3
    val transfers = annotationsList.filter { AnnotationType.ZoneTransfer_af5a in it.typeList }
    val firstTransfer = transfers.single { it.affectedIdsList == listOf(intermediate) }
    val secondTransfer = transfers.single { it.affectedIdsList == listOf(final) }
    val ordered = listOf(firstRename, firstTransfer, secondRename, secondTransfer).map(annotationsList::indexOf)
    ordered shouldBe ordered.sorted()
    assertSoftly {
        with(checkNotNull(findZoneTransfer(intermediate))) {
            zoneSrc shouldBe source
            zoneDest shouldBe middle
            category shouldBe firstCategory
        }
        with(checkNotNull(findZoneTransfer(final))) {
            zoneSrc shouldBe middle
            zoneDest shouldBe destination
            category shouldBe secondCategory
        }
        val header = gameObjectsList.single { it.instanceId == intermediate }
        header.zoneId shouldBe ZoneIds.LIMBO
        header.visibility shouldBe Visibility.Public
        val zoneIds = zonesList.single { it.zoneId == ZoneIds.LIMBO }.objectInstanceIdsList
        zoneIds shouldContain original
        zoneIds shouldContain intermediate
        zoneIds shouldNotContain final
        zonesList.none { it.zoneId != ZoneIds.LIMBO && intermediate in it.objectInstanceIdsList }.shouldBeTrue()
    }
    return intermediate to final
}
