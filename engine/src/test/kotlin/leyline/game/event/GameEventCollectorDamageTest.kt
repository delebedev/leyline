package leyline.game.event

import forge.game.card.CardView
import forge.game.combat.Combat
import forge.game.event.*
import forge.game.player.PlayerView
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.SeatId
import leyline.testkit.BoardTest
import leyline.testkit.aiPlayer
import leyline.testkit.humanPlayer

/** [GameEventCollector] damage events, fired directly through `game.fireEvent()`. */
class GameEventCollectorDamageTest :
    BoardTest({
        test("damage dealt to card event") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Grizzly Bears", human, ZoneType.Battlefield)
                    addCard("Serra Angel", human, ZoneType.Battlefield)
                }
            val collector = b.eventCollector!!
            collector.closeFrame()

            val cards =
                game.humanPlayer
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .filter { it.isCreature }
            val source = cards[0]
            val target = cards[1]
            game.fireEvent(
                GameEventCardDamaged(CardView.get(target), CardView.get(source), 2, GameEventCardDamaged.DamageType.Normal, true),
            )

            val dmg = collector.closeFrame().events.filterIsInstance<GameEvent.DamageDealtToCard>()
            assertSoftly {
                dmg.size shouldBe 1
                dmg[0].sourceCardId shouldBe ForgeCardId(source.id)
                dmg[0].targetCardId shouldBe ForgeCardId(target.id)
                dmg[0].amount shouldBe 2
            }
        }

        test("combat damage a blocking creature deals is marked as a blocker's") {
            val (b, game, _) =
                startWithBoard { _, human, ai ->
                    addCard("Grizzly Bears", ai, ZoneType.Battlefield)
                    addCard("Serra Angel", human, ZoneType.Battlefield)
                }
            val collector = b.eventCollector!!
            collector.closeFrame()
            val attacker =
                game.aiPlayer
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .first { it.isCreature }
            val blocker =
                game.humanPlayer
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .first { it.isCreature }
            game.phaseHandler.setCombat(
                Combat(game.aiPlayer).apply {
                    addAttacker(attacker, game.humanPlayer)
                    addBlocker(attacker, blocker)
                },
            )

            game.fireEvent(
                GameEventCardDamaged(CardView.get(blocker), CardView.get(attacker), 2, GameEventCardDamaged.DamageType.Normal, true),
            )
            game.fireEvent(
                GameEventCardDamaged(CardView.get(attacker), CardView.get(blocker), 4, GameEventCardDamaged.DamageType.Normal, true),
            )
            game.fireEvent(
                GameEventCardDamaged(CardView.get(attacker), CardView.get(blocker), 1, GameEventCardDamaged.DamageType.Normal, false),
            )

            collector
                .closeFrame()
                .events
                .filterIsInstance<GameEvent.DamageDealtToCard>()
                .map { it.fromBlocker } shouldContainExactly
                listOf(false, true, false)
        }

        test("damage dealt to player event") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Grizzly Bears", human, ZoneType.Battlefield)
                }
            val collector = b.eventCollector!!
            collector.closeFrame()

            val creature =
                game.humanPlayer
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .first { it.isCreature }
            game.fireEvent(GameEventPlayerDamaged(PlayerView.get(game.humanPlayer), CardView.get(creature), 3, true, false))

            val dmg = collector.closeFrame().events.filterIsInstance<GameEvent.DamageDealtToPlayer>()
            assertSoftly {
                dmg.size shouldBe 1
                dmg[0].sourceCardId shouldBe ForgeCardId(creature.id)
                dmg[0].targetSeatId shouldBe SeatId(1)
                dmg[0].amount shouldBe 3
                dmg[0].sourceKind shouldBe DamageSourceKind.Combat
                dmg[0].changesLife shouldBe true
            }
        }

        test("infect damage is not classified as a life change") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Grizzly Bears", human, ZoneType.Battlefield)
                }
            val collector = b.eventCollector!!
            collector.closeFrame()
            val creature =
                game.humanPlayer
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .first { it.isCreature }

            game.fireEvent(GameEventPlayerDamaged(PlayerView.get(game.humanPlayer), CardView.get(creature), 3, true, true))

            collector
                .closeFrame()
                .events
                .filterIsInstance<GameEvent.DamageDealtToPlayer>()
                .single()
                .changesLife shouldBe false
        }
    })
