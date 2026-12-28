package leyline.game.event

import forge.game.GameEntityCounterTable
import forge.game.card.CardDamageTable
import forge.game.card.CardView
import forge.game.combat.Combat
import forge.game.event.*
import forge.game.player.PlayerView
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import leyline.bridge.types.ForgeCardId
import leyline.bridge.types.SeatId
import leyline.testkit.BoardTest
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
                GameEventCardDamaged(
                    CardView.get(target),
                    CardView.get(source),
                    2,
                    GameEventCardDamaged.DamageType.Normal,
                    forge.game.event.DamageSourceKind.Combat,
                ),
            )

            val dmg = collector.closeFrame().events.filterIsInstance<GameEvent.DamageDealtToCard>()
            assertSoftly {
                dmg.size shouldBe 1
                dmg[0].sourceCardId shouldBe ForgeCardId(source.id)
                dmg[0].targetCardId shouldBe ForgeCardId(target.id)
                dmg[0].amount shouldBe 2
            }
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

        test("only the gain that a lifelink hit causes is a lifelink gain") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Healer's Hawk", human, ZoneType.Battlefield)
                    addCard("Grizzly Bears", human, ZoneType.Battlefield)
                }
            val collector = b.eventCollector!!
            collector.closeFrame()
            val human = game.humanPlayer
            val (hawk, bears) = human.getZone(ZoneType.Battlefield).cards.toList()

            for (source in listOf(hawk, bears)) {
                val damage = CardDamageTable().apply { put(source, human, 1) }
                game.action.dealDamage(false, damage, CardDamageTable(), GameEntityCounterTable(), null)
                human.gainLife(3, source, null)
            }

            collector
                .closeFrame()
                .events
                .filterIsInstance<GameEvent.LifeChanged>()
                .map { it.newLife - it.oldLife to it.lifelink } shouldBe
                listOf(1 to true, -1 to false, 3 to false, -1 to false, 3 to false)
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
