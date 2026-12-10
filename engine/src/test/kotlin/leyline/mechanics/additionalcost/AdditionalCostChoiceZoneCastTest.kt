package leyline.mechanics.additionalcost

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.testkit.MatchFlowHarness
import leyline.testkit.PlayerZone
import leyline.testkit.SessionTest
import leyline.testkit.after
import leyline.testkit.beInGraveyardOf
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionType

/**
 * A card whose additional cost is "discard a card or pay {2}" asks for the option after a cast from any zone is
 * submitted, offering only the options of the way the Cast showed and the player can pay
 * (protocol: Cast.choose-or-cost).
 */
class AdditionalCostChoiceZoneCastTest :
    SessionTest({
        fun MatchFlowHarness.titaniaCast(zone: PlayerZone): Action {
            val iid = zone.iid(TITANIA)
            return allMessages
                .last { it.hasActionsAvailableReq() }
                .actionsAvailableReq.actionsList
                .single { it.instanceId == iid && it.actionType == ActionType.Cast }
        }

        fun MatchFlowHarness.tappedForests(): Int = human.getZone(ZoneType.Battlefield).cards.count { it.name == "Forest" && it.isTapped }

        session("the pay branch of a command-zone cast pays {2} more", puzzle = titaniaPuzzle("command")) {
            val commander = human.commanders.single()
            val option =
                after { submitAction(titaniaCast(human.command)) }
                    .expectOneCastingTimeOptionsReq()
                    .castingTimeOptionReqList
                    .single()
            assertSoftly {
                option.castingTimeOptionType shouldBe CastingTimeOptionType.ChooseOrCost
                option.selectNReq.idsList shouldBe listOf(1, 2)
            }

            respondToAlternateCost(option.ctoId, optionIndex = 2)
            passUntilResolved(maxPasses = 20)

            assertSoftly {
                human.battlefield.card(TITANIA).name shouldBe TITANIA
                human.getCommanderCast(commander) shouldBe 1
                human.hand.card("Grizzly Bears").name shouldBe "Grizzly Bears"
                tappedForests() shouldBe 5
            }
        }

        session("the discard branch of a command-zone cast discards the chosen card", puzzle = titaniaPuzzle("command")) {
            val option =
                after { submitAction(titaniaCast(human.command)) }
                    .expectOneCastingTimeOptionsReq()
                    .castingTimeOptionReqList
                    .single()
            respondToAlternateCost(option.ctoId, optionIndex = 1)
            val bears = human.hand.iid("Grizzly Bears")
            lastSelectNReq().idsList shouldBe listOf(bears)
            respondToSelectN(listOf(bears))
            passUntilResolved(maxPasses = 20)

            assertSoftly {
                human.battlefield.card(TITANIA).name shouldBe TITANIA
                "Grizzly Bears" should beInGraveyardOf(human)
                tappedForests() shouldBe 3
            }
        }

        session(
            "with mana only for the base cost the choice holds only the discard",
            puzzle = titaniaPuzzle("command", battlefield = "Forest;Forest;Forest"),
        ) {
            val option =
                after { submitAction(titaniaCast(human.command)) }
                    .expectOneCastingTimeOptionsReq()
                    .castingTimeOptionReqList
                    .single()
            option.selectNReq.idsList shouldBe listOf(1)

            respondToAlternateCost(option.ctoId, optionIndex = 1)
            respondToSelectN(listOf(human.hand.iid("Grizzly Bears")))
            passUntilResolved(maxPasses = 20)

            assertSoftly {
                human.battlefield.card(TITANIA).name shouldBe TITANIA
                "Grizzly Bears" should beInGraveyardOf(human)
                tappedForests() shouldBe 3
            }
        }

        for (zone in listOf("command", "hand")) {
            session("with no card to discard a $zone cast pays {2} without asking", puzzle = titaniaPuzzle(zone, hand = "")) {
                val source = if (zone == "command") human.command else human.hand
                after { submitAction(titaniaCast(source)) }.expectNoCastingTimeOptionsReq()
                passUntilResolved(maxPasses = 20)

                assertSoftly {
                    human.battlefield.card(TITANIA).name shouldBe TITANIA
                    tappedForests() shouldBe 5
                }
            }
        }

        session(
            "with two graveyard permissions the choice holds only the options of the submitted way",
            puzzle =
                titaniaPuzzle(
                    "graveyard",
                    battlefield = "Muldrotha, the Gravetide;Karador, Ghost Chieftain;Forest;Forest;Forest;Forest;Forest",
                ),
        ) {
            val option =
                after { submitAction(titaniaCast(human.graveyard)) }
                    .expectOneCastingTimeOptionsReq()
                    .castingTimeOptionReqList
                    .single()
            option.selectNReq.idsList shouldHaveSize 2

            respondToAlternateCost(option.ctoId, optionIndex = 2)
            passUntilResolved(maxPasses = 20)
            human.battlefield.card(TITANIA).name shouldBe TITANIA
        }
    })
