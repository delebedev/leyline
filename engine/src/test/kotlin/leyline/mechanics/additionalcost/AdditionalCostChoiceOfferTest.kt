package leyline.mechanics.additionalcost

import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import leyline.testkit.Board
import leyline.testkit.BoardTest
import leyline.testkit.PlayerZone
import leyline.testkit.lostPlays
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

/**
 * A card whose additional cost is "discard a card or pay {2}" is offered as one Cast per way to cast it, at the
 * cost without the optional mana, whichever zone it is cast from (protocol: Cast.choose-or-cost).
 */
class AdditionalCostChoiceOfferTest :
    BoardTest({

        /** The active and inactive Cast actions for Titania in [zone]. */
        fun Board.titaniaCasts(zone: PlayerZone): Pair<List<Action>, List<Action>> {
            val iid = zone.iid(TITANIA)
            val req = actions()
            return req.actionsList.filter { it.instanceId == iid && it.actionType == ActionType.Cast } to
                req.inactiveActionsList.filter { it.instanceId == iid && it.actionType == ActionType.Cast }
        }

        fun Action.generic(): Int = manaCostList.filter { it.colorList.contains(ManaColor.Generic) }.sumOf { it.count }

        test("the command zone offers one Cast at the cost without the optional mana") {
            val board = startPuzzleAtMain1(titaniaPuzzleFile("command"))
            board.offerDiff().lostPlays().shouldBeEmpty()
            val (active, inactive) = board.titaniaCasts(board.human.command)
            assertSoftly {
                active shouldHaveSize 1
                inactive.shouldBeEmpty()
                active.single().generic() shouldBe 2
            }
        }

        test("commander tax is added to the offered cost") {
            val board = startPuzzleAtMain1(titaniaPuzzleFile("command", commanderCasts = 1))
            board
                .titaniaCasts(board.human.command)
                .first
                .single()
                .generic() shouldBe 4
        }

        test("with no card to discard the command-zone Cast stays active through the mana option") {
            val board = startPuzzleAtMain1(titaniaPuzzleFile("command", hand = ""))
            board.offerDiff().lostPlays().shouldBeEmpty()
            val (active, inactive) = board.titaniaCasts(board.human.command)
            assertSoftly {
                active shouldHaveSize 1
                inactive.shouldBeEmpty()
                active.single().generic() shouldBe 2
            }
        }

        test("with no other card to discard the hand Cast stays active through the mana option") {
            val board = startPuzzleAtMain1(titaniaPuzzleFile("hand", hand = ""))
            board.offerDiff().lostPlays().shouldBeEmpty()
            val (active, inactive) = board.titaniaCasts(board.human.hand)
            assertSoftly {
                active shouldHaveSize 1
                inactive.shouldBeEmpty()
            }
        }

        test("a graveyard cast permission offers the card the same way") {
            val board =
                startPuzzleAtMain1(
                    titaniaPuzzleFile("graveyard", battlefield = "Muldrotha, the Gravetide;Forest;Forest;Forest;Forest;Forest"),
                )
            board.offerDiff().lostPlays().shouldBeEmpty()
            val (active, _) = board.titaniaCasts(board.human.graveyard)
            active shouldHaveSize 1
            active.single().generic() shouldBe 2
        }

        test("a hand cast permission neither replaces the printed Cast nor leaves its options unaccounted") {
            // Nissa lets permanent spells be cast for eight energy from the hand. Leyline does not offer that
            // permission for any hand card yet, so Grizzly Bears shows the same lost play as Titania.
            val board =
                startPuzzleAtMain1(
                    titaniaPuzzleFile(
                        "hand",
                        battlefield = "Nissa, Worldsoul Speaker;Forest;Forest;Forest;Forest;Forest",
                        counters = "ENERGY=8",
                    ),
                )
            val lost = board.offerDiff().lostPlays()
            val (active, _) = board.titaniaCasts(board.human.hand)
            assertSoftly {
                lost.map { it.card }.sorted() shouldBe listOf("Grizzly Bears", TITANIA)
                lost.map { it.ability }.distinct() shouldHaveSize 1
                active shouldHaveSize 1
                active.single().generic() shouldBe 2
            }
        }
    })
