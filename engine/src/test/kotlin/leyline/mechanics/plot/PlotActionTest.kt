package leyline.mechanics.plot

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNot
import io.kotest.matchers.shouldNotBe
import leyline.bridge.getAllCastableAbilities
import leyline.game.data.KeywordAbilityIds
import leyline.game.mapping.ActionMapper
import leyline.game.snapshot.SnapshotCapture
import leyline.testkit.BoardTest
import leyline.testkit.beAltCostOffer
import leyline.testkit.humanPlayer
import leyline.testkit.lostPlays
import leyline.testkit.offerActiveAltCost
import leyline.testkit.offerAltCost
import leyline.testkit.showInactiveAltCost
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

/**
 * Plot hand-activation path (Hand → Exile face-up plotted).
 *
 * Plot is a hand-keyword whose SA is registered by Forge as a KeywordInstance
 * (`isPlotting=true`), NOT an `AlternativeCost`. Bridge surfaces it via the
 * same hand-cast rail as Warp/Sneak; the offer carries `alternativeGrpId =
 * PLOTTED keyword ability grpId` and the SA's mana cost.
 *
 * Cast-from-exile leg uses `AlternativeCost.Plotted` from a card already
 * sitting in Exile with the Plotted designation. That state can't be
 * programmatically synthesized without driving the action, so this file
 * focuses on the hand activation. The exile-cast leg is empirically verified
 * via `data/puzzles/plot-railway-brawler.pzl` + bot-match.
 *
 * Card: Railway Brawler (Sorcery 4G, Plot {3}{G}).
 */
