package leyline.game.snapshot

import forge.card.CardStateName
import forge.card.GamePieceType
import forge.deck.Deck
import forge.game.ability.SpellAbilityEffect
import forge.game.card.Card
import forge.game.card.CardFactory
import forge.game.phase.PhaseType
import forge.game.player.Player
import forge.game.trigger.TriggerHandler
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import leyline.bridge.bootstrap.ForgeGames
import leyline.bridge.types.ForgeCardId
import leyline.config.ARCHENEMY_COMMANDER
import leyline.game.mapping.ObjectMapper
import leyline.game.mapping.ZoneIds
import leyline.game.state.GameBridge
import leyline.testkit.BoardTest
import leyline.testkit.FixturePinned
import leyline.testkit.TestCardRegistry
import leyline.testkit.humanPlayer
import wotc.mtgo.gre.external.messaging.Messages.GameObjectType
import wotc.mtgo.gre.external.messaging.Messages.Visibility

@FixturePinned
class SnapshotCaptureTest :
    BoardTest({

        test("only the first upkeep of a two-player game leads past the draw step") {
            // protocol: Messages.next-step
            val board = startWithBoard { _, _, _ -> }

            fun nextFromUpkeep(turn: Int): PhaseType? {
                board.game.phaseHandler.devModeSet(PhaseType.UPKEEP, board.human, false, turn)
                return SnapshotCapture.run(board.game, board.bridge, "test", 1).phase.next
            }

            assertSoftly {
                nextFromUpkeep(turn = 1) shouldBe PhaseType.MAIN1
                nextFromUpkeep(turn = 2) shouldBe PhaseType.DRAW
            }
        }

        test("the Archenemy's first upkeep leads to its draw step") {
            // protocol: Messages.next-step
            val game = ForgeGames.createDeckGame(List(4) { Deck() }, ARCHENEMY_COMMANDER)
            val preview = GameBridge(cardRepository = TestCardRegistry.repo)
            preview.wrapGame(game)
            try {
                game.phaseHandler.devModeSet(PhaseType.UPKEEP, game.players.last(), false, 1)

                SnapshotCapture.run(game, preview, "test", 1).phase.next shouldBe PhaseType.DRAW
            } finally {
                preview.shutdown()
            }
        }

        test("named emblem projects its hidden ability without source card characteristics") {
            lateinit var emblem: Card
            lateinit var source: Card
            val board =
                startWithBoard { game, human, _ ->
                    source = addCard("Sephiroth, Fabled SOLDIER", human, ZoneType.Battlefield)
                    source.setState(CardStateName.Backside, false)
                    emblem = SpellAbilityEffect.createEffect(null, source, human, "Emblem — Test", null, game.nextTimestamp)
                    emblem.setSVar("Drain", "DB$ LoseLife | ValidTgts$ Opponent | LifeAmount$ 1")
                    emblem.addTrigger(
                        TriggerHandler.parseTrigger(
                            "Mode$ ChangesZone | ValidCard$ Creature | Origin$ Battlefield | " +
                                "Destination$ Graveyard | Execute$ Drain | TriggerZones$ Command",
                            emblem,
                            true,
                        ),
                    )
                    human.getZone(ZoneType.Command).add(emblem)
                }
            val snapshot = SnapshotCapture.run(board.game, board.bridge, "test", 1)
            val card = snapshot.objects.getValue(ForgeCardId(emblem.id))
            val objectInfo = ObjectMapper.buildFromSnapshot(card, board.instanceId(emblem.id), ZoneIds.COMMAND, 1, board.bridge.cardProto)
            assertSoftly {
                snapshot.zones.getValue(ZoneIds.COMMAND).contents shouldContain ForgeCardId(emblem.id)
                card.isProjectable shouldBe true
                card.grpId shouldBe 2
                objectInfo.type shouldBe GameObjectType.Emblem
                objectInfo.visibility shouldBe Visibility.Public
                objectInfo.objectSourceGrpId shouldBe 95976
                objectInfo.parentId shouldBe board.instanceId(source.id)
                objectInfo.overlayGrpId shouldBe 2
                objectInfo.name shouldBe 1
                objectInfo.uniqueAbilitiesList.map { it.grpId } shouldBe listOf(189224)
                objectInfo.cardTypesList shouldBe emptyList()
                objectInfo.colorList shouldBe emptyList()
                objectInfo.hasPower() shouldBe false
                objectInfo.hasToughness() shouldBe false
            }
        }

        test("Puzzle-Goal-style EFFECT in Command zone: snapshot captures with grpId=0, no throw") {
            val (b, game, _) =
                startWithBoard { g, human, _ ->
                    addCard("Grizzly Bears", human, ZoneType.Battlefield)

                    // Mirror forge.gamemodes.puzzle.Puzzle — synthetic engine goal card.
                    // forgeId=-1 signals "not a real card"; GamePieceType.EFFECT signals
                    // "engine bookkeeping, no wire identity".
                    val goal = Card(-1, g)
                    goal.owner = human
                    goal.name = "Puzzle Goal"
                    goal.gamePieceType = GamePieceType.EFFECT
                    human.getZone(ZoneType.Command).add(goal)
                }

            val snap = SnapshotCapture.run(game, b, "test", 0)

            val goalFid = ForgeCardId(-1)
            assertSoftly {
                snap.objects[goalFid]?.grpId shouldBe 0
                snap.objects[goalFid]?.name shouldBe "Puzzle Goal"
                snap.objects[goalFid]?.isProjectable shouldBe false
            }

            // Sanity: real card still resolves to a real grpId.
            val bearsCard =
                game.humanPlayer
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .first { it.name == "Grizzly Bears" }
            val bearsSnap = snap.objects.getValue(ForgeCardId(bearsCard.id))
            bearsSnap.grpId shouldBeGreaterThan 0
        }

        test("Effect helper with source is omitted from snapshot zones and objects") {
            val (b, game, _) =
                startWithBoard { g, human, _ ->
                    val source = addCard("Grizzly Bears", human, ZoneType.Graveyard)

                    val helper = Card(198, g)
                    helper.owner = human
                    helper.name = "Grizzly Bears's Effect"
                    helper.gamePieceType = GamePieceType.EFFECT
                    helper.setEffectSource(source)
                    human.getZone(ZoneType.Battlefield).add(helper)
                }

            val snap = SnapshotCapture.run(game, b, "test", 0)
            val helperFid = ForgeCardId(198)

            assertSoftly {
                snap.zones.getValue(ZoneIds.BATTLEFIELD).contents shouldBe emptyList()
                snap.zones.getValue(ZoneIds.BATTLEFIELD).contents shouldNotContain helperFid
                snap.objects.keys shouldNotContain helperFid
            }
        }

        test("snapshot freezes state-zone projection facts") {
            lateinit var forest: Card
            lateinit var source: Card
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    human.setLife(13, null)
                    source = addCard("Grizzly Bears", human, ZoneType.Graveyard)
                    forest = addCard("Forest", human, ZoneType.Battlefield)
                    forest.setEffectSource(source)
                }

            val snap = SnapshotCapture.run(game, b, "test", 0)
            val forestSnap = snap.objects.getValue(ForgeCardId(forest.id))

            assertSoftly {
                forestSnap.isProjectable shouldBe true
                forestSnap.basicLandManaAbilityGrpId shouldBe 1005
                forestSnap.effectSourceForgeCardId shouldBe ForgeCardId(source.id)
                forestSnap.owner.value shouldBe 1
                forestSnap.controller.value shouldBe 1
                snap.seats.single { it.seatId.value == 1 }.life shouldBe 13
            }
        }

        test("snapshot freezes live Paradigm membership") {
            lateinit var paradigm: Card
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    paradigm = addCard("Germination Practicum", human, ZoneType.Hand)
                }

            val snap = SnapshotCapture.run(game, b, "test", 0)

            snap.objects.getValue(ForgeCardId(paradigm.id)).hasParadigmKeyword shouldBe true
        }

        test("copied spell remains projectable as a distinct stack card") {
            val board =
                startWithBoard { _, player, _ ->
                    addCard("Grizzly Bears", player, ZoneType.Hand)
                }
            val source =
                board.human
                    .getZone(ZoneType.Hand)
                    .cards
                    .single()
            val original = source.firstSpellAbility.also { it.activatingPlayer = board.human }
            board.game.stack.addAndUnfreeze(original)
            val copy = CardFactory.copySpellAbilityAndPossiblyHost(original, original, board.human)
            board.game.stack.addAndUnfreeze(copy)
            val copyId = ForgeCardId(copy.hostCard.id)
            val snap = SnapshotCapture.run(board.game, board.bridge, "test", 0)

            assertSoftly {
                snap.zones.getValue(ZoneIds.STACK).contents shouldContain copyId
                snap.objects.getValue(copyId).isProjectable shouldBe true
                copyId shouldNotBe ForgeCardId(source.id)
            }
        }

        test("discarded snapshot capture does not advance token or instance identity") {
            lateinit var token: Card
            val (bridge, game, _) =
                startWithBoard { _, human, _ ->
                    val creator = addCard("Forest", human, ZoneType.Battlefield)
                    token = addCard("Grizzly Bears", human, ZoneType.Battlefield)
                    token.setGamePieceType(GamePieceType.TOKEN)
                    token.tokenSpawningAbility = creator.manaAbilities.single()
                }
            bridge.replaceProjectionStateForTest(bridge.projectionStateSnapshot().copy(tokenGrpIds = emptyMap()))
            val before = bridge.projectionStateSnapshot()

            val (_, tentative) =
                bridge.editProjection(before) {
                    SnapshotCapture.run(game, bridge, "test", 1)
                }
            val tokenIid =
                tentative.identities.keyToInstanceId
                    .getValue(ForgeCardId(token.id))
                    .value

            assertSoftly {
                tentative.tokenGrpIds.keys shouldBe setOf(tokenIid)
                bridge.projectionStateSnapshot() shouldBe before
            }
        }

        test("tentative companion capture uses its allocated identity without committing it") {
            val board = startWithBoard { _, _, _ -> }
            val companion = addCard("Lurrus of the Dream-Den", board.human, ZoneType.Command)
            board.human.getZone(ZoneType.Command).add(Player.createCompanionEffect(companion))
            val forgeId = ForgeCardId(companion.id)
            val prior = board.bridge.projectionStateSnapshot()

            val (snapshot, tentative) =
                board.bridge.editProjection(prior) {
                    SnapshotCapture.run(board.game, board.bridge, "test", 1)
                }
            val companionSnapshot = snapshot.seats.single { it.seatId.value == 1 }.companion!!
            assertSoftly {
                companionSnapshot.originalInstanceId shouldBe
                    tentative.identities.keyToInstanceId
                        .getValue(forgeId)
                        .value
                companionSnapshot.available shouldBe true
                board.bridge.projectionStateSnapshot() shouldBe prior
                board.bridge.peekInstanceId(forgeId) shouldBe null
            }
        }

        test("companion snapshot retains original identity after tentative reallocation") {
            val board = startWithBoard { _, _, _ -> }
            val companion = addCard("Lurrus of the Dream-Den", board.human, ZoneType.Command)
            board.human.getZone(ZoneType.Command).add(Player.createCompanionEffect(companion))
            val forgeId = ForgeCardId(companion.id)
            val original = board.bridge.getOrAllocInstanceId(forgeId)
            val prior = board.bridge.projectionStateSnapshot()

            val (snapshot, tentative) =
                board.bridge.editProjection(prior) {
                    board.bridge.reallocInstanceId(forgeId)
                    SnapshotCapture.run(board.game, board.bridge, "test", 1)
                }
            assertSoftly {
                snapshot.seats
                    .single { it.seatId.value == 1 }
                    .companion!!
                    .originalInstanceId shouldBe original.value
                tentative.identities.keyToInstanceId.getValue(forgeId) shouldNotBe original
                board.bridge.projectionStateSnapshot() shouldBe prior
            }
        }
    })
