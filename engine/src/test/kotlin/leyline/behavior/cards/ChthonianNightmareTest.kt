package leyline.behavior.cards

import forge.game.card.CounterEnumType
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import leyline.testkit.SessionTest
import leyline.testkit.beInGraveyardOf
import leyline.testkit.beInHandOf
import leyline.testkit.beOnBattlefieldOf
import leyline.tooling.headless.MatchFlowHarness
import wotc.mtgo.gre.external.messaging.Messages.ActionType

/**
 * Chthonian Nightmare: "Pay X {E}, Sacrifice a creature, Return Chthonian Nightmare to its
 * owner's hand: Return target creature card with mana value X from your graveyard to the
 * battlefield. Activate only as a sorcery." The activation is legal whenever some X the player
 * can pay matches a creature card in their graveyard.
 */
class ChthonianNightmareTest :
    SessionTest({
        fun puzzle(
            graveyard: String,
            energy: Int = 3,
        ) = """
            ActivePlayer=Human
            ActivePhase=Main1
            HumanLife=20
            AILife=20
            humancounters=ENERGY=$energy
            humanbattlefield=Chthonian Nightmare;Grizzly Bears;Swamp
            humangraveyard=$graveyard
            humanlibrary=Swamp;Swamp;Swamp
            ailibrary=Forest;Forest;Forest
            """

        fun MatchFlowHarness.offers() =
            run {
                val nightmare = human.battlefield.iid("Chthonian Nightmare")
                allMessages
                    .last { it.hasActionsAvailableReq() }
                    .actionsAvailableReq.actionsList
                    .filter { it.actionType == ActionType.Activate_add3 && it.instanceId == nightmare }
            }

        session(
            "offers the activation with 3 energy and a mana value 2 creature card in the graveyard, and it returns that card",
            fullControl = true,
            puzzle = puzzle("Grizzly Bears"),
        ) {
            offers() shouldHaveSize 1
            val returning = human.graveyard.iid("Grizzly Bears")
            nextNumericInput(2)
            submitAction(offers().single())
            selectTargets(listOf(returning))
            passUntil(maxPasses = 4) { game().stack.isEmpty } shouldBe true
            assertSoftly {
                human.getCounters(CounterEnumType.ENERGY) shouldBe 1
                // One Bears was sacrificed to the graveyard, the other returned from it.
                "Grizzly Bears" should beOnBattlefieldOf(human)
                "Grizzly Bears" should beInGraveyardOf(human)
                "Chthonian Nightmare" should beInHandOf(human)
            }
        }

        session(
            "control: no activation when the energy cannot reach the graveyard card's mana value",
            fullControl = true,
            puzzle = puzzle("Grizzly Bears", energy = 1),
        ) {
            offers() shouldHaveSize 0
        }

        session(
            "control: offers the activation when the graveyard holds a mana value 0 creature card",
            fullControl = true,
            puzzle = puzzle("Memnite"),
        ) {
            offers() shouldHaveSize 1
        }
    })