@Suppress(
    "UnnecessaryNotNullOperator",
    // Zone-guard tests assert offer absence via `shouldNot offerAltCost(...)`. The
    // detekt heuristic doesn't recognize custom matchers as equality-shape.
    "WeakAssertionOnly",
)
class PlotActionTest :
    BoardTest({

        test("Forge surfaces the Plot hand SA on a hand card (isPlotting=true)") {
            val (_, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Forest", human, ZoneType.Battlefield)
                    addCard("Forest", human, ZoneType.Battlefield)
                    addCard("Forest", human, ZoneType.Battlefield)
                    addCard("Forest", human, ZoneType.Battlefield)
                    addCard("Railway Brawler", human, ZoneType.Hand)
                }
            val human = game.humanPlayer
            val card = human.getZone(ZoneType.Hand).cards.first { it.name == "Railway Brawler" }

            val plotSa =
                getAllCastableAbilities(card, human)
                    .firstOrNull { it.isPlotting }
            plotSa shouldNotBe null
        }

        test("ActionMapper offers Cast for plot card in hand when mana available (alternativeGrpId=PLOTTED row)") {
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Forest", human, ZoneType.Battlefield)
                    addCard("Forest", human, ZoneType.Battlefield)
                    addCard("Forest", human, ZoneType.Battlefield)
                    addCard("Forest", human, ZoneType.Battlefield)
                    addCard("Railway Brawler", human, ZoneType.Hand)
                }
            val b = board.bridge

            val brawlerGrpId = b.cardRepository.findGrpIdByName("Railway Brawler")!!
            val plottedAbilityGrpId =
                b.cardRepository.findKeywordAbilityGrpId(brawlerGrpId, KeywordAbilityIds.PLOT)!!

            val actions = board.actions()

            val castOffers =
                actions.actionsList.filter {
                    it.actionType == ActionType.Cast && it.grpId == brawlerGrpId
                }
            castOffers.shouldNotBeEmpty()
            val plotOffer = castOffers.firstOrNull { it.alternativeGrpId == plottedAbilityGrpId }
            assertSoftly {
                plotOffer should beAltCostOffer(plottedAbilityGrpId)
                plotOffer!!.abilityGrpId shouldBe 0 // alternative rail
            }
        }

        test("ActionMapper.buildFromSnapshot offers Cast for plot card in hand (snapshot path parity)") {
            val (b, game, _) =
                startWithBoard { _, human, _ ->
                    addCard("Forest", human, ZoneType.Battlefield)
                    addCard("Forest", human, ZoneType.Battlefield)
                    addCard("Forest", human, ZoneType.Battlefield)
                    addCard("Forest", human, ZoneType.Battlefield)
                    addCard("Railway Brawler", human, ZoneType.Hand)
                }

            val brawlerGrpId = b.cardRepository.findGrpIdByName("Railway Brawler")!!
            val plottedAbilityGrpId =
                b.cardRepository.findKeywordAbilityGrpId(brawlerGrpId, KeywordAbilityIds.PLOT)!!
            val brawlerIid = game.humanPlayer.hand.iid("Railway Brawler")

            val snap = SnapshotCapture.run(game, b, "test", 0)
            val fromSnap = ActionMapper.buildFromSnapshot(1, snap, b)

            val plotOffer =
                fromSnap.actionsList.firstOrNull {
                    it.actionType == ActionType.Cast &&
                        it.instanceId == brawlerIid &&
                        it.alternativeGrpId == plottedAbilityGrpId
                }
            assertSoftly {
                plotOffer should beAltCostOffer(plottedAbilityGrpId)
                plotOffer!!.abilityGrpId shouldBe 0 // alternative rail
            }
        }

        test("plot card in hand but insufficient mana → the PLOTTED row Cast is inactive") {
            // Plot {3}{G} unpayable with 2 Forests. The non-alt-cost base Cast at 4G
            // is also unpayable. Both must be absent from active offers.
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Forest", human, ZoneType.Battlefield)
                    addCard("Forest", human, ZoneType.Battlefield)
                    addCard("Railway Brawler", human, ZoneType.Hand)
                }
            val b = board.bridge

            val brawlerGrpId = b.cardRepository.findGrpIdByName("Railway Brawler")!!
            val plottedAbilityGrpId =
                b.cardRepository.findKeywordAbilityGrpId(brawlerGrpId, KeywordAbilityIds.PLOT)!!

            val actions = board.actions()

            actions shouldNot offerActiveAltCost(plottedAbilityGrpId)
            actions should showInactiveAltCost(plottedAbilityGrpId)
        }

        test("plot cost reduction makes plot affordable and the offer carries the reduced cost") {
            // Doc Aurlock: plotting cards from your hand costs {2} less. Plot {3}{G} → {1}{G}.
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Doc Aurlock, Grizzled Genius", human, ZoneType.Battlefield)
                    addCard("Forest", human, ZoneType.Battlefield)
                    addCard("Forest", human, ZoneType.Battlefield)
                    addCard("Railway Brawler", human, ZoneType.Hand)
                }
            val b = board.bridge

            val brawlerGrpId = b.cardRepository.findGrpIdByName("Railway Brawler")!!
            val plottedAbilityGrpId =
                b.cardRepository.findKeywordAbilityGrpId(brawlerGrpId, KeywordAbilityIds.PLOT)!!

            board.offerDiff().lostPlays() shouldBe emptyList()
            val plotOffer = board.actions().actionsList.firstOrNull { it.alternativeGrpId == plottedAbilityGrpId }
            assertSoftly {
                plotOffer should beAltCostOffer(plottedAbilityGrpId)
                plotOffer!!.manaCostList.associate { it.colorList.single() to it.count } shouldBe
                    mapOf(ManaColor.Green_afc9 to 1, ManaColor.Generic to 1)
            }
        }

        test("plot reduction does not reduce the ordinary hand cast") {
            // Four Forests pay reduced Plot {1}{G} but not the unreduced hand cast {3}{G}{G}.
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Doc Aurlock, Grizzled Genius", human, ZoneType.Battlefield)
                    repeat(4) { addCard("Forest", human, ZoneType.Battlefield) }
                    addCard("Railway Brawler", human, ZoneType.Hand)
                }
            val b = board.bridge

            val brawlerGrpId = b.cardRepository.findGrpIdByName("Railway Brawler")!!
            val plottedAbilityGrpId =
                b.cardRepository.findKeywordAbilityGrpId(brawlerGrpId, KeywordAbilityIds.PLOT)!!

            board.offerDiff().lostPlays() shouldBe emptyList()
            val castOffers = board.actions().actionsList.filter { it.actionType == ActionType.Cast && it.grpId == brawlerGrpId }
            assertSoftly {
                castOffers.map { it.alternativeGrpId } shouldBe listOf(plottedAbilityGrpId)
            }
        }

        test("plot card only in graveyard → no Cast offer with alternativeGrpId=PLOTTED row") {
            // Plot is hand-only. A plot card in graveyard must not surface a plot offer.
            val board =
                startWithBoard { _, human, _ ->
                    addCard("Forest", human, ZoneType.Battlefield)
                    addCard("Forest", human, ZoneType.Battlefield)
                    addCard("Forest", human, ZoneType.Battlefield)
                    addCard("Forest", human, ZoneType.Battlefield)
                    addCard("Railway Brawler", human, ZoneType.Graveyard)
                }
            val b = board.bridge

            val brawlerGrpId = b.cardRepository.findGrpIdByName("Railway Brawler")!!
            val plottedAbilityGrpId =
                b.cardRepository.findKeywordAbilityGrpId(brawlerGrpId, KeywordAbilityIds.PLOT)!!

            val actions = board.actions()

            actions shouldNot offerAltCost(plottedAbilityGrpId)
        }
    })
