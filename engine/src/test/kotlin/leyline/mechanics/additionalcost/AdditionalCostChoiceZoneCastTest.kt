package leyline.mechanics.additionalcost

import forge.game.zone.ZoneType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.testkit.MatchFlowHarness
import leyline.testkit.SessionTest
import leyline.testkit.after
import leyline.testkit.beInGraveyardOf
import leyline.testkit.shouldHaveNoLostPlays
import wotc.mtgo.gre.external.messaging.Messages.Action
import wotc.mtgo.gre.external.messaging.Messages.ActionType
import wotc.mtgo.gre.external.messaging.Messages.CastingTimeOptionType
import wotc.mtgo.gre.external.messaging.Messages.ManaColor

private const val TITANIA = "Titania, Rugged Rumbler"

private fun commanderPuzzle(commanderCasts: Int = 0): String =
    """
    ActivePlayer=Human
    ActivePhase=Main1
    HumanLife=40
    AILife=40

    humancommand=$TITANIA|IsCommander${if (commanderCasts > 0) "|CommanderCast:$commanderCasts" else ""}
    humanhand=Grizzly Bears
    humanbattlefield=Forest;Forest;Forest;Forest;Forest;Forest;Forest
    humanlibrary=Forest;Forest;Forest
    ailibrary=Island;Island;Island
    """.trimIndent()

/** A card whose additional cost is "discard a card or pay {2}" is cast through a cast permission as from the hand. */
class AdditionalCostChoiceZoneCastTest :
    SessionTest({
        fun MatchFlowHarness.commandCasts(): List<Action> {
            val iid = instanceIdOf(TITANIA, zone = ZoneType.Command)
            return allMessages
                .last { it.hasActionsAvailableReq() }
                .actionsAvailableReq.actionsList
                .filter { it.instanceId == iid && it.actionType == ActionType.Cast }
        }

        fun Action.cost(color: ManaColor): Int = manaCostList.filter { it.colorList.contains(color) }.sumOf { it.count }

        session(
            "the command zone offers one Cast at the cost without the optional mana",
            puzzle = commanderPuzzle(),
            offerDiff = true,
        ) {
            bridge.offerDiffDiagnostics.snapshot().shouldHaveNoLostPlays()
            // protocol: Cast.choose-or-cost
            val casts = commandCasts()
            casts shouldHaveSize 1
            casts.single().cost(ManaColor.Generic) shouldBe 2
        }

        session(
            "a graveyard cast permission offers the card the same way",
            puzzle =
                """
                ActivePlayer=Human
                ActivePhase=Main1
                HumanLife=20
                AILife=20

                humangraveyard=$TITANIA
                humanhand=Grizzly Bears
                humanbattlefield=Muldrotha, the Gravetide;Forest;Forest;Forest;Forest;Forest
                humanlibrary=Forest;Forest;Forest
                ailibrary=Island;Island;Island
                """.trimIndent(),
            offerDiff = true,
        ) {
            bridge.offerDiffDiagnostics.snapshot().shouldHaveNoLostPlays()
            val iid = instanceIdOf(TITANIA, zone = ZoneType.Graveyard)
            val casts =
                allMessages
                    .last { it.hasActionsAvailableReq() }
                    .actionsAvailableReq.actionsList
                    .filter { it.instanceId == iid && it.actionType == ActionType.Cast }
            casts shouldHaveSize 1
            casts.single().cost(ManaColor.Generic) shouldBe 2
        }

        session(
            "commander tax is added to the offered cost",
            puzzle = commanderPuzzle(commanderCasts = 1),
        ) {
            commandCasts().single().cost(ManaColor.Generic) shouldBe 4
        }

        session(
            "the additional-cost choice follows the submitted command-zone cast",
            puzzle = commanderPuzzle(),
        ) {
            val commander = human.commanders.single()
            val req = after { submitAction(commandCasts().single()) }.expectOneCastingTimeOptionsReq()
            val option = req.castingTimeOptionReqList.single()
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
            }
        }

        session(
            "the discard branch of a command-zone cast discards the chosen card",
            puzzle = commanderPuzzle(),
        ) {
            val option =
                after { submitAction(commandCasts().single()) }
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
            }
        }
    })
