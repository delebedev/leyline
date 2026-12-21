package leyline.mechanics.coinflip

import forge.game.ability.ApiType
import forge.game.event.GameEventFlipCoin
import forge.game.zone.ZoneType
import io.kotest.matchers.shouldBe
import leyline.game.event.GameEvent
import leyline.testkit.BoardTest

/** A coin flip's result code is `1` for a won flip and `2` for a lost one (`protocol: CoinFlip.result-code`). */
class CoinFlipResultCodeTest :
    BoardTest({
        fun flipResult(won: Boolean): Int {
            val (bridge, game, _) = startWithBoard { _, player, _ -> addCard("Tavern Swindler", player, ZoneType.Battlefield) }
            val collector = bridge.eventCollector!!
            collector.closeFrame()
            val human = game.players[0]
            val flip =
                human
                    .getZone(ZoneType.Battlefield)
                    .cards
                    .single { it.name == "Tavern Swindler" }
                    .spellAbilities
                    .single { it.api == ApiType.FlipCoin }
            collector.visit(GameEventFlipCoin(human, flip, won, won, false))
            return collector
                .closeFrame()
                .events
                .filterIsInstance<GameEvent.CoinFlipped>()
                .single()
                .result
        }

        // protocol: CoinFlip.result-code
        test("a won flip records result code 1") {
            flipResult(won = true) shouldBe 1
        }

        test("a lost flip records result code 2") {
            flipResult(won = false) shouldBe 2
        }
    })
