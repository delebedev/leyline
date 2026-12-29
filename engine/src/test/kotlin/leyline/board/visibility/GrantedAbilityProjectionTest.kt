package leyline.board.visibility

import forge.card.CardStateName
import forge.card.CardType
import forge.game.ability.AbilityKey
import forge.game.card.Card
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.SeatId
import leyline.game.bundle.StateFrameInputCapture
import leyline.game.data.KeywordAbilityIds
import leyline.game.event.FrameEventLog
import leyline.game.event.GameEvent
import leyline.game.event.Zone
import leyline.game.mapping.ActionMapper
import leyline.game.snapshot.GsmSnapshot
import leyline.game.state.AbilityExhaustionFacts
import leyline.testkit.Board
import leyline.testkit.BoardTest
import leyline.testkit.StateMapperShell
import leyline.testkit.detailInt
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.AnnotationType

class GrantedAbilityProjectionTest :
    BoardTest({
        test("equivalent public grants conceal printed slot counts across objects annotations and offers") {
            val (board, cards, _) = grantedBoard()
            val snapshot = GsmSnapshot.capture(board.game, board.bridge, "test", 1)
            cards
                .map {
                    snapshot.boundCards
                        .getValue(ForgeCardId(it.id))
                        .data!!
                        .abilityIds.size
                }.distinct()
                .size shouldBe 2
            val ids =
                cards.map { card ->
                    val iid = board.instanceId(card.id)
                    val gsm = opponentGrantProjection(board)
                    val obj = gsm.gameObjectsList.single { it.instanceId == iid }
                    val row = obj.uniqueAbilitiesList.single()
                    val annotation =
                        gsm.persistentAnnotationsList.single {
                            AnnotationType.AddAbility_af5a in it.typeList &&
                                iid in it.affectedIdsList
                        }
                    val offered = grantOffers(board, card).single().action
                    assertSoftly {
                        obj.grpId shouldBe 3
                        obj.name shouldBe 0
                        obj.isFacedown shouldBe true
                        annotation.detailsList.single { it.key == "UniqueAbilityId" }.valueInt32List shouldBe listOf(row.id)
                        offered.uniqueAbilityId shouldBe row.id
                        offered.abilityGrpId shouldBe row.grpId
                    }
                    row.id to row.grpId
                }
            ids[0] shouldBe ids[1]
            opponentGrantProjection(board)
                .gameObjectsList
                .filter {
                    it.isFacedown
                }.flatMap { it.uniqueAbilitiesList }
                .map { it.id to it.grpId } shouldBe
                ids

            val angel = cards[1]
            val originalId = ids[1].first
            angel.turnFaceUp(false, null) shouldBe true
            board.bridge.invalidateAbilityRegistries(listOf(GameEvent.CardTransformed(ForgeCardId(angel.id), CardStateName.Original)))
            grantOffers(board, angel).single().action.uniqueAbilityId shouldBe originalId
            board.bridge.invalidateAbilityRegistries(
                listOf(GameEvent.ZoneChanged(ForgeCardId(angel.id), Zone.Battlefield, Zone.Battlefield)),
            )
            val restored = opponentGrantProjection(board).gameObjectsList.single { it.instanceId == board.instanceId(angel.id) }
            assertSoftly {
                restored.isFacedown shouldBe false
                restored.uniqueAbilitiesList.single { it.grpId == ids[1].second }.id shouldBe originalId
                restored.uniqueAbilitiesList
                    .map { it.id }
                    .distinct()
                    .size shouldBe restored.uniqueAbilitiesCount
            }
        }

        test("a face-down creature lists the trigger its Equipment gives it and nothing of its own card") {
            lateinit var angel: Card
            lateinit var axe: Card
            val board =
                startWithBoard { _, human, _ ->
                    angel = addCard("Serra Angel", human, ZoneType.Battlefield)
                    axe = addCard("Diamond Pick-Axe", human, ZoneType.Battlefield)
                }
            angel.turnFaceDown() shouldBe true
            axe.attachToEntity(angel, null, true)
            board.game.action.checkStaticAbilities(false)
            val gsm = opponentGrantProjection(board)
            val obj = gsm.gameObjectsList.single { it.instanceId == board.instanceId(angel.id) }
            val row = obj.uniqueAbilitiesList.single()
            val annotation =
                gsm.persistentAnnotationsList.single {
                    AnnotationType.AddAbility_af5a in it.typeList && obj.instanceId in it.affectedIdsList
                }
            assertSoftly {
                obj.isFacedown shouldBe true
                obj.name shouldBe 0
                annotation.detailInt("grpid") shouldBe row.grpId
                annotation.affectorId shouldBe board.instanceId(axe.id)
                board.bridge.cardRepository
                    .findAbilityLocalization(row.grpId)
                    ?.text
                    .orEmpty()
                    .startsWith("Whenever this creature attacks") shouldBe true
            }
        }

        test("the row of a trigger an Equipment gives is hidden while an Aura removes all abilities") {
            lateinit var bears: Card
            lateinit var frogify: Card
            val board =
                startWithBoard { game, human, _ ->
                    bears = addCard("Grizzly Bears", human, ZoneType.Battlefield)
                    addCard("Diamond Pick-Axe", human, ZoneType.Battlefield).attachToEntity(bears, null, true)
                    game.action.checkStaticAbilities(false)
                    frogify = addCard("Frogify", human, ZoneType.Battlefield)
                }

            fun rows(): Pair<Int, Int> {
                board.game.action.checkStaticAbilities(false)
                val gsm = opponentGrantProjection(board)
                val iid = board.instanceId(bears.id)
                return gsm.gameObjectsList.single { it.instanceId == iid }.uniqueAbilitiesCount to
                    gsm.persistentAnnotationsList.count { AnnotationType.AddAbility_af5a in it.typeList && iid in it.affectedIdsList }
            }
            val equipped = rows()
            frogify.attachToEntity(bears, null, true)
            val enchanted = rows()
            frogify.unattachFromEntity(bears, null)
            assertSoftly {
                equipped shouldBe (1 to 1)
                enchanted shouldBe (0 to 0)
                rows() shouldBe (1 to 1)
            }
        }

        test("a mana ability given to a land keeps its row and slot while an effect removes only nonmana abilities") {
            for (name in listOf("Mountain", "Dark Depths")) {
                lateinit var land: Card
                val board =
                    startWithBoard { game, human, _ ->
                        land = addCard(name, human, ZoneType.Battlefield)
                        addCard("Chromatic Lantern", human, ZoneType.Battlefield)
                        game.action.checkStaticAbilities(false)
                        addCard("Blood Sun", human, ZoneType.Battlefield)
                        game.action.checkStaticAbilities(false)
                    }
                val gsm = opponentGrantProjection(board)
                val iid = board.instanceId(land.id)
                val row =
                    gsm.persistentAnnotationsList.single {
                        AnnotationType.AddAbility_af5a in it.typeList && iid in it.affectedIdsList
                    }
                gsm.gameObjectsList
                    .single { it.instanceId == iid }
                    .uniqueAbilitiesList
                    .map { it.id to it.grpId } shouldContain (row.detailInt("UniqueAbilityId") to row.detailInt("grpid"))
            }
        }

        test("ward and type-derived mana rows cannot collide with an explicit public grant") {
            val (board, cards, auras) = grantedBoard()
            cards[1].setCloaked(auras[1].spellAbilities.first())
            cards[0].faceDownState.setType(CardType(listOf("Land", "Forest"), false))
            val gsm = opponentGrantProjection(board)
            val land = gsm.gameObjectsList.single { it.instanceId == board.instanceId(cards[0].id) }
            val cloaked = gsm.gameObjectsList.single { it.instanceId == board.instanceId(cards[1].id) }
            assertSoftly {
                land.uniqueAbilitiesList.map { it.grpId }.toSet() shouldBe setOf(1005, 97312)
                cloaked.uniqueAbilitiesList.map { it.grpId }.toSet() shouldBe setOf(KeywordAbilityIds.WARD_TWO, 97312)
                for (obj in listOf(land, cloaked)) {
                    obj.uniqueAbilitiesList
                        .map { it.id }
                        .distinct()
                        .size shouldBe obj.uniqueAbilitiesCount
                    obj.uniqueAbilitiesList.single { it.grpId == 97312 }.id shouldBe
                        grantOffers(board, cards.single { board.instanceId(it.id) == obj.instanceId }).single().action.uniqueAbilityId
                }
            }
        }

        test("alternative activation snapshots retain the recipient grant identity after replacement") {
            lateinit var recipient: Card
            lateinit var aura: Card
            val board =
                startWithBoard { game, human, _ ->
                    addCard("Gavi, Nest Warden", human, ZoneType.Battlefield)
                    recipient = addCard("Greater Sandwurm", human, ZoneType.Battlefield)
                    aura = addCard("Presence of Gond", human, ZoneType.Battlefield)
                    aura.attachToEntity(recipient, null, true)
                    game.action.checkStaticAbilities(false)
                }
            val iid = board.instanceId(recipient.id)
            val old =
                opponentGrantProjection(board).gameObjectsList.single { it.instanceId == iid }.uniqueAbilitiesList.single {
                    it.grpId ==
                        97312
                }
            aura.unattachFromEntity(recipient, null)
            board.game.action.checkStaticAbilities(false)
            opponentGrantProjection(board)
            aura.attachToEntity(recipient, null, true)
            board.game.action.checkStaticAbilities(false)
            val gsm = opponentGrantProjection(board)
            val snapshot = GsmSnapshot.capture(board.game, board.bridge, "test", 2)
            val occurrences =
                snapshot.objects
                    .getValue(ForgeCardId(recipient.id))
                    .activationOccurrences
                    .getValue(SeatId(1))
            val current =
                gsm.gameObjectsList
                    .single { it.instanceId == iid }
                    .uniqueAbilitiesList
                    .single { it.grpId == 97312 }
            val offered = grantOffers(board, recipient).single { it.action.abilityGrpId == 97312 }.action
            assertSoftly {
                occurrences.count { it.isAlternative } shouldBe 1
                current.id shouldNotBe old.id
                occurrences.single { it.abilityGrpId == 97312 }.uniqueAbilityId shouldBe current.id
                offered.uniqueAbilityId shouldBe current.id
            }
        }

        test("a grant that survives a zone change keeps one identity in the frame") {
            lateinit var recipient: Card
            lateinit var aura: Card
            val board =
                startWithBoard { game, human, _ ->
                    addCard("Gavi, Nest Warden", human, ZoneType.Battlefield)
                    recipient = addCard("Greater Sandwurm", human, ZoneType.Battlefield)
                    aura = addCard("Presence of Gond", human, ZoneType.Battlefield)
                    aura.attachToEntity(recipient, null, true)
                    game.action.checkStaticAbilities(false)
                }
            val fid = ForgeCardId(recipient.id)
            val before = grantOffers(board, recipient).single { it.action.abilityGrpId == 97312 }.action

            // Leave and re-enter the battlefield within one frame; the aura re-applies the same grant.
            board.game.action.moveToHand(recipient, null)
            board.game.action.checkStaticAbilities(false)
            board.game.action.moveToPlay(recipient, null, AbilityKey.newMap())
            aura.attachToEntity(recipient, null, true)
            board.game.action.checkStaticAbilities(false)

            val observation =
                StateFrameInputCapture(board.bridge, "test", 1).captureNeutral(
                    game = board.game,
                    gameStateId = 2,
                    revealForSeat = null,
                    events =
                        StateFrameInputCapture.Events.Supplied(
                            FrameEventLog(
                                listOf(
                                    GameEvent.ZoneChanged(fid, Zone.Battlefield, Zone.Hand),
                                    GameEvent.ZoneChanged(fid, Zone.Hand, Zone.Battlefield),
                                ),
                            ),
                        ),
                )
            val occurrences =
                observation.frame.snapshot.objects
                    .getValue(fid)
                    .activationOccurrences
                    .getValue(SeatId(1))
            val entry =
                observation.frame.effectFacts.grantedAbilityEntries
                    .single { it.forgeCardId == fid }
            val occurrence = occurrences.single { it.abilityGrpId == 97312 }
            assertSoftly {
                occurrences.count { it.isAlternative } shouldBe 1
                occurrence.uniqueAbilityId shouldNotBe null
                occurrence.uniqueAbilityId shouldNotBe before.uniqueAbilityId
                occurrence.uniqueAbilityId shouldBe entry.uniqueAbilityId
            }
        }

        test("retired grants do not regain stale action identities and shutdown clears recipient scope") {
            val (board, cards, auras) = grantedBoard()
            val card = cards[1]
            val aura = auras[1]
            val old = grantOffers(board, card).single().action
            aura.unattachFromEntity(card, null)
            board.game.action.checkStaticAbilities(false)
            opponentGrantProjection(board)
            grantOffers(board, card).size shouldBe 0
            aura.attachToEntity(card, null, true)
            board.game.action.checkStaticAbilities(false)
            val replacement = grantOffers(board, card).single().action
            assertSoftly {
                replacement.uniqueAbilityId shouldNotBe old.uniqueAbilityId
                replacement.abilityGrpId shouldBe old.abilityGrpId
                board.bridge.grantedAbilityIdentityCardIds().shouldNotBeEmpty()
            }
            board.bridge.invalidateAbilityRegistries(listOf(GameEvent.ZoneChanged(ForgeCardId(card.id), Zone.Battlefield, Zone.Hand)))
            grantOffers(board, card).single().action.uniqueAbilityId shouldNotBe replacement.uniqueAbilityId
            board.bridge.shutdown()
            board.bridge.grantedAbilityIdentityCardIds() shouldBe emptySet()
            board.bridge.cachedAbilityRegistryCardIds() shouldBe emptySet()
        }

        test("a granted ward on cost-less client ward rows is published as the source's hidden ward row") {
            val board = startPuzzleAtMain1(THORIN_WARD_PUZZLE)
            val thorinIid =
                board.instanceId(
                    board.human.battlefield
                        .card("Thorin Oakenshield")
                        .id,
                )
            val bannerIid =
                board.instanceId(
                    board.human.battlefield
                        .card("Heraldic Banner")
                        .id,
                )
            val urborg = board.human.hand.card("Urborg, Tomb of Yawgmoth")
            val gsm = board.snapshotDiff(checkSba = true) { board.game.action.moveToPlay(urborg, null, null) }
            val wardGrants =
                gsm.persistentAnnotationsList
                    .filter { AnnotationType.AddAbility_af5a in it.typeList && it.affectorId == thorinIid }
            assertSoftly {
                board.human.hasEnduringStory() shouldBe true
                gsm.annotationsList.count { AnnotationType.GainDesignation in it.typeList } shouldBe 1
                wardGrants.flatMap { it.affectedIdsList }.toSet() shouldBe setOf(thorinIid, bannerIid)
                wardGrants.map { it.detailInt("grpid") }.toSet() shouldBe setOf(THORIN_WARD_ROW)
            }
        }
    })

