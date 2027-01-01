package leyline.game.bundle

import forge.game.card.Card
import forge.game.card.CardFactory
import forge.game.cost.Cost
import forge.game.event.GameEventCardChangeZone
import forge.game.player.Player
import forge.game.spellability.AbilityActivated
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.SeatId
import leyline.game.event.FrameEventLog
import leyline.game.event.GameEvent
import leyline.game.mapping.ZoneIds
import leyline.testkit.BoardTest
import leyline.testkit.humanPlayer
import wotc.mtgo.gre.external.messaging.Messages.GameStateUpdate

class StateFrameInputCaptureTest :
    BoardTest({
        test("registry lookup uses the first live identity and includes inbound tokens but not eliminated seats") {
            val (bridge, game) =
                startWithBoard { _, human, _ ->
                    addCard("Forest", human, ZoneType.Hand)
                }
            val player = game.humanPlayer
            val first = player.getZone(ZoneType.Hand).cards.single()
            val duplicate = Card(first.id, game)
            val inbound = Card(game.nextCardId(), game)
            val eliminated = checkNotNull(bridge.getPlayer(SeatId(2)))
            game.onPlayerLost(eliminated)
            player.addInboundToken(duplicate)
            player.addInboundToken(inbound)
            val stranded = Card(game.nextCardId(), game)
            eliminated.addInboundToken(stranded)

            val firstId = ForgeCardId(first.id)
            val inboundId = ForgeCardId(inbound.id)
            val strandedId = ForgeCardId(stranded.id)
            val missingId = ForgeCardId(Int.MAX_VALUE)
            val found = bridge.findCardsForRegistryPrewarm(setOf(firstId, inboundId, strandedId, missingId))
            assertSoftly {
                (first == duplicate && first !== duplicate) shouldBe true
                (found[firstId] === first) shouldBe true
                (found[inboundId] === inbound) shouldBe true
                (eliminated in game.registeredPlayers && eliminated !in game.players) shouldBe true
                found[strandedId] shouldBe null
                found[missingId] shouldBe null
            }
        }

        test("sideboard and merged objects still come from their zone fallback") {
            val (bridge, game) =
                startWithBoard { _, human, _ ->
                    addCard("Island", human, ZoneType.Sideboard)
                    addCard("Grizzly Bears", human, ZoneType.Merged)
                }
            val player = game.humanPlayer
            val sideboardId =
                ForgeCardId(
                    player
                        .getZone(ZoneType.Sideboard)
                        .cards
                        .single()
                        .id,
                )
            val mergedId =
                ForgeCardId(
                    player
                        .getZone(ZoneType.Merged)
                        .cards
                        .single()
                        .id,
                )
            val found = bridge.findCardsForRegistryPrewarm(setOf(sideboardId, mergedId))
            val observation =
                StateFrameInputCapture(bridge, "test-match", 1).captureNeutral(
                    game = game,
                    gameStateId = 21,
                    revealForSeat = null,
                    events = StateFrameInputCapture.Events.CloseBundleFrame,
                )
            val snapshot = observation.frame.snapshot
            assertSoftly {
                found[sideboardId] shouldBe null
                found[mergedId] shouldBe null
                snapshot.zones.getValue(ZoneIds.sideboardOf(1)).contents shouldBe listOf(sideboardId)
                snapshot.zones.getValue(ZoneIds.SUPPRESSED).contents shouldBe listOf(mergedId)
                snapshot.objects[sideboardId]?.name shouldBe "Island"
                snapshot.objects[mergedId]?.name shouldBe "Grizzly Bears"
            }
        }

        test("object lookup observes a same-ID move during another card's ability probe") {
            val (bridge, game) =
                startWithBoard { _, human, _ ->
                    addCard("Centaur Courser", human, ZoneType.Battlefield)
                    addCard("Grizzly Bears", human, ZoneType.Battlefield)
                }
            val player = game.humanPlayer
            val field = player.getZone(ZoneType.Battlefield)
            val (source, before) = field.cards.toList()
            val replacement = CardFactory.getCard(before.paperCard, player, before.id, game)
            var moved = false
            val mover =
                object : AbilityActivated(source, Cost("0", true), null) {
                    override fun setActivatingPlayer(player: Player?) {
                        super.setActivatingPlayer(player)
                        if (player != null && !moved) {
                            moved = true
                            field.remove(before)
                            before.owner.getZone(ZoneType.Exile).add(replacement)
                        }
                    }

                    override fun resolve() = Unit
                }
            source.addSpellAbility(mover)
            val id = ForgeCardId(before.id)
            val observation =
                StateFrameInputCapture(bridge, "test-match", 1).captureNeutral(
                    game = game,
                    gameStateId = 21,
                    revealForSeat = null,
                    events = StateFrameInputCapture.Events.CloseBundleFrame,
                )
            val snapshot = observation.frame.snapshot
            assertSoftly {
                moved shouldBe true
                (before == replacement && before !== replacement) shouldBe true
                (bridge.findCard(id) === replacement) shouldBe true
                snapshot.zones.getValue(ZoneIds.BATTLEFIELD).contents shouldBe listOf(ForgeCardId(source.id), id)
                snapshot.objects.getValue(id).isOnBattlefield shouldBe false
            }
        }

        test("supplied events stay open for the next ordinary cut") {
            val (bridge, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Forest", human, ZoneType.Battlefield)
                }
            bridge.eventCollector!!.closeFrame()
            val card =
                game.humanPlayer
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .single()
            game.fireEvent(
                GameEventCardChangeZone(
                    card,
                    game.humanPlayer.getZone(ZoneType.Battlefield),
                    game.humanPlayer.getZone(ZoneType.Graveyard),
                    null,
                ),
            )

            val supplied =
                StateFrameInputCapture(bridge, "test-match", 1).capture(
                    game = game,
                    gameStateId = 21,
                    revealForSeat = null,
                    events =
                        StateFrameInputCapture.Events.Supplied(
                            FrameEventLog(listOf(GameEvent.LandPlayed(ForgeCardId(9_001), SeatId(1)))),
                        ),
                    includePreviousSnapshot = false,
                ) { _, _ -> GameStateUpdate.Send }

            supplied.state.events.events shouldBe listOf(GameEvent.LandPlayed(ForgeCardId(9_001), SeatId(1)))
            bridge.hasPendingEvents().shouldBeTrue()
        }

        test("ordinary event ownership closes the journal once") {
            val (bridge, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Forest", human, ZoneType.Battlefield)
                }
            bridge.eventCollector!!.closeFrame()
            val card =
                game.humanPlayer
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .single()
            game.fireEvent(
                GameEventCardChangeZone(
                    card,
                    game.humanPlayer.getZone(ZoneType.Battlefield),
                    game.humanPlayer.getZone(ZoneType.Graveyard),
                    null,
                ),
            )

            val materialized =
                StateFrameInputCapture(bridge, "test-match", 1).capture(
                    game = game,
                    gameStateId = 21,
                    revealForSeat = null,
                    events = StateFrameInputCapture.Events.CloseBundleFrame,
                    includePreviousSnapshot = false,
                ) { _, _ -> GameStateUpdate.Send }

            assertSoftly {
                materialized.closesPlaybackFrame.shouldBeTrue()
                materialized
                    .state.events.events
                    .shouldHaveSize(1)
                bridge.hasPendingEvents().shouldBeFalse()
                bridge.closeBundleFrame().events.shouldBe(emptyList())
            }
        }
    })
