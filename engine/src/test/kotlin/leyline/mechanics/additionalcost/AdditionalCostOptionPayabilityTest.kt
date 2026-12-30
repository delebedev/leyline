package leyline.mechanics.additionalcost

import forge.ai.ComputerUtilMana
import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import leyline.bridge.PriorityActionCandidates
import leyline.bridge.coord.DeferredCastCostPlanMaterializer
import leyline.bridge.handoff.GameActionBridge
import leyline.bridge.handoff.PlayerAction
import leyline.bridge.types.ForgeCardId
import leyline.testkit.BoardTest
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType

/**
 * Every option a "pay {N} or ..." additional-cost choice offers can be paid: with lands for the base cost only, the
 * pay option is left out and the other offered alone; with lands for both, both are offered. Payable is Forge's
 * answer for the option's whole cost, its other costs and its mana.
 */
class AdditionalCostOptionPayabilityTest :
    BoardTest({
        data class Case(
            val card: String,
            val land: String,
            val baseLands: Int,
            val extra: Int,
            val fodder: List<String>,
            val handFodder: List<String> = emptyList(),
        )

        val cases =
            listOf(
                Case("Kinsbaile Aspirant", "Plains", 1, 2, listOf("Goldmeadow Harrier")),
                Case("Annihilating Glare", "Swamp", 1, 4, listOf("Ornithopter")),
                Case("Bayou Groff", "Forest", 2, 3, listOf("Grizzly Bears")),
                Case("Betrayer's Bargain", "Mountain", 2, 2, listOf("Grizzly Bears")),
                Case("Bogslither's Embrace", "Swamp", 2, 3, listOf("Grizzly Bears")),
                Case(TITANIA, "Forest", 3, 2, emptyList(), handFodder = listOf("Grizzly Bears")),
            )

        for (case in cases) {
            for ((lands, offered) in listOf(case.baseLands to 1, case.baseLands + case.extra to 2)) {
                test("${case.card} with $lands ${case.land} offers $offered payable option(s)") {
                    val board =
                        startWithBoard { _, human, ai ->
                            addCard(case.card, human, ZoneType.Hand)
                            case.handFodder.forEach { addCard(it, human, ZoneType.Hand) }
                            case.fodder.forEach { addCard(it, human) }
                            repeat(lands) { addCard(case.land, human) }
                            addCard("Grizzly Bears", ai)
                        }
                    val card = board.human.hand.card(case.card)
                    val casts = PriorityActionCandidates.query(board.game, board.human).forCard(card).casts
                    val cardId = ForgeCardId(card.id)
                    val offer =
                        GameActionBridge.ActionOffer(
                            Action
                                .newBuilder()
                                .setActionType(ActionType.Cast)
                                .setInstanceId(board.bridge.getOrAllocInstanceId(cardId).value)
                                .build(),
                            PlayerAction.CastSpell(cardId, 0, ability = casts.first()),
                            castCandidates = casts,
                        )
                    var token = 1L
                    val options =
                        DeferredCastCostPlanMaterializer
                            .materialize(board.bridge, offer) { token++ }
                            ?.childSelections
                            ?.values
                            .orEmpty()
                            .map { checkNotNull((it.offer.command as PlayerAction.CastSpell).ability) }
                    val unpayable =
                        options.filterNot { option ->
                            option.setActivatingPlayer(board.human)
                            option.payCosts.canPay(option, board.human, false) &&
                                ComputerUtilMana.canPayManaCost(option, board.human, 0, false)
                        }
                    assertSoftly {
                        options.size shouldBe offered
                        unpayable.map { it.description }.shouldBeEmpty()
                    }
                }
            }
        }
    })