/** Thorin Oakenshield's hidden ward {1} row, whose cost is only in its text (see thorin_oakenshield.yaml). */
private const val THORIN_WARD_ROW = 143868

/**
 * Urborg entering is Thorin's third qualifying permanent. As a land it gets no ward, so the
 * recipients are only permanents whose identity does not change in the frame.
 */
private val THORIN_WARD_PUZZLE =
    """
    [metadata]
    Name:Thorin ward on client card rows
    Goal:Demo
    Turns:3
    Difficulty:Easy
    Description:Urborg is the third qualifying permanent; Thorin then grants ward 1 to himself and the Banner.

    [state]
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=20
    AILife=20

    humanbattlefield=Thorin Oakenshield;Heraldic Banner
    humanhand=Urborg, Tomb of Yawgmoth
    humanlibrary=Mountain;Mountain;Mountain
    ailibrary=Mountain;Mountain;Mountain
    """.trimIndent()

private fun BoardTest.grantedBoard(): Triple<Board, List<Card>, List<Card>> {
    val cards = mutableListOf<Card>()
    val auras = mutableListOf<Card>()
    val board =
        startWithBoard { _, human, _ ->
            for (name in listOf("Forest", "Serra Angel")) {
                val card = addCard(name, human, ZoneType.Battlefield)
                cards += card
                auras += addCard("Presence of Gond", human, ZoneType.Battlefield)
            }
        }
    cards.zip(auras).forEach { (card, aura) ->
        card.turnFaceDown() shouldBe true
        aura.attachToEntity(card, null, true)
    }
    board.game.action.checkStaticAbilities(false)
    return Triple(board, cards, auras)
}

private fun opponentGrantProjection(board: Board) =
    StateMapperShell
        .buildFromSnapshot(
            snap = GsmSnapshot.capture(board.game, board.bridge, "test", 1),
            gameStateId = 1,
            matchId = "test",
            bridge = board.bridge,
            viewingSeatId = 2,
            effectFacts = board.bridge.materializeEffectProjectionFacts(),
            abilityExhaustionFacts = AbilityExhaustionFacts(),
        ).gsm

private fun grantOffers(
    board: Board,
    card: Card,
) = ActionMapper
    .buildProjectionFromSnapshot(1, GsmSnapshot.capture(board.game, board.bridge, "test", 1), board.bridge)
    .offers
    .filter { it.action.actionType == ActionType.Activate_add3 && it.action.instanceId == board.instanceId(card.id) }
