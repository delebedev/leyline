package leyline.session.formats

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import wotc.mtgo.gre.external.messaging.Messages.ActionType

private const val ROGRAKH = "Rograkh, Son of Rohgahh"
private const val YOSHIMARU = "Yoshimaru, Ever Faithful"
private const val PARTNER_DECK = "[Commander]\n1 $ROGRAKH\n1 $YOSHIMARU\n[Deck]\n98 Plains"

/** Names of the cards the latest priority request offers to cast. */
private fun MatchFlowHarness.castsOffered(): List<String> =
    allMessages
        .last { it.hasActionsAvailableReq() }
        .actionsAvailableReq.actionsList
        .filter { it.actionType == ActionType.Cast }
        .map { cardName(it.instanceId) }

class PartnerCommanderSessionTest :
    SessionTest({
        session(
            "a Partner pair starts at 40 life and each commander is cast from the command zone",
            deckList = PARTNER_DECK,
            opponentDeckList = PARTNER_DECK,
            variant = "commander",
        ) {
            val startingLife = accumulator.players.getValue(HUMAN_SEAT).lifeTotal
            check(playLand("Plains"))
            assertSoftly {
                startingLife shouldBe 40
                castsOffered() shouldContainExactlyInAnyOrder listOf(ROGRAKH, YOSHIMARU)
            }

            check(castSpellByName(YOSHIMARU, ZoneType.Command))
            passUntilResolved()
            castsOffered() shouldContainExactly listOf(ROGRAKH)

            check(castSpellByName(ROGRAKH, ZoneType.Command))
            passUntilResolved()
            assertSoftly {
                castsOffered().shouldBeEmpty()
                human.getCreaturesInPlay().map { it.name } shouldContainExactlyInAnyOrder listOf(ROGRAKH, YOSHIMARU)
            }
        }
    })
