package leyline.bridge

import forge.game.card.Card
import forge.game.phase.PhaseType
import forge.game.player.Player
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import leyline.game.mapping.ActionMapper
import leyline.game.snapshot.SnapshotCapture
import leyline.testkit.BoardTest
import leyline.testkit.ofType
import wotc.mtgo.gre.external.messaging.Messages.ActionType

class OpponentActivationCandidatesTest :
    BoardTest({
        test("only a payable Goat activation at sorcery speed makes its opponent stop") {
            val board =
                startWithBoard { _, human, ai ->
                    addCard("Forest", human, ZoneType.Battlefield)
                    addCard("Oft-Nabbed Goat", ai, ZoneType.Battlefield)
                    addCard("Swamp", ai, ZoneType.Battlefield)
                }
            val game = board.game
            val human = board.human
            val ai = board.ai
            val land = board.human.battlefield.card("Forest")

            fun stops(player: Player): Pair<Boolean, Boolean> =
                PriorityActionCandidates.query(game, player).hasLegalNonManaAction(player) to
                    PriorityActionCandidates.hasLegalNonManaAction(game, player)

            assertSoftly {
                game.phaseHandler.devModeSet(PhaseType.MAIN1, ai)
                stops(ai) shouldBe (false to false)
                stops(human) shouldBe (false to false)

                game.phaseHandler.devModeSet(PhaseType.UPKEEP, human)
                stops(human) shouldBe (false to false)
                game.phaseHandler.devModeSet(PhaseType.MAIN1, human)
                land.setTapped(true)
                stops(human) shouldBe (false to false)
                land.setTapped(false)
                stops(human) shouldBe (true to true)
            }
        }

        test("Fan Favorite reaches the active offers without probing ordinary opponent permanents") {
            lateinit var favorite: Card
            lateinit var ordinary: List<Card>
            val board =
                startWithBoard { _, human, ai ->
                    repeat(2) { addCard("Forest", human, ZoneType.Battlefield) }
                    favorite = addCard("Fan Favorite", ai, ZoneType.Battlefield)
                    ordinary =
                        List(16) { addCard("Pestilence", ai, ZoneType.Battlefield) } +
                        addCard("Swamp", ai, ZoneType.Battlefield)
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
                ordinary.filter { it in candidates } shouldBe emptyList()
                projection.actions
                    .ofType(ActionType.Activate_add3)
                    .single()
                    .instanceId shouldBe board.instanceId(favorite.id)
                projection.actions
                    .ofType(ActionType.ActivateMana)
                    .map { it.instanceId }
                    .toSet() shouldBe
                    board.human
                        .getCardsIn(ZoneType.Battlefield)
                        .map { board.instanceId(it.id) }
                        .toSet()
            }
        }
    })
